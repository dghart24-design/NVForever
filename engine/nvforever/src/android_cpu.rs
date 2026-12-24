//! Android: where the game's frame threads run, and how much processor speed they ask for.
//!
//! [observed 2026-12-24, Retroid Pocket 6 (Snapdragon 8 Gen 2), Doc Mitchell's house, 1080p
//! and 720p alike] A frame took 41 ms while the timed GPU passes took 7 ms and the whole game kept
//! 0.8 of a core busy: the frame waits on the processor's side, not on the GPU's passes. A phone
//! chip mixes slow and fast cores, and its governor clocks a thread by how busy it has been, so
//! a frame thread that often sleeps can stay slow [hypothesis: that this is part of those 41 ms;
//! the frame split's THREADS and RENDER rows are there to tell]. Three requests, each harmless
//! where the system refuses it:
//!
//! - **Cores.** The main thread, the render thread and Bevy's compute threads (which the two
//!   wait for inside a frame) keep off the slowest cluster ([`fast_cores`]). The loading and
//!   pipeline threads keep every core. `cpu-cache-placement=off` in `[Settings]` of
//!   NVForever.ini leaves all of it alone (cpu_placement.rs).
//! - **Priority.** The main and render threads run at nice -8, Android's
//!   `THREAD_PRIORITY_URGENT_DISPLAY` [documented: developer.android.com, `android.os.Process`];
//!   the audio callback's stays above it.
//! - **Clocks.** A performance hint session (Android 13 and later) for those two threads, told
//!   each frame's length against [`TARGET`], so the system can raise or lower the clocks for it
//!   [documented: developer.android.com, NDK "Performance Hint Manager"]. Its functions are looked
//!   up at run time, as older systems have none.

#[cfg(any(target_os = "android", test))]
use std::time::Duration;

/// The fewest cores left for the frame threads: fewer would crowd them [design].
#[cfg(any(target_os = "android", test))]
const MIN_FAST: usize = 4;

/// The frame length the hint session aims at: 60 frames a second [design].
#[cfg(any(target_os = "android", test))]
const TARGET: Duration = Duration::from_nanos(16_666_667);

/// The cores of `(core, top clock in kHz)` that are not of the slowest cluster; `None` where
/// every core has one top clock, or fewer than [`MIN_FAST`] would be left.
#[cfg(any(target_os = "android", test))]
fn fast_cores(cores: &[(usize, u64)]) -> Option<Vec<usize>> {
    let slowest = cores.iter().map(|c| c.1).min()?;
    let fast: Vec<usize> = cores.iter().filter(|c| c.1 > slowest).map(|c| c.0).collect();
    (fast.len() >= MIN_FAST).then_some(fast)
}

/// The nanoseconds a frame of `took` is reported as: at least one, as the interface asks.
#[cfg(any(target_os = "android", test))]
fn reported(took: Duration) -> i64 {
    i64::try_from(took.as_nanos()).unwrap_or(i64::MAX).max(1)
}

#[cfg(target_os = "android")]
pub(crate) use system::{choose, compute_thread, FrameThreadsPlugin};

#[cfg(target_os = "android")]
mod system {
    use super::{fast_cores, reported, TARGET};
    use bevy::prelude::*;
    use bevy::render::{Render, RenderApp, RenderSystems};
    use std::ffi::c_void;
    use std::sync::atomic::{AtomicI32, Ordering};
    use std::sync::OnceLock;
    use std::time::Instant;

    /// The frame threads' cores ([`choose`]); not set where the placement is off.
    static FAST: OnceLock<Vec<usize>> = OnceLock::new();
    /// The main thread's id, for the hint session made on the render thread.
    static MAIN: AtomicI32 = AtomicI32::new(0);

    /// Picks the frame threads' cores (cpu_placement.rs, before any thread pool starts); the
    /// log line.
    pub(crate) fn choose() -> String {
        let clock = |core: usize| std::fs::read_to_string(format!("/sys/devices/system/cpu/cpu{core}/cpufreq/cpuinfo_max_freq")).ok()?.trim().parse::<u64>().ok();
        let allowed = allowed();
        let cores: Vec<(usize, u64)> = allowed.iter().filter_map(|&c| Some((c, clock(c)?))).collect();
        if cores.len() != allowed.len() {
            return "cpu placement: the cores' clocks are not readable, nothing to do".into();
        }
        match fast_cores(&cores) {
            Some(fast) => {
                let line = format!("cpu placement: the frame threads on cores {fast:?} of {cores:?} (core, top kHz)");
                let _ = FAST.set(fast);
                line
            }
            None => format!("cpu placement: no slower cluster to keep off among {cores:?} (core, top kHz), nothing to do"),
        }
    }

    /// The cores this thread may run on now.
    fn allowed() -> Vec<usize> {
        // SAFETY: a zeroed cpu_set_t is the empty set; the call writes at most its size.
        unsafe {
            let mut set: libc::cpu_set_t = std::mem::zeroed();
            if libc::sched_getaffinity(0, size_of::<libc::cpu_set_t>(), &mut set) != 0 {
                return Vec::new();
            }
            (0..libc::CPU_SETSIZE as usize).filter(|&c| libc::CPU_ISSET(c, &set)).collect()
        }
    }

    /// The calling thread onto the frame threads' cores; whether it was asked and taken.
    fn onto_fast_cores() -> bool {
        let Some(fast) = FAST.get() else { return false };
        // SAFETY: as `allowed`; every core is one `allowed` returned, under CPU_SETSIZE.
        unsafe {
            let mut set: libc::cpu_set_t = std::mem::zeroed();
            for &core in fast {
                libc::CPU_SET(core, &mut set);
            }
            libc::sched_setaffinity(0, size_of::<libc::cpu_set_t>(), &set) == 0
        }
    }

    /// Each of Bevy's compute threads as it starts (`task_pools`).
    pub(crate) fn compute_thread() {
        onto_fast_cores();
    }

    /// The calling thread's id, after placing it and raising its priority.
    fn frame_thread(name: &str) -> i32 {
        let placed = onto_fast_cores();
        // SAFETY: plain calls on the calling thread's own id; the parameter outlives its call.
        let (id, raised) = unsafe {
            let id = libc::gettid();
            // A thread started from here later (a loader, a bake) would take the priority over
            // too; this flag starts it at nice 0 [documented: sched(7), "Resetting scheduling
            // policy for child processes"]. The cores it does take over.
            let normal: libc::sched_param = std::mem::zeroed();
            libc::sched_setscheduler(0, libc::SCHED_NORMAL | libc::SCHED_RESET_ON_FORK, &normal);
            (id, libc::setpriority(libc::PRIO_PROCESS, id as libc::id_t, -8) == 0)
        };
        info!("cpu placement: the {name} thread: fast cores {placed}, raised priority {raised}");
        id
    }

    /// Android's performance hint functions [documented: NDK `android/performance_hint.h`,
    /// API level 33].
    struct Hints {
        report: unsafe extern "C" fn(*mut c_void, i64) -> i32,
        session: *mut c_void,
    }
    // SAFETY: a session may be used from any thread, one call at a time; the resource that
    // holds it is only reached mutably.
    unsafe impl Send for Hints {}
    unsafe impl Sync for Hints {}

    impl Hints {
        fn new(threads: &[i32]) -> Result<Self, &'static str> {
            // SAFETY: the library stays loaded for the process's life; the names and signatures
            // are the header's, and each pointer is checked before it is used.
            unsafe {
                let library = libc::dlopen(c"libandroid.so".as_ptr(), libc::RTLD_NOW);
                if library.is_null() {
                    return Err("libandroid.so did not open");
                }
                let manager = libc::dlsym(library, c"APerformanceHint_getManager".as_ptr());
                let create = libc::dlsym(library, c"APerformanceHint_createSession".as_ptr());
                let report = libc::dlsym(library, c"APerformanceHint_reportActualWorkDuration".as_ptr());
                if manager.is_null() || create.is_null() || report.is_null() {
                    return Err("this Android version has no performance hints");
                }
                let manager: unsafe extern "C" fn() -> *mut c_void = std::mem::transmute(manager);
                let create: unsafe extern "C" fn(*mut c_void, *const i32, usize, i64) -> *mut c_void = std::mem::transmute(create);
                let manager = manager();
                if manager.is_null() {
                    return Err("no performance hint manager");
                }
                let session = create(manager, threads.as_ptr(), threads.len(), reported(TARGET));
                if session.is_null() {
                    return Err("this device does not support performance hints");
                }
                Ok(Self { report: std::mem::transmute::<*mut c_void, unsafe extern "C" fn(*mut c_void, i64) -> i32>(report), session })
            }
        }
    }

    #[derive(Resource, Default)]
    struct RenderThread {
        placed: bool,
        began: Option<Instant>,
        hints: Option<Hints>,
    }

    /// Places the main and the render thread on their first frame and reports each frame.
    pub(crate) struct FrameThreadsPlugin;

    impl Plugin for FrameThreadsPlugin {
        fn build(&self, app: &mut App) {
            app.add_systems(First, |mut done: Local<bool>, _main: bevy::ecs::system::NonSendMarker| {
                if !std::mem::replace(&mut *done, true) {
                    MAIN.store(frame_thread("main"), Ordering::Release);
                }
            });
        }

        // The render app exists only after every plugin's build.
        fn finish(&self, app: &mut App) {
            if let Some(render) = app.get_sub_app_mut(RenderApp) {
                render
                    .init_resource::<RenderThread>()
                    .add_systems(Render, begin.before(RenderSystems::ExtractCommands))
                    .add_systems(Render, end.after(RenderSystems::PostCleanup));
            }
        }
    }

    fn begin(mut thread: ResMut<RenderThread>) {
        if !thread.placed {
            let main = MAIN.load(Ordering::Acquire);
            if main != 0 {
                thread.placed = true;
                match Hints::new(&[main, frame_thread("render")]) {
                    Ok(hints) => {
                        info!("cpu placement: a performance hint session for the main and render threads");
                        thread.hints = Some(hints);
                    }
                    Err(why) => info!("cpu placement: no performance hint session: {why}"),
                }
            }
        }
        thread.began = Some(Instant::now());
    }

    fn end(mut thread: ResMut<RenderThread>) {
        let Some(began) = thread.began.take() else { return };
        if let Some(hints) = &mut thread.hints {
            // SAFETY: the session is live for the process's life and used by this system alone.
            unsafe { (hints.report)(hints.session, reported(began.elapsed())) };
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_frame_threads_keep_off_the_slowest_cluster() {
        // Three slow cores, four middle ones and a prime one.
        let big_little = [(0, 2_016_000), (1, 2_016_000), (2, 2_016_000), (3, 2_803_200), (4, 2_803_200), (5, 2_803_200), (6, 2_803_200), (7, 3_187_200)];
        assert_eq!(fast_cores(&big_little), Some(vec![3, 4, 5, 6, 7]));
        // One cluster, too few fast cores, or nothing read: left alone.
        assert_eq!(fast_cores(&[(0, 2_000_000), (1, 2_000_000)]), None);
        assert_eq!(fast_cores(&[(0, 1), (1, 1), (2, 1), (3, 1), (4, 1), (5, 1), (6, 2), (7, 2)]), None);
        assert_eq!(fast_cores(&[]), None);
    }

    #[test]
    fn a_reported_frame_is_never_zero() {
        assert_eq!(reported(Duration::ZERO), 1);
        assert_eq!(reported(TARGET), 16_666_667);
    }
}
