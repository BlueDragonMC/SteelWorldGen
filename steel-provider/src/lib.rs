#![recursion_limit = "256"]

use std::collections::HashMap;
use std::io::Cursor;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Once, OnceLock};
use std::time::Duration;

use rayon::ThreadPoolBuilder;

use steel_core::behavior::init_behaviors;
use steel_core::block_entity::init_block_entities;
use steel_core::chunk::Chunk;
use steel_core::chunk::paletted_container::{BiomePalette, BlockPalette, PalettedContainer};
use steel_core::chunk::section::{ChunkSection, SectionHolder, Sections};
use steel_core::chunk::status::ChunkStatus;
use steel_core::entity::damage::DamageHistory;
use steel_core::entity::init_entities;
use steel_core::level_data::{GameTimeSource, WorldGenerationSettings};
use steel_core::world::{World, WorldConfig, WorldStorageConfig};
use steel_core::worldgen::{ChunkGeneratorType, EndGenerator, NetherGenerator, OverworldGenerator};
use steel_registry::vanilla_dimension_types;
use steel_registry::{REGISTRY, Registry, RegistryExt};
use steel_utils::types::{Difficulty, GameType};
use steel_utils::serial::WriteTo;
use steel_utils::{BlockStateId, ChunkPos, Identifier};
use steel_worldgen::biomes::BiomeSourceKind;

mod generated {
    //! Translation tables generated at build time by `build.rs`.
    //!
    //! These tables map SteelMC registry IDs to the client's IDs in case the two data versions are different.

    include!(concat!(env!("OUT_DIR"), "/block_state_translation.rs"));
    include!(concat!(env!("OUT_DIR"), "/biome_translation.rs"));
}

mod requests;
use requests::{DriverSignal, RequestCoordinator};

/// The dimension a [`WorldgenContext`] generates chunks for.
#[repr(u8)]
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum Dimension {
    Overworld = 0,
    Nether = 1,
    End = 2,
}

impl Dimension {
    /// Decodes a dimension from its one-byte wire representation.
    #[must_use]
    pub const fn from_byte(byte: u8) -> Option<Self> {
        match byte {
            0 => Some(Self::Overworld),
            1 => Some(Self::Nether),
            2 => Some(Self::End),
            _ => None,
        }
    }

    /// Encodes this dimension to its one-byte wire representation.
    #[must_use]
    pub const fn to_byte(self) -> u8 {
        self as u8
    }
}

/// How long retired chunk-request tickets are kept with no active requests before
/// being dropped, letting the world unload its generated chunks while the context
/// stays warm.
const RETIRED_IDLE_TIMEOUT: Duration = Duration::from_secs(60);

/// Returns freed allocator memory to the OS where supported.
pub fn trim_allocator() {
    #[cfg(target_env = "gnu")]
    unsafe {
        libc::malloc_trim(0);
    }
}

static INIT: Once = Once::new();

/// Initialize global SteelMC registries and behaviors.
pub fn initialize() {
    INIT.call_once(|| {
        let mut registry = Registry::new_vanilla();
        registry.freeze();
        let _ = REGISTRY.init(registry);
        init_behaviors();
        init_block_entities();
        init_entities();
    });
}

/// Chunk generator for a single (seed, dimension) pair, ready for use.
///
/// Create one per seed and dimension and reuse it for all chunks in that world.
pub struct WorldgenContext {
    /// Issues concurrent per-chunk requests and retains their tickets.
    /// Declared before `world` so its ticket handles are released while the
    /// world is still alive.
    requests: Arc<RequestCoordinator>,
    world: Arc<World>,
    /// Kept alive so [`Drop`] can drain in-flight chunk-runtime tasks before
    /// the world is dropped.
    runtime: Arc<tokio::runtime::Runtime>,
    /// Server-owned damage history. The world only holds a weak reference, so
    /// the caller must retain it for as long as the world runs.
    _damage_history: Arc<DamageHistory>,
    /// Steel-core requires `ChunkMap::advance_scheduling` to be driven from a
    /// single thread; this is that thread.
    driver: Option<std::thread::JoinHandle<()>>,
    /// Signals the driver thread to stop on drop.
    driver_stop: Arc<AtomicBool>,
}

impl WorldgenContext {
    /// Create a generator for the given world seed in the given [`Dimension`].
    #[must_use]
    pub fn new(seed: u64, dimension: Dimension) -> Self {
        let generation_pool = Arc::new({
            let mut builder = ThreadPoolBuilder::new()
                .num_threads(
                    std::thread::available_parallelism()
                        .map(|n| n.get())
                        .unwrap_or(4),
                )
                .thread_name(|i| format!("steelgen-{i}"));
            if cfg!(debug_assertions) {
                builder = builder.stack_size(steel_utils::threading::DEBUG_STACK_SIZE);
            }
            builder
                .build()
                .expect("failed to create rayon generation pool")
        });

        let generator = Arc::new(match dimension {
            Dimension::Overworld => ChunkGeneratorType::Overworld(OverworldGenerator::new(
                None,
                BiomeSourceKind::overworld(seed),
                seed,
                &generation_pool,
            )),
            Dimension::Nether => ChunkGeneratorType::Nether(NetherGenerator::new(
                None,
                BiomeSourceKind::nether(seed),
                seed,
                &generation_pool,
            )),
            Dimension::End => ChunkGeneratorType::End(EndGenerator::new(
                None,
                BiomeSourceKind::end(seed),
                seed,
                &generation_pool,
            )),
        });

        let runtime =
            Arc::new(tokio::runtime::Runtime::new().expect("failed to create Tokio runtime"));

        let (dim_type, generator_name, sea_level) = match dimension {
            Dimension::Overworld => (&vanilla_dimension_types::OVERWORLD, "overworld", 63),
            Dimension::Nether => (&vanilla_dimension_types::THE_NETHER, "the_nether", 32),
            Dimension::End => (&vanilla_dimension_types::THE_END, "the_end", 0),
        };
        let generation_settings = WorldGenerationSettings {
            generator: Identifier::vanilla_static(generator_name),
            config: toml::Value::Table(toml::map::Map::new()),
            dimension_type: dim_type.key.clone(),
            min_y: dim_type.min_y,
            height: dim_type.height,
        };
        let damage_history = Arc::new(DamageHistory::default());
        let world = runtime
            .block_on(World::new_with_config(
                runtime.clone(),
                Identifier::vanilla_static(generator_name),
                dim_type,
                seed as i64,
                WorldConfig {
                    damage_history: Arc::clone(&damage_history),
                    game_time_source: GameTimeSource::Primary,
                    storage: WorldStorageConfig::RamOnly,
                    level_data_path: None,
                    generator: generator.clone(),
                    generation_settings,
                    view_distance: 2,
                    simulation_distance: 2,
                    max_chained_neighbor_updates: 1_000_000,
                    compression: None,
                    is_flat: false,
                    sea_level,
                    default_gamemode: GameType::Survival,
                    difficulty: Difficulty::Normal,
                },
                Arc::clone(&generation_pool),
            ))
            .expect("failed to create world");

        let driver_stop = Arc::new(AtomicBool::new(false));
        let driver_signal = DriverSignal::new();
        let requests = RequestCoordinator::new(world.chunk_map.clone(), Arc::clone(&driver_signal));
        let driver = {
            let world = Arc::clone(&world);
            let driver_stop = Arc::clone(&driver_stop);
            let signal = Arc::clone(&driver_signal);
            let requests = Arc::clone(&requests);
            std::thread::Builder::new()
                .name("steelgen-drive".into())
                .spawn(move || {
                    let mut tick_count = 0u64;
                    while !driver_stop.load(Ordering::Acquire) {
                        world.chunk_map.tick_game(&world, tick_count, 0, false);
                        requests.expire_idle(RETIRED_IDLE_TIMEOUT);
                        tick_count = tick_count.wrapping_add(1);
                        if signal.idle() {
                            if tick_count % 50 == 0 {
                                trim_allocator();
                            }
                            signal.wait(Duration::from_millis(100));
                        } else {
                            std::thread::sleep(Duration::from_millis(1));
                        }
                    }
                })
                .expect("failed to spawn scheduling driver thread")
        };

        Self {
            requests,
            world,
            runtime,
            _damage_history: damage_history,
            driver: Some(driver),
            driver_stop,
        }
    }

    /// Generate a fully decorated chunk at `(chunk_x, chunk_z)`.
    ///
    /// Requests the 3×3 neighborhood at `Features` status via SteelMC's
    /// scheduler so cross-border decorations (trees, structures, ...) are
    /// applied before the target is returned, then blocks until ready. The
    /// returned [`Chunk`] holds the full dimension column (e.g. `y = -64 .. 320`
    /// for the overworld, `y = 0 .. 256` for the nether and the end); read
    /// blocks with [`Chunk::get_block_state`].
    ///
    /// # Panics
    /// Panics if the request is not satisfied within 60 seconds.
    #[must_use]
    pub fn generate_with_structures(&self, chunk_x: i32, chunk_z: i32) -> Chunk {
        let center = ChunkPos::new(chunk_x, chunk_z);
        let holder = self.requests.request(center);
        let chunk = holder
            .try_chunk(ChunkStatus::Features)
            .expect("requested chunk must be at Features status");
        self.clone_from_chunk(chunk, center)
    }

    /// Finalize and clone a chunk's sections out of the world into a fresh
    /// [`Chunk`] backed by the same world.
    #[must_use]
    fn clone_from_chunk(&self, chunk: &Chunk, center: ChunkPos) -> Chunk {
        let min_y = chunk.min_y();
        let height = chunk.height();
        let source = chunk.sections();
        let section_count = source.sections.len();

        // `ChunkSection`'s block palette is private, so read the generated
        // states through the bulk column API and rebuild compact palettes.
        let mut block_cubes: Vec<_> = (0..section_count)
            .map(|_| Box::new([[[BlockStateId::default(); 16]; 16]; 16]))
            .collect();
        let mut column = Vec::new();
        for x in 0..16 {
            for z in 0..16 {
                source.read_column_into(x, z, &mut column);
                for (relative_y, &state) in column.iter().enumerate() {
                    let section_index = relative_y / 16;
                    let y = relative_y % 16;
                    block_cubes[section_index][y][z][x] = state;
                }
            }
        }
        let biome_values = source.read_all_biomes();

        let mut sections = Vec::with_capacity(section_count);
        for (section_index, block_cube) in block_cubes.into_iter().enumerate() {
            let mut biome_cube = Box::new([[[0u16; 4]; 4]; 4]);
            let biome_base = section_index * 64;
            for qy in 0..4 {
                for qz in 0..4 {
                    for qx in 0..4 {
                        biome_cube[qy][qz][qx] = biome_values[biome_base + qy * 16 + qz * 4 + qx];
                    }
                }
            }

            let mut section = ChunkSection::new_with_biomes(
                BlockPalette::from_cube(block_cube),
                BiomePalette::from_cube(biome_cube),
            );
            section.recalculate_counts();
            sections.push(section);
        }

        Chunk::new(
            Sections::from_owned(sections.into_boxed_slice()),
            center,
            min_y,
            height,
            Arc::downgrade(&self.world),
        )
    }
}

impl Drop for WorldgenContext {
    fn drop(&mut self) {
        // Stop the scheduling driver, then drain in-flight chunk-runtime tasks
        // while the world is still alive (steel-core's generator context panics
        // if a task runs after its world has been dropped). Retained request
        // tickets are released when `requests` drops after this body.
        self.driver_stop.store(true, Ordering::Release);
        if let Some(driver) = self.driver.take() {
            let _ = driver.join();
        }
        self.world.chunk_map.stop_generation_refill_loop();
        self.world.chunk_map.task_tracker.close();
        let tracker = &self.world.chunk_map.task_tracker;
        if !tracker.is_empty() {
            self.runtime.block_on(tracker.wait());
        }
    }
}

/// Maps SteelMC biome IDs to the alphabetical rank of their key in the target
/// data version. Built once, after [`initialize`] has populated the registry.
///
/// SteelMC's registry order is not guaranteed to be alphabetical (it follows
/// the order biome files are enumerated at build time), so the translation has
/// to use the actual registry rather than assuming `steel_biome_id == rank`.
static BIOME_TRANSLATION: OnceLock<Vec<u16>> = OnceLock::new();

/// Returns `translation` where `translation[steel_biome_id]` is the index of
/// that biome in the alphabetically sorted key list of the *target* Minecraft
/// data version (see [`generated::BIOME_KEYS_BY_TARGET_RANK`]).
///
/// The target data version may contain biomes the pinned SteelMC does not know
/// about, so this cannot be computed from SteelMC's registry alone.
#[must_use]
pub fn biome_translation() -> &'static [u16] {
    BIOME_TRANSLATION.get_or_init(|| {
        let ranks: HashMap<&str, u16> = generated::BIOME_KEYS_BY_TARGET_RANK
            .iter()
            .enumerate()
            .map(|(rank, key)| (*key, rank as u16))
            .collect();

        let mut translation = vec![0u16; REGISTRY.biomes.len()];
        for (id, biome) in REGISTRY.biomes.iter() {
            let key = biome.key.to_string();
            translation[id] = *ranks
                .get(key.as_str())
                .unwrap_or_else(|| panic!("biome {key} is missing from the target data version"));
        }
        translation
    })
}

/// Rewrites a section's biome palette so every biome ID is the alphabetical
/// rank of its key (see [`biome_translation`]).
fn remap_biomes(section: &SectionHolder, translation: &[u16]) {
    let mut guard = section.write();

    // A homogeneous section has a single palette value, so remap it in O(1)
    // rather than expanding to (and collapsing from) a 64-cell building cube.
    if matches!(&guard.biomes, BiomePalette::Homogeneous(_)) {
        if let BiomePalette::Homogeneous(biome) = &mut guard.biomes {
            *biome = translation[*biome as usize];
        }
        return;
    }

    guard.biomes.finalize_building();
    guard.biomes.enter_building_mode();
    for qy in 0..4 {
        for qz in 0..4 {
            for qx in 0..4 {
                let id = guard.biomes.get(qx, qy, qz);
                guard.biomes.set(qx, qy, qz, translation[id as usize]);
            }
        }
    }
    guard.biomes.finalize_building();
}

/// Serialize a chunk's sections (block states and biomes) into the raw network
/// section byte stream a client-side `ChunkData.Section` reader consumes.
///
/// Sections must already carry current counters; chunks from
/// [`WorldgenContext::generate_with_structures`] do. Block-state IDs are
/// translated from the pinned SteelMC registry to the target Minecraft version
/// (see [`generated::BLOCK_STATE_TRANSLATION`]) and biome IDs are normalized to
/// alphabetical key order (see [`biome_translation`]), making the output
/// identical across builds and independent of SteelMC's data version.
#[must_use]
pub fn serialize_chunk_sections(chunk: &Chunk) -> Vec<u8> {
    let block_translation = &generated::BLOCK_STATE_TRANSLATION;
    let sections = chunk.sections();

    // Biome IDs are plain palette values without registry validation, so they
    // can be remapped in place before the section is re-encoded.
    let translation = biome_translation();
    for section in &sections.sections {
        remap_biomes(section, translation);
    }

    // Block-state IDs are *validated* by SteelMC, so a target-version ID cannot
    // be written back into the SteelMC chunk. Translate while serializing
    // instead, reading the states in bulk because `ChunkSection`'s palette is
    // private.
    let mut block_cubes: Vec<_> = (0..sections.sections.len())
        .map(|_| Box::new([[[BlockStateId::default(); 16]; 16]; 16]))
        .collect();
    let mut column = Vec::new();
    for x in 0..16 {
        for z in 0..16 {
            sections.read_column_into(x, z, &mut column);
            for (relative_y, &state) in column.iter().enumerate() {
                let section_index = relative_y / 16;
                let y = relative_y % 16;
                block_cubes[section_index][y][z][x] =
                    BlockStateId(block_translation[state.0 as usize]);
            }
        }
    }

    let biome_values = sections.read_all_biomes();
    let mut cursor = Cursor::new(Vec::new());
    for (section_index, block_cube) in block_cubes.into_iter().enumerate() {
        let source = sections.sections[section_index].read();
        // Translation preserves air/fluid classification, so the source
        // counters remain correct for the translated states.
        source
            .non_empty_block_count()
            .write(&mut cursor)
            .expect("Failed to write block count");
        source
            .fluid_count()
            .write(&mut cursor)
            .expect("Failed to write fluid count");
        drop(source);

        BlockPalette::from_cube(block_cube)
            .write(&mut cursor)
            .expect("Failed to write block states");

        // Rewrite biome palette so that every block has an associated biome
        // TODO(26.4): revert and use SteelMC's generated palette
        let biome_base = section_index * 64;
        let mut biome_cube = Box::new([[[0u16; 16]; 16]; 16]);
        for y in 0..16 {
            for z in 0..16 {
                for x in 0..16 {
                    biome_cube[y][z][x] =
                        biome_values[biome_base + (y / 4) * 16 + (z / 4) * 4 + x / 4];
                }
            }
        }
        PalettedContainer::<u16, 16>::from_cube(biome_cube)
            .write(&mut cursor)
            .expect("Failed to write biomes");
    }
    cursor.into_inner()
}

#[cfg(test)]
mod tests {
    use super::*;
    use steel_registry::RegistryExt;
    use steel_registry::vanilla_blocks;
    use steel_utils::BlockPos;

    #[test]
    fn generate_with_structures_returns_terrain() {
        initialize();

        let ctx = WorldgenContext::new(42, Dimension::Overworld);
        let chunk = ctx.generate_with_structures(0, 0);

        // Above the overworld build limit — should be air
        let top = chunk.get_block_state(BlockPos::new(0, 320, 0));
        assert_eq!(top, vanilla_blocks::AIR.default_state());

        // Scan downward from build limit to find the first non-air block (the surface)
        let mut surface_y = None;
        for y in (0..319).rev() {
            let state = chunk.get_block_state(BlockPos::new(0, y, 0));
            if state != vanilla_blocks::AIR.default_state() {
                surface_y = Some(y);
                break;
            }
        }
        assert!(
            surface_y.is_some(),
            "expected solid terrain somewhere in this chunk"
        );

        // Below min_y — should be air (void)
        let void = chunk.get_block_state(BlockPos::new(0, -65, 0));
        assert_eq!(void, vanilla_blocks::AIR.default_state());
    }

    #[test]
    fn generate_with_structures_is_repeatable() {
        initialize();

        let ctx = WorldgenContext::new(42, Dimension::Overworld);
        let first = ctx.generate_with_structures(0, 0);
        let second = ctx.generate_with_structures(0, 0);

        let min_y = first.min_y();
        let height = first.height();
        let mut differing = 0_u64;
        for y in (min_y..min_y + height).step_by(1) {
            for z in 0..16 {
                for x in 0..16 {
                    let a = first.get_block_state(BlockPos::new(x, y, z));
                    let b = second.get_block_state(BlockPos::new(x, y, z));
                    if a != b {
                        differing += 1;
                    }
                }
            }
        }
        assert_eq!(
            differing, 0,
            "feature decoration is nondeterministic: {differing} blocks differ between runs"
        );
    }

    #[test]
    fn serialized_sections_are_not_empty() {
        initialize();

        let ctx = WorldgenContext::new(42, Dimension::Overworld);
        let chunk = ctx.generate_with_structures(0, 0);

        let bytes = serialize_chunk_sections(&chunk);
        assert!(
            !bytes.is_empty(),
            "serialized chunk sections must produce some data"
        );
    }

    #[test]
    fn biome_translation_maps_every_id_to_its_target_rank() {
        initialize();

        let translation = biome_translation();
        assert_eq!(translation.len(), REGISTRY.biomes.len());

        // SteelMC biome IDs are not guaranteed to be alphabetical (they depend
        // on the order its biome files were enumerated), so check the actual ID
        // against the rank of its key in the target list rather than assuming a
        // monotonically increasing translation.
        for (id, biome) in REGISTRY.biomes.iter() {
            let key = biome.key.to_string();
            let expected = generated::BIOME_KEYS_BY_TARGET_RANK
                .iter()
                .position(|candidate| *candidate == key)
                .unwrap_or_else(|| panic!("biome {key} is missing from the target data version"));
            assert_eq!(
                translation[id] as usize, expected,
                "biome {key} must map to its alphabetical rank in the target set"
            );
        }
    }

    #[test]
    fn serialize_normalizes_every_biome_cell_through_translation() {
        initialize();

        let ctx = WorldgenContext::new(42, Dimension::Overworld);
        let chunk = ctx.generate_with_structures(0, 0);

        // Replace every biome cell with a scrambled but valid registry ID so the
        // translation is genuinely exercised rather than being an identity (which
        // it is on filesystems where SteelMC happens to register alphabetically).
        let n = REGISTRY.biomes.len() as u16;
        let mut before: Vec<u16> = Vec::new();
        for section in &chunk.sections().sections {
            let mut guard = section.write();
            guard.biomes.enter_building_mode();
            for qy in 0..4 {
                for qz in 0..4 {
                    for qx in 0..4 {
                        let scrambled =
                            ((qy as u16 + 1) * 17 + (qz as u16 + 1) * 5 + qx as u16) % n;
                        before.push(scrambled);
                        guard.biomes.set(qx, qy, qz, scrambled);
                    }
                }
            }
            guard.biomes.finalize_building();
        }

        let _ = serialize_chunk_sections(&chunk);

        let translation = biome_translation();
        let mut idx = 0;
        for section in &chunk.sections().sections {
            let guard = section.read();
            for qy in 0..4 {
                for qz in 0..4 {
                    for qx in 0..4 {
                        let after = guard.biomes.get(qx, qy, qz);
                        assert_eq!(
                            after, translation[before[idx] as usize],
                            "serialization must rewrite every biome cell to the alphabetical rank of its key"
                        );
                        idx += 1;
                    }
                }
            }
        }
    }

    #[test]
    fn concurrent_generation_does_not_race() {
        // Contiguous chunks generated from 8 threads: the pattern that used to
        // panic inside SteelMC's `ChunkGenerationTask::new` (see
        // examples/burst_race.rs).
        initialize();

        let ctx = Arc::new(WorldgenContext::new(42, Dimension::Overworld));
        const SIDE: i32 = 9;
        let half = SIDE / 2;
        let positions: Vec<(i32, i32)> = (0..SIDE)
            .flat_map(|dz| (0..SIDE).map(move |dx| (dx - half, dz - half)))
            .collect();
        let work = Arc::new(positions);
        let next = Arc::new(std::sync::atomic::AtomicUsize::new(0));

        let mut handles = Vec::new();
        for _ in 0..8 {
            let ctx = Arc::clone(&ctx);
            let work = Arc::clone(&work);
            let next = Arc::clone(&next);
            handles.push(
                std::thread::Builder::new()
                    .stack_size(steel_utils::threading::DEBUG_STACK_SIZE)
                    .spawn(move || {
                        let mut generated = 0usize;
                        loop {
                            let i = next.fetch_add(1, Ordering::Relaxed);
                            if i >= work.len() {
                                break;
                            }
                            let (x, z) = work[i];
                            let chunk = ctx.generate_with_structures(x, z);
                            assert!(
                                !chunk.sections().sections.is_empty(),
                                "chunk ({x},{z}) must have generated sections"
                            );
                            generated += 1;
                        }
                        generated
                    })
                    .expect("failed to spawn generation worker"),
            );
        }

        let mut total = 0usize;
        for handle in handles {
            total += handle.join().expect("worker thread panicked");
        }
        assert_eq!(total, work.len(), "every requested chunk must be generated");
    }

    #[test]
    fn nether_and_end_generate_terrain() {
        initialize();

        for dimension in [Dimension::Nether, Dimension::End] {
            let ctx = WorldgenContext::new(42, dimension);
            let chunk = ctx.generate_with_structures(0, 0);

            // The nether and the end both have min_y 0 and height 256 per the
            // dimension types, so a chunk must hold exactly 16 sections.
            let min_y = chunk.min_y();
            let height = chunk.height();
            assert_eq!(min_y, 0, "{dimension:?} chunks must start at y=0");
            assert_eq!(height, 256, "{dimension:?} chunks must be 256 blocks tall");
            assert_eq!(chunk.sections().sections.len(), 16);

            // Spawn chunk must contain solid terrain somewhere.
            let mut solid_blocks = 0_u64;
            for y in min_y..min_y + height {
                let state = chunk.get_block_state(BlockPos::new(0, y, 0));
                if state != vanilla_blocks::AIR.default_state() {
                    solid_blocks += 1;
                }
            }
            assert!(
                solid_blocks > 0,
                "{dimension:?} chunk (0,0) must contain solid terrain"
            );
        }
    }
}
