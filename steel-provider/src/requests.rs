//! Concurrent chunk requests with retained tickets.
//!
//! Every caller issues its own independent `Features` request; completed
//! requests keep their ticket handles ("retired") until no active request is
//! within [`RETENTION_MARGIN`] of them, so nearby chunks do not unload and get
//! regenerated between related requests. Retaining tickets also keeps the
//! generation neighborhood complete while work is in flight, which is what the
//! old serializing batch worked around.

use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

use steel_core::chunk::chunk_holder::ChunkHolder;
use steel_core::chunk::chunk_map::ChunkMap;
use steel_core::chunk::chunk_pyramid::GENERATION_PYRAMID;
use steel_core::chunk::chunk_request::{ChunkRequestHandle, ChunkRequestState, ChunkTicketKind};
use steel_core::chunk::status::ChunkStatus;
use steel_utils::ChunkPos;
use steel_utils::locks::SyncMutex;

/// Wake-up channel for the scheduling driver. The driver advances scheduling
/// on a fixed cadence while any request is live and sleeps long when idle so it
/// burns no CPU between bursts.
pub(crate) struct DriverSignal {
    /// Number of live requests.
    inflight: AtomicUsize,
    cvar: Condvar,
    mutex: Mutex<()>,
}

impl DriverSignal {
    pub(crate) fn new() -> Arc<Self> {
        Arc::new(Self {
            inflight: AtomicUsize::new(0),
            cvar: Condvar::new(),
            mutex: Mutex::new(()),
        })
    }

    /// True when no request is live, so the driver may sleep long.
    pub(crate) fn idle(&self) -> bool {
        self.inflight.load(Ordering::Acquire) == 0
    }

    /// Timed wait; returns on wake or when `timeout` elapses.
    pub(crate) fn wait(&self, timeout: Duration) {
        let guard = self
            .mutex
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let _ = self.cvar.wait_timeout(guard, timeout);
    }

    /// Wake the driver (used when the first request goes live).
    pub(crate) fn wake(&self) {
        let guard = self
            .mutex
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        self.cvar.notify_one();
        drop(guard);
    }

    /// Mark one request live; returns true if the driver must wake.
    fn begin(&self) -> bool {
        self.inflight.fetch_add(1, Ordering::Relaxed) == 0
    }

    /// Mark one request finished.
    fn end(&self) {
        self.inflight.fetch_sub(1, Ordering::Relaxed);
    }
}

/// How long a single chunk request may take before the caller gives up.
const REQUEST_TIMEOUT: Duration = Duration::from_secs(60);

/// How often a caller re-polls its request.
const POLL_INTERVAL: Duration = Duration::from_millis(1);

/// Chunk status requested for the target and its neighborhood.
const REQUESTED_STATUS: ChunkStatus = ChunkStatus::Features;

/// Radius of the `Features` square requested around the target chunk. This is the
/// distance at which the target's terrain dependencies lie.
const REQUEST_RADIUS: u8 = GENERATION_PYRAMID
    .get_step_to(REQUESTED_STATUS)
    .get_accumulated_radius_of(ChunkStatus::Terrain) as u8;

/// Maximum Chebyshev distance the generation dependencies of a requested chunk extend.
const MAX_GENERATION_HALO: i32 = GENERATION_PYRAMID
    .get_step_to(REQUESTED_STATUS)
    .get_accumulated_radius_of(ChunkStatus::Empty) as i32;

/// Chebyshev margin applied when deciding whether a retired request still
/// overlaps live work.
const RETENTION_MARGIN: i32 = MAX_GENERATION_HALO + REQUEST_RADIUS as i32;

/// Inclusive chunk-space bounding box `(min_x, min_z, max_x, max_z)`.
type Region = (i32, i32, i32, i32);

/// A completed request whose ticket handle is retained.
struct Retired {
    /// Never read; kept so its `Drop` (ticket release) runs at the right time.
    _handle: ChunkRequestHandle,
    region: Region,
}

#[derive(Default)]
struct Inner {
    /// `(id, region)` for every request currently in flight.
    active: Vec<(u64, Region)>,
    retired: Vec<Retired>,
    /// When the last active request finished, while only retired handles remain.
    idle_since: Option<Instant>,
}

/// Coordinates concurrent chunk requests, retaining tickets to avoid churn.
pub(crate) struct RequestCoordinator {
    chunk_map: Arc<ChunkMap>,
    driver_signal: Arc<DriverSignal>,
    inner: SyncMutex<Inner>,
    next_id: AtomicU64,
}

/// Removes an in-flight request and releases its driver signal on every exit path.
struct ActiveRequest<'a> {
    coordinator: &'a RequestCoordinator,
    id: u64,
    signal_started: bool,
    finished: bool,
}

impl<'a> ActiveRequest<'a> {
    fn new(coordinator: &'a RequestCoordinator, id: u64) -> Self {
        Self {
            coordinator,
            id,
            signal_started: false,
            finished: false,
        }
    }

    fn start_signal(&mut self) {
        let must_wake = self.coordinator.driver_signal.begin();
        self.signal_started = true;
        if must_wake {
            self.coordinator.driver_signal.wake();
        }
    }

    fn finish(mut self, handle: ChunkRequestHandle, region: Region) {
        {
            let mut inner = self.coordinator.inner.lock();
            inner.active.retain(|(active_id, _)| *active_id != self.id);
            inner.retired.push(Retired {
                _handle: handle,
                region,
            });
            prune(&mut inner);
        }
        if self.signal_started {
            self.coordinator.driver_signal.end();
            self.signal_started = false;
        }
        self.finished = true;
    }
}

impl Drop for ActiveRequest<'_> {
    fn drop(&mut self) {
        if self.signal_started {
            self.coordinator.driver_signal.end();
            self.signal_started = false;
        }
        if !self.finished {
            let mut inner = self.coordinator.inner.lock();
            inner.active.retain(|(active_id, _)| *active_id != self.id);
            prune(&mut inner);
        }
    }
}

impl RequestCoordinator {
    pub(crate) fn new(chunk_map: Arc<ChunkMap>, driver_signal: Arc<DriverSignal>) -> Arc<Self> {
        Arc::new(Self {
            chunk_map,
            driver_signal,
            inner: SyncMutex::new(Inner::default()),
            next_id: AtomicU64::new(0),
        })
    }

    /// Request the `Features` neighborhood around `center` and block until
    /// it is ready, returning the center's holder.
    pub(crate) fn request(&self, center: ChunkPos) -> Arc<ChunkHolder> {
        let region = region_of(center);
        let id = self.next_id.fetch_add(1, Ordering::Relaxed);
        {
            let mut inner = self.inner.lock();
            inner.active.push((id, region));
            inner.idle_since = None;
        }
        let mut active = ActiveRequest::new(self, id);

        let handle = self.chunk_map.request_square(
            center,
            REQUEST_RADIUS,
            REQUESTED_STATUS,
            ChunkTicketKind::Pregen,
        );
        active.start_signal();

        let deadline = Instant::now() + REQUEST_TIMEOUT;
        loop {
            match handle.poll() {
                ChunkRequestState::Ready => break,
                ChunkRequestState::Cancelled => panic!("chunk request was cancelled"),
                ChunkRequestState::Pending { .. } => {
                    if Instant::now() >= deadline {
                        panic!(
                            "chunk generation for {center:?} did not finish within {REQUEST_TIMEOUT:?}"
                        );
                    }
                    std::thread::sleep(POLL_INTERVAL);
                }
            }
        }

        let ready = handle
            .ready_chunks()
            .expect("ready request must expose its holders");
        let holder = ready
            .holders
            .into_iter()
            .find(|h| h.get_pos() == center)
            .expect("ready request must contain the requested center");

        active.finish(handle, region);
        holder
    }

    /// Drops retained request handles after `timeout` with no active requests.
    /// Their ticket releases make the chunks unloadable on the driver's next ticks,
    /// so an idle provider stops holding generated chunks while its context stays warm.
    pub(crate) fn expire_idle(&self, timeout: Duration) {
        let mut inner = self.inner.lock();
        if !inner.active.is_empty() || inner.retired.is_empty() {
            inner.idle_since = None;
            return;
        }
        let now = Instant::now();
        let Some(since) = inner.idle_since else {
            inner.idle_since = Some(now);
            return;
        };
        if now.duration_since(since) >= timeout {
            inner.retired.clear();
            inner.idle_since = None;
        }
    }
}

/// Drop retired handles that no active request can still need. While nothing is
/// active, all retired handles are kept so a subsequent nearby request cannot
/// race an in-progress unload.
fn prune(inner: &mut Inner) {
    let Inner { active, retired, .. } = inner;
    if active.is_empty() {
        return;
    }
    retired.retain(|r| active.iter().any(|(_, a)| regions_overlap(*a, r.region)));
}

/// The requested square around `center` covered by a request.
fn region_of(center: ChunkPos) -> Region {
    let radius = i32::from(REQUEST_RADIUS);
    (
        center.0.x - radius,
        center.0.y - radius,
        center.0.x + radius,
        center.0.y + radius,
    )
}

/// Whether the generation halos of two regions can still overlap.
fn regions_overlap(a: Region, b: Region) -> bool {
    let (ax0, az0, ax1, az1) = a;
    let (bx0, bz0, bx1, bz1) = b;
    ax0 - RETENTION_MARGIN <= bx1 + RETENTION_MARGIN
        && bx0 - RETENTION_MARGIN <= ax1 + RETENTION_MARGIN
        && az0 - RETENTION_MARGIN <= bz1 + RETENTION_MARGIN
        && bz0 - RETENTION_MARGIN <= az1 + RETENTION_MARGIN
}
