//! The Chrome Trace Event file `DXC_FRAME_PHASES_TRACE` asks for, and the per-phase
//! summary lines written to standard error when the Host shuts down.
//!
//! The file is written from a worker thread, never the UI thread: every 250ms it takes
//! the records the UI thread queued for it since its last pass, formats them into a buffer allocated when it
//! started, and writes them. One complete event (`"ph":"X"`) per phase per frame, `tid`
//! the window, `ts` and `dur` in microseconds. A phase the platform did not measure keeps
//! its event, with no duration and `"measured":false` in its args, so every frame has
//! all seven.
//!
//! The application is often stopped with SIGTERM, which runs no shutdown. On Unix a handler
//! takes that signal while a trace is being written: it only raises a flag, the worker
//! finishes its last pass and prints the summary, and then the signal is raised again with
//! its default action, so the process still ends the way it was asked to.

use super::{CAPACITY, DROPPED, FramePhaseRecord, Phase, TRACE_QUEUE, measured};
use std::fmt::Write as _;
use std::fs::File;
use std::io::{BufWriter, Seek, SeekFrom, Write as _};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::JoinHandle;
use std::time::Duration;

const ENV: &str = "DXC_FRAME_PHASES_TRACE";
const PERIOD: Duration = Duration::from_millis(250);
/// What closes the array, written after every pass.
const CLOSE: &str = "\n]\n";

struct Running {
    stop: Arc<(Mutex<bool>, Condvar)>,
    thread: JoinHandle<()>,
}

static RUNNING: Mutex<Option<Running>> = Mutex::new(None);

/// Whether a writer is running, read by the UI thread before it queues a record.
static ACTIVE: AtomicBool = AtomicBool::new(false);

/// Set by the SIGTERM handler; the worker sees it within one period.
static TERMINATED: AtomicBool = AtomicBool::new(false);

/// Whether records should be queued for a writer.
pub(super) fn active() -> bool {
    ACTIVE.load(Ordering::Acquire)
}

fn running() -> std::sync::MutexGuard<'static, Option<Running>> {
    RUNNING
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

/// Starts the writer when the variable names a file and no writer is running.
pub(super) fn start() {
    let Some(path) = std::env::var_os(ENV) else {
        return;
    };
    let mut running = running();
    if running.is_some() {
        return;
    }
    let file = match File::create(&path) {
        Ok(file) => file,
        Err(error) => {
            eprintln!(
                "compose-rust: could not create the frame phase trace at {}: {error}",
                path.to_string_lossy()
            );
            return;
        }
    };
    let stop = Arc::new((Mutex::new(false), Condvar::new()));
    let signal = Arc::clone(&stop);
    let thread = std::thread::Builder::new()
        .name("compose-rust-frame-trace".into())
        .spawn(move || Writer::new(file).run(&signal));
    match thread {
        Ok(thread) => {
            *running = Some(Running { stop, thread });
            ACTIVE.store(true, Ordering::Release);
            signals::install();
        }
        Err(error) => {
            eprintln!("compose-rust: could not start the frame phase trace writer: {error}")
        }
    }
}

/// Stops the writer after one last pass, which closes the array and prints the summary.
pub(super) fn finish() {
    ACTIVE.store(false, Ordering::Release);
    let Some(Running { stop, thread }) = running().take() else {
        return;
    };
    let (flag, wake) = &*stop;
    *flag.lock().unwrap_or_else(|poisoned| poisoned.into_inner()) = true;
    wake.notify_all();
    let _ = thread.join();
}

/// Log-linear buckets for one phase's durations: exact below 64ns, then 32 buckets per
/// power of two, so a percentile is within 1/32 of the value it stands for. Fixed size,
/// so keeping every frame of a long run costs nothing more than the first.
struct Histogram {
    counts: [u64; Self::BUCKETS],
    total: u64,
    sum: u64,
}

impl Histogram {
    const BUCKETS: usize = 64 + 26 * 32;

    fn new() -> Self {
        Self {
            counts: [0; Self::BUCKETS],
            total: 0,
            sum: 0,
        }
    }

    fn bucket(nanos: u32) -> usize {
        if nanos < 64 {
            return nanos as usize;
        }
        let top = 31 - nanos.leading_zeros();
        let shift = top - 5;
        64 + (top as usize - 6) * 32 + ((nanos >> shift) & 31) as usize
    }

    /// The middle of the bucket's range.
    fn value(bucket: usize) -> u64 {
        if bucket < 64 {
            return bucket as u64;
        }
        let top = (bucket - 64) / 32 + 6;
        let shift = top - 5;
        let low = (32 + ((bucket - 64) % 32) as u64) << shift;
        low + (1u64 << shift) / 2
    }

    fn add(&mut self, nanos: u32) {
        self.counts[Self::bucket(nanos)] += 1;
        self.total += 1;
        self.sum += u64::from(nanos);
    }

    fn percentile(&self, fraction: f64) -> u64 {
        let rank = ((fraction * self.total as f64).ceil() as u64).max(1);
        let mut seen = 0;
        for (bucket, count) in self.counts.iter().enumerate() {
            seen += count;
            if seen >= rank {
                return Self::value(bucket);
            }
        }
        0
    }
}

struct Writer {
    out: BufWriter<File>,
    /// The records of one pass, at most the Host ring's size.
    batch: Vec<FramePhaseRecord>,
    text: String,
    /// `dropped` as of the last pass.
    dropped_seen: u64,
    first: bool,
    /// The file ends with [`CLOSE`].
    closed: bool,
    histograms: Vec<Histogram>,
    failed: bool,
}

impl Writer {
    fn new(file: File) -> Self {
        Self {
            out: BufWriter::with_capacity(1 << 16, file),
            batch: Vec::with_capacity(CAPACITY),
            // One event is under 200 bytes.
            text: String::with_capacity(CAPACITY * Phase::ALL.len() * 200),
            dropped_seen: DROPPED.load(Ordering::Relaxed),
            first: true,
            closed: false,
            histograms: (0..Phase::ALL.len()).map(|_| Histogram::new()).collect(),
            failed: false,
        }
    }

    fn run(mut self, stop: &(Mutex<bool>, Condvar)) {
        self.text.push('[');
        let (flag, wake) = stop;
        loop {
            let stopping = {
                let guard = flag.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
                let (guard, _) = wake
                    .wait_timeout_while(guard, PERIOD, |stopping| !*stopping)
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                *guard
            };
            let terminated = TERMINATED.load(Ordering::Acquire);
            self.pass();
            if stopping || terminated {
                break;
            }
        }
        self.summary();
        if TERMINATED.load(Ordering::Acquire) {
            signals::terminate();
        }
    }

    fn pass(&mut self) {
        self.batch.clear();
        while self.batch.len() < CAPACITY {
            match TRACE_QUEUE.pop() {
                Some(record) => self.batch.push(record),
                None => break,
            }
        }
        // Lost since the last pass, a full queue included, as one counter event.
        let dropped = DROPPED.load(Ordering::Relaxed);
        let lost = dropped - self.dropped_seen;
        self.dropped_seen = dropped;
        if lost > 0 {
            let at = self.batch.first().map_or(0, |record| record.start_nanos);
            self.separator();
            let _ = write!(
                self.text,
                "{{\"name\":\"dropped\",\"ph\":\"C\",\"pid\":1,\"tid\":0,\"ts\":{},\"args\":{{\"dropped\":{lost}}}}}",
                Micros(at)
            );
        }
        for index in 0..self.batch.len() {
            let record = self.batch[index];
            self.frame(&record);
        }
        // The array is closed after every pass and the close is written over by the next,
        // so the file is valid JSON however the process ends, a signal included.
        self.text.push_str(CLOSE);
        if self.closed
            && !self.failed
            && self.out.seek(SeekFrom::End(-(CLOSE.len() as i64))).is_err()
        {
            self.failed = true;
        }
        self.flush();
        if !self.failed && self.out.flush().is_err() {
            self.failed = true;
        }
        self.closed = true;
    }

    fn separator(&mut self) {
        if !self.first {
            self.text.push(',');
        }
        self.first = false;
        self.text.push('\n');
    }

    /// One frame's seven events, laid one after another from the frame's start.
    fn frame(&mut self, record: &FramePhaseRecord) {
        let mut at = record.start_nanos;
        for (index, phase) in Phase::ALL.into_iter().enumerate() {
            let is_measured = measured(record, index);
            let nanos = if is_measured {
                u64::from(record.phase_nanos(index))
            } else {
                0
            };
            if is_measured {
                self.histograms[index].add(record.phase_nanos(index));
            }
            self.separator();
            let _ = write!(
                self.text,
                "{{\"name\":\"{}\",\"ph\":\"X\",\"pid\":1,\"tid\":{},\"ts\":{},\"dur\":{},\"args\":{{\"frame\":{},\"cpu_nanos\":{},\"measured\":{}}}}}",
                phase.name(),
                record.window_id,
                Micros(at),
                Micros(nanos),
                record.frame,
                record.cpu_nanos,
                is_measured
            );
            at += nanos;
        }
    }

    fn flush(&mut self) {
        if !self.failed && self.out.write_all(self.text.as_bytes()).is_err() {
            self.failed = true;
            eprintln!("compose-rust: writing the frame phase trace failed; it stops here");
        }
        self.text.clear();
    }

    fn summary(&self) {
        for (index, phase) in Phase::ALL.into_iter().enumerate() {
            let histogram = &self.histograms[index];
            if histogram.total == 0 {
                eprintln!("frame-phases {} p50=none p99=none mean=none", phase.name());
            } else {
                eprintln!(
                    "frame-phases {} p50={} p99={} mean={}",
                    phase.name(),
                    histogram.percentile(0.50),
                    histogram.percentile(0.99),
                    histogram.sum / histogram.total
                );
            }
        }
    }
}

/// SIGTERM while a trace is being written: a flag for the worker, then the default action.
#[cfg(unix)]
mod signals {
    use super::{Ordering, TERMINATED};
    use std::ffi::c_int;

    const SIGTERM: c_int = 15;
    const SIG_DFL: usize = 0;

    unsafe extern "C" {
        fn signal(signum: c_int, handler: usize) -> usize;
        fn raise(signum: c_int) -> c_int;
    }

    extern "C" fn on_term(_: c_int) {
        // Only an atomic store: nothing else is safe inside a signal handler.
        TERMINATED.store(true, Ordering::Release);
    }

    pub(super) fn install() {
        // SAFETY: `on_term` only stores to an atomic, which is async-signal-safe.
        unsafe { signal(SIGTERM, on_term as extern "C" fn(c_int) as usize) };
    }

    /// Ends the process the way the signal asked, now that the trace is finished.
    pub(super) fn terminate() {
        // SAFETY: Restores the default action and raises the signal again.
        unsafe {
            signal(SIGTERM, SIG_DFL);
            raise(SIGTERM);
        }
    }
}

/// Windows has no SIGTERM to catch: a stopped process is ended outright, and the trace is
/// still a closed array because every pass closes it.
#[cfg(not(unix))]
mod signals {
    pub(super) fn install() {}
    pub(super) fn terminate() {}
}

/// Nanoseconds written as microseconds with three decimals, without a float.
struct Micros(u64);

impl std::fmt::Display for Micros {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}.{:03}", self.0 / 1000, self.0 % 1000)
    }
}

#[cfg(test)]
mod tests {
    use super::Histogram;

    #[test]
    fn nfr9_frame_phases_histogram_buckets_hold_their_values() {
        for nanos in [0u32, 1, 63, 64, 65, 1_000, 16_666_667, u32::MAX] {
            let bucket = Histogram::bucket(nanos);
            assert!(
                bucket < Histogram::BUCKETS,
                "{nanos} fell outside the buckets"
            );
            let value = Histogram::value(bucket);
            let error = value.abs_diff(u64::from(nanos));
            assert!(
                error * 32 <= u64::from(nanos).max(1),
                "{nanos} read back as {value}"
            );
        }
    }

    #[test]
    fn nfr9_frame_phases_histogram_percentiles() {
        let mut histogram = Histogram::new();
        for nanos in 1..=100u32 {
            histogram.add(nanos * 1_000);
        }
        let p50 = histogram.percentile(0.5);
        let p99 = histogram.percentile(0.99);
        assert!(p50.abs_diff(50_000) <= 50_000 / 32, "p50 {p50}");
        assert!(p99.abs_diff(99_000) <= 99_000 / 32, "p99 {p99}");
        assert_eq!(histogram.sum / histogram.total, 50_500);
    }
}
