package com.bluedragonmc.steelworldgen;

import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Point;
import net.minestom.server.instance.block.Block;
import net.minestom.server.instance.generator.GenerationUnit;
import net.minestom.server.instance.generator.Generator;
import net.minestom.server.instance.generator.GeneratorImpl;
import net.minestom.server.instance.palette.Palette;
import net.minestom.server.network.NetworkBuffer;
import net.minestom.server.network.packet.server.play.data.ChunkData;
import net.minestom.server.registry.DynamicRegistry;
import net.minestom.server.registry.RegistryKey;
import net.minestom.server.world.biome.Biome;
import org.jspecify.annotations.NonNull;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

class SteelWorldGenerator implements Generator {
    private final long seed;
    private final Dimension dimension;
    private final SteelWorldGenServer server;

    /**
     * Maps SteelMC biome registry IDs to Minestom biome registry keys.
     */
    private static final RegistryKey<Biome>[] BIOMES_BY_STEEL_ID = buildBiomeMapping();

    /**
     * SteelMC biome registry IDs mapped to Minestom biome registry IDs.
     * Built alongside {@link #BIOMES_BY_STEEL_ID}; see that field for the
     * rationale behind the ordering.
     */
    private static final int[] BIOME_IDS_BY_STEEL_ID = buildBiomeIdMapping();

    private static final NetworkBuffer.Type<ChunkData.Section> SECTION_SERIALIZER =
            ChunkData.Section.networkType(MinecraftServer.getBiomeRegistry().size());

    @SuppressWarnings("unchecked")
    private static RegistryKey<Biome>[] buildBiomeMapping() {
        DynamicRegistry<Biome> registry = MinecraftServer.getBiomeRegistry();
        List<RegistryKey<Biome>> keys = new ArrayList<>(registry.size());
        for (int id = 0; id < registry.size(); id++) {
            RegistryKey<Biome> key = registry.getKey(id);
            if (key != null) keys.add(key);
        }
        keys.sort(Comparator.comparing(key -> key.key().asString()));
        return keys.toArray(new RegistryKey[0]);
    }

    private static int[] buildBiomeIdMapping() {
        DynamicRegistry<Biome> registry = MinecraftServer.getBiomeRegistry();
        RegistryKey<Biome>[] keys = BIOMES_BY_STEEL_ID;
        int[] ids = new int[keys.length];
        for (int i = 0; i < keys.length; i++) {
            ids[i] = registry.getId(keys[i]);
        }
        return ids;
    }

    SteelWorldGenerator(long seed, Dimension dimension, SteelWorldGenServer server) {
        this.seed = seed;
        this.dimension = dimension;
        this.server = server;
    }

    private byte[] generateChunkSections(int chunkX, int chunkZ) {
        try {
            return server.requestChunk(seed, dimension, chunkX, chunkZ);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to generate chunk " + chunkX + "," + chunkZ, e);
        }
    }

    @Override
    public void generate(@NonNull GenerationUnit unit) {
        if (unit.absoluteStart().chunkX() + 1 != unit.absoluteEnd().chunkX() || unit.absoluteStart().chunkZ() + 1 != unit.absoluteEnd().chunkZ()) {
            throw new IllegalArgumentException("Expected generation unit to be a single chunk");
        }

        byte[] data = generateChunkSections(unit.absoluteStart().chunkX(), unit.absoluteStart().chunkZ());
        NetworkBuffer sectionsBuffer = NetworkBuffer.wrap(data, 0, data.length, MinecraftServer.getRegistries());

        Point start = unit.absoluteStart();
        final int blockX = start.blockX();
        final int blockZ = start.blockZ();
        final int baseBlockY = start.blockY();

        List<GenerationUnit> chunkSections = null;
        if (unit.modifier() instanceof GeneratorImpl.AreaModifierImpl chunkModifier) {
            chunkSections = chunkModifier.sections();
        }

        int sectionIndex = 0;
        while (sectionsBuffer.readableBytes() > 0) {
            ChunkData.Section section = sectionsBuffer.read(SECTION_SERIALIZER);

            if (chunkSections != null && sectionIndex < chunkSections.size()
                    && chunkSections.get(sectionIndex).modifier() instanceof GeneratorImpl.SectionModifierImpl sm) {
                sm.genSection().blocks().copyFrom(section.blockStates());
                final Palette targetBiomes = sm.genSection().biomes();
                targetBiomes.setAll((x, y, z) ->
                        BIOME_IDS_BY_STEEL_ID[section.biomes().get(x, y, z)]);

                // Workaround for a Minestom bug where invalid biome palettes are sent, crashing the client.
                // TODO: remove this
                targetBiomes.optimize(Palette.Optimization.SIZE);
            } else {
                int baseY = baseBlockY + sectionIndex * 16;
                section.blockStates().getAllPresent((x, y, z, state) ->
                        unit.modifier().setBlock(
                                x + blockX, baseY + y, z + blockZ,
                                Block.fromStateId(state)
                        )
                );
                section.biomes().getAll((x, y, z, biome) ->
                        unit.modifier().setBiome(
                                x + blockX, baseY + y, z + blockZ,
                                BIOMES_BY_STEEL_ID[biome]
                        )
                );
            }
            sectionIndex++;
        }
    }
}
