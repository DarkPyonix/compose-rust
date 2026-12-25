//! `compose-rust-ios run`: install a bundle on a simulator, launch it, and wait for what
//! the renderer and the application say on standard error.

use std::fs;
use std::io::{BufRead, BufReader, Read, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::mpsc::{self, Receiver, RecvTimeoutError};
use std::time::{Duration, Instant};

use crate::args::RunArgs;
use crate::outcome::{Outcome, Report, SeenMarker, result_json};
use crate::plist;
use crate::simctl::{self, DeviceChoice};
use crate::time;

/// One line of the console, understood.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Marker {
    HostInit,
    FirstFrame { width: u32, height: u32 },
    ProtocolError(i64),
    Mark(String),
}

/// Reads a marker out of a console line. The console is a pty, so a line may end in `\r`,
/// and simctl may put something in front of it; the marker is what follows
/// `compose-rust: `.
pub fn parse_marker(line: &str) -> Option<Marker> {
    let at = line.find("compose-rust: ")?;
    let rest = line[at + "compose-rust: ".len()..]
        .trim_end_matches(['\r', '\n'])
        .trim_end();
    if rest == "host-init" {
        return Some(Marker::HostInit);
    }
    if let Some(size) = rest.strip_prefix("first-frame ") {
        let (w, h) = size.split_once('x')?;
        return Some(Marker::FirstFrame {
            width: w.trim().parse().ok()?,
            height: h.trim().parse().ok()?,
        });
    }
    if let Some(code) = rest.strip_prefix("protocol-error ") {
        return Some(Marker::ProtocolError(code.trim().parse().ok()?));
    }
    if let Some(name) = rest.strip_prefix("mark ") {
        return Some(Marker::Mark(name.to_owned()));
    }
    None
}

/// What has been seen so far, and whether that settles the run.
#[derive(Debug, Clone, Default)]
pub struct Watch {
    pub expected: Vec<String>,
    pub allow_protocol_error: bool,
    pub first_frame: bool,
    pub marks: Vec<String>,
    pub protocol_errors: Vec<i64>,
    pub seen: Vec<SeenMarker>,
}

impl Watch {
    pub fn new(expected: Vec<String>, allow_protocol_error: bool) -> Self {
        Watch {
            expected,
            allow_protocol_error,
            ..Watch::default()
        }
    }

    pub fn see(&mut self, marker: Marker, seconds: f64) {
        let (kind, value) = match &marker {
            Marker::HostInit => ("host-init", String::new()),
            Marker::FirstFrame { width, height } => ("first-frame", format!("{width}x{height}")),
            Marker::ProtocolError(code) => ("protocol-error", code.to_string()),
            Marker::Mark(name) => ("mark", name.clone()),
        };
        self.seen.push(SeenMarker {
            kind: kind.to_owned(),
            value,
            seconds,
        });
        match marker {
            Marker::HostInit => {}
            Marker::FirstFrame { .. } => self.first_frame = true,
            Marker::ProtocolError(code) => self.protocol_errors.push(code),
            Marker::Mark(name) => self.marks.push(name),
        }
    }

    pub fn missing_marks(&self) -> Vec<String> {
        self.expected
            .iter()
            .filter(|m| !self.marks.contains(m))
            .cloned()
            .collect()
    }

    /// Everything a pass needs has arrived.
    pub fn complete(&self) -> bool {
        self.first_frame && self.missing_marks().is_empty()
    }

    /// The outcome once waiting has ended, because the time ran out (`exited` false) or
    /// the application ended (`exited` true).
    pub fn verdict(&self, exited: bool) -> (Outcome, String) {
        if !self.allow_protocol_error && !self.protocol_errors.is_empty() {
            return (
                Outcome::Assertion,
                format!(
                    "the renderer reported protocol errors {:?}",
                    self.protocol_errors
                ),
            );
        }
        if self.complete() {
            return (
                Outcome::Passed,
                "the application drew its first frame".into(),
            );
        }
        if exited {
            return (
                Outcome::Crashed,
                if self.first_frame {
                    format!(
                        "the application ended before printing the marks {:?}",
                        self.missing_marks()
                    )
                } else {
                    "the application ended before its first frame".into()
                },
            );
        }
        if self.first_frame {
            (
                Outcome::Assertion,
                format!("the marks {:?} never came", self.missing_marks()),
            )
        } else {
            (Outcome::Timeout, "no first frame before the timeout".into())
        }
    }
}

struct Ending {
    outcome: Outcome,
    message: String,
    fix: Option<String>,
}

fn environment(message: impl Into<String>, fix: impl Into<String>) -> Ending {
    Ending {
        outcome: Outcome::Environment,
        message: message.into(),
        fix: Some(fix.into()),
    }
}

fn xcrun() -> Command {
    Command::new("xcrun")
}

fn simctl_output(args: &[&str]) -> Result<String, Ending> {
    let output = xcrun()
        .arg("simctl")
        .args(args)
        .stdin(Stdio::null())
        .output()
        .map_err(|e| {
            environment(
                format!("could not run xcrun simctl: {e}"),
                "install Xcode, then xcode-select --install",
            )
        })?;
    if !output.status.success() {
        return Err(environment(
            format!(
                "xcrun simctl {} failed ({}): {}",
                args.join(" "),
                output.status,
                String::from_utf8_lossy(&output.stderr).trim()
            ),
            "install Xcode and an iOS simulator runtime: xcodebuild -downloadPlatform iOS",
        ));
    }
    Ok(String::from_utf8_lossy(&output.stdout).into_owned())
}

fn simctl_quiet(args: &[&str]) -> bool {
    xcrun()
        .arg("simctl")
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()
        .map(|s| s.success())
        .unwrap_or(false)
}

/// The bundle identifier and executable of an `.app`, from its Info.plist.
fn bundle_facts(app: &Path) -> Result<(String, String), Ending> {
    let path = app.join("Info.plist");
    let text = fs::read(&path).map_err(|e| {
        environment(
            format!("could not read {}: {e}", path.display()),
            "pass the path of a built .app, such as compose-rust-ios build writes",
        )
    })?;
    let text = String::from_utf8_lossy(&text);
    let read = |key: &str| {
        plist::string_value(&text, key).or_else(|| {
            let output = Command::new("plutil")
                .args(["-extract", key, "raw", "-o", "-"])
                .arg(&path)
                .output()
                .ok()?;
            output
                .status
                .success()
                .then(|| String::from_utf8_lossy(&output.stdout).trim().to_owned())
        })
    };
    let id = read("CFBundleIdentifier").ok_or_else(|| {
        environment(
            format!("{} names no CFBundleIdentifier", path.display()),
            "build the bundle with compose-rust-ios build",
        )
    })?;
    let executable = read("CFBundleExecutable").unwrap_or_default();
    Ok((id, executable))
}

enum Line {
    Text(String),
    Closed,
}

fn pump(stream: impl Read + Send + 'static, sender: mpsc::Sender<Line>) {
    std::thread::spawn(move || {
        let mut reader = BufReader::new(stream);
        let mut buffer = Vec::new();
        loop {
            buffer.clear();
            match reader.read_until(b'\n', &mut buffer) {
                Ok(0) | Err(_) => break,
                Ok(_) => {
                    let text = String::from_utf8_lossy(&buffer).into_owned();
                    if sender.send(Line::Text(text)).is_err() {
                        return;
                    }
                }
            }
        }
        let _ = sender.send(Line::Closed);
    });
}

struct Console {
    lines: Receiver<Line>,
    open_streams: u32,
    log: fs::File,
    started: Instant,
}

impl Console {
    /// Takes in every line that has arrived until `deadline`, or until the watch is
    /// complete, or the streams have closed. Returns whether they have closed.
    fn drain(&mut self, watch: &mut Watch, deadline: Instant, stop_when_complete: bool) -> bool {
        loop {
            if self.open_streams == 0 {
                return true;
            }
            if stop_when_complete && watch.complete() {
                return false;
            }
            let now = Instant::now();
            if now >= deadline {
                return false;
            }
            match self.lines.recv_timeout(deadline - now) {
                Ok(Line::Text(text)) => {
                    let _ = self.log.write_all(text.as_bytes());
                    eprint!("{text}");
                    if let Some(marker) = parse_marker(&text) {
                        watch.see(marker, self.started.elapsed().as_secs_f64());
                    }
                }
                Ok(Line::Closed) => self.open_streams -= 1,
                Err(RecvTimeoutError::Timeout) => return false,
                Err(RecvTimeoutError::Disconnected) => return true,
            }
        }
    }
}

fn default_out() -> PathBuf {
    PathBuf::from("target")
        .join("compose-rust-ios")
        .join("run")
        .join(time::compact(time::now_seconds()))
}

/// Copies the crash reports the run left, and the last two minutes of the simulator's log.
fn collect_failure_evidence(
    out: &Path,
    udid: &str,
    executable: &str,
    since: std::time::SystemTime,
) {
    if let Some(home) = std::env::var_os("HOME") {
        let reports = PathBuf::from(home).join("Library/Logs/DiagnosticReports");
        if let Ok(entries) = fs::read_dir(&reports) {
            let crash_dir = out.join("crash-reports");
            for entry in entries.flatten() {
                let path = entry.path();
                let name = entry.file_name().to_string_lossy().into_owned();
                let recent = entry
                    .metadata()
                    .and_then(|m| m.modified())
                    .map(|t| t >= since)
                    .unwrap_or(false);
                if recent && !executable.is_empty() && name.starts_with(executable) {
                    let _ = fs::create_dir_all(&crash_dir);
                    let _ = fs::copy(&path, crash_dir.join(&name));
                    eprintln!("crash report: {}", crash_dir.join(&name).display());
                }
            }
        }
    }
    if let Ok(output) = xcrun()
        .args([
            "simctl", "spawn", udid, "log", "show", "--last", "2m", "--style", "compact",
        ])
        .stdin(Stdio::null())
        .output()
    {
        let _ = fs::write(out.join("unified.log"), &output.stdout);
    }
}

/// Runs the bundle and returns the exit code. Everything goes in the output directory,
/// `result.json` last.
pub fn run(args: &RunArgs) -> i32 {
    let started_at = time::iso(time::now_seconds());
    let out = args.out.clone().unwrap_or_else(default_out);
    if let Err(e) = fs::create_dir_all(&out) {
        eprintln!("error: could not create {}: {e}", out.display());
        return Outcome::Environment.code();
    }
    let mut report = Report {
        app: args.app.clone(),
        started_at,
        ..Report::default()
    };
    let mut watch = Watch::new(args.expect_marks.clone(), args.allow_protocol_error);
    let ending = execute(args, &out, &mut report, &mut watch);
    report.markers = watch.seen.clone();
    report.missing_marks = watch.missing_marks();
    report.message = ending.message.clone();
    report.fix = ending.fix.clone();
    let _ = fs::write(
        out.join("result.json"),
        result_json(ending.outcome, &report),
    );
    match ending.outcome {
        Outcome::Passed => eprintln!("ok: {} ({})", ending.message, out.display()),
        _ => {
            eprintln!("error: {}", ending.message);
            if let Some(fix) = &ending.fix {
                eprintln!("fix: {fix}");
            }
            eprintln!("result: {}", out.join("result.json").display());
        }
    }
    ending.outcome.code()
}

fn execute(args: &RunArgs, out: &Path, report: &mut Report, watch: &mut Watch) -> Ending {
    if !args.app.is_dir() {
        return environment(
            format!("{} is not an application bundle", args.app.display()),
            "pass the path of a built .app, such as compose-rust-ios build writes",
        );
    }
    let (bundle_id, executable) = match bundle_facts(&args.app) {
        Ok(facts) => facts,
        Err(ending) => return ending,
    };
    report.bundle_id = Some(bundle_id.clone());

    // Which simulator.
    let runtimes = match simctl_output(&["list", "-j", "runtimes", "available"])
        .map(|j| simctl::runtimes(&j))
    {
        Ok(Ok(r)) => r,
        Ok(Err(e)) => return environment(e, "install Xcode and an iOS simulator runtime"),
        Err(ending) => return ending,
    };
    let Some(runtime) = simctl::pick_runtime(&runtimes, args.runtime.as_deref()).cloned() else {
        return environment(
            match &args.runtime {
                Some(w) => format!("no available iOS {w} simulator runtime"),
                None => "no iOS simulator runtime is installed".into(),
            },
            "xcodebuild -downloadPlatform iOS",
        );
    };
    report.runtime = Some(runtime.name.clone());
    let devices =
        match simctl_output(&["list", "-j", "devices", "available"]).map(|j| simctl::devices(&j)) {
            Ok(Ok(d)) => d,
            Ok(Err(e)) => return environment(e, "install Xcode and an iOS simulator runtime"),
            Err(ending) => return ending,
        };
    let types =
        match simctl_output(&["list", "-j", "devicetypes"]).map(|j| simctl::device_types(&j)) {
            Ok(Ok(t)) => t,
            Ok(Err(e)) => return environment(e, "install Xcode"),
            Err(ending) => return ending,
        };
    let device = match simctl::pick_device(&devices, &types, &runtime, args.device.as_deref()) {
        Ok(DeviceChoice::Existing(d)) => d,
        Ok(DeviceChoice::Create { name, device_type }) => {
            eprintln!("==> making the simulator {name} on {}", runtime.name);
            match simctl_output(&["create", &name, &device_type, &runtime.identifier]) {
                Ok(udid) => simctl::Device {
                    udid: udid.trim().to_owned(),
                    name,
                    state: "Shutdown".into(),
                    runtime: runtime.identifier.clone(),
                },
                Err(ending) => return ending,
            }
        }
        Err(e) => {
            return environment(
                e,
                "pass --device with the name of an installed simulator (xcrun simctl list devices)",
            );
        }
    };
    report.device_name = Some(device.name.clone());
    report.device_udid = Some(device.udid.clone());
    let udid = device.udid.clone();

    // Boot, unless it is up already. Only a device this run booted is shut down after it.
    let mut booted_here = false;
    if args.erase {
        if device.booted() {
            simctl_quiet(&["shutdown", &udid]);
        }
        if let Err(ending) = simctl_output(&["erase", &udid]) {
            return ending;
        }
    }
    if !device.booted() || args.erase {
        eprintln!("==> booting {} ({udid})", device.name);
        if let Err(ending) = simctl_output(&["boot", &udid]) {
            return ending;
        }
        booted_here = !device.booted();
    }
    if let Err(ending) = simctl_output(&["bootstatus", &udid, "-b"]) {
        return ending;
    }

    eprintln!("==> installing {bundle_id}");
    simctl_quiet(&["uninstall", &udid, &bundle_id]);
    let app = args.app.to_string_lossy().into_owned();
    if let Err(ending) = simctl_output(&["install", &udid, &app]) {
        return ending;
    }

    // Launch with the console attached.
    let since = std::time::SystemTime::now();
    let mut launch = xcrun();
    launch
        .args([
            "simctl",
            "launch",
            "--console-pty",
            "--terminate-running-process",
            &udid,
            &bundle_id,
        ])
        .args(&args.args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    for (key, value) in simctl::child_env(&args.env) {
        launch.env(key, value);
    }
    eprintln!("==> launching {bundle_id} on {} ({udid})", device.name);
    let mut child: Child = match launch.spawn() {
        Ok(child) => child,
        Err(e) => {
            return environment(
                format!("could not run xcrun simctl launch: {e}"),
                "install Xcode",
            );
        }
    };
    let log = match fs::File::create(out.join("console.log")) {
        Ok(f) => f,
        Err(e) => {
            return environment(
                format!("could not write {}: {e}", out.join("console.log").display()),
                "pass --out a writable directory",
            );
        }
    };
    let (sender, receiver) = mpsc::channel();
    if let Some(stdout) = child.stdout.take() {
        pump(stdout, sender.clone());
    }
    if let Some(stderr) = child.stderr.take() {
        pump(stderr, sender.clone());
    }
    drop(sender);
    let mut console = Console {
        lines: receiver,
        open_streams: 2,
        log,
        started: Instant::now(),
    };

    let deadline = Instant::now() + Duration::from_secs(args.timeout_seconds);
    let mut exited = console.drain(watch, deadline, true);

    // Screenshots, once there is a frame to take.
    if watch.first_frame {
        if let Some(path) = &args.screenshot {
            let every = Duration::from_millis(args.screenshot_every_ms.unwrap_or(0));
            for frame in 0..args.frames {
                let target = if args.frames == 1 {
                    path.clone()
                } else {
                    numbered(path, frame)
                };
                if let Some(parent) = target.parent().filter(|p| !p.as_os_str().is_empty()) {
                    let _ = fs::create_dir_all(parent);
                }
                let target_text = target.to_string_lossy().into_owned();
                if simctl_quiet(&["io", &udid, "screenshot", &target_text]) {
                    eprintln!("screenshot: {target_text}");
                    report.screenshots.push(target);
                }
                if frame + 1 < args.frames && !exited {
                    exited = console.drain(watch, Instant::now() + every, false);
                }
            }
        }
        // A last look for a protocol error the screen just provoked.
        if !exited {
            exited = console.drain(watch, Instant::now() + Duration::from_millis(500), false);
        }
    }

    let (outcome, message) = watch.verdict(exited);
    if outcome != Outcome::Passed {
        collect_failure_evidence(out, &udid, &executable, since);
    }
    if !args.keep_running {
        simctl_quiet(&["terminate", &udid, &bundle_id]);
        let _ = child.kill();
        let _ = child.wait();
        if booted_here {
            simctl_quiet(&["shutdown", &udid]);
        }
    }
    let fix = match outcome {
        Outcome::Timeout => Some(format!(
            "see {} for what the application printed; a slow machine may need a longer --timeout",
            out.join("console.log").display()
        )),
        Outcome::Crashed => Some(format!(
            "see the crash reports and unified.log in {}",
            out.display()
        )),
        _ => None,
    };
    Ending {
        outcome,
        message,
        fix,
    }
}

/// `shot.png` and frame 2 gives `shot-2.png`.
pub fn numbered(path: &Path, frame: u32) -> PathBuf {
    let stem = path
        .file_stem()
        .map(|s| s.to_string_lossy().into_owned())
        .unwrap_or_default();
    let name = match path.extension() {
        Some(ext) => format!("{stem}-{frame}.{}", ext.to_string_lossy()),
        None => format!("{stem}-{frame}"),
    };
    path.with_file_name(name)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fr95_markers_are_read_from_console_lines() {
        assert_eq!(
            parse_marker("compose-rust: host-init\r\n"),
            Some(Marker::HostInit)
        );
        assert_eq!(
            parse_marker("2026-12-04 app[12:34] compose-rust: first-frame 390x844\n"),
            Some(Marker::FirstFrame {
                width: 390,
                height: 844
            })
        );
        assert_eq!(
            parse_marker("compose-rust: protocol-error 7"),
            Some(Marker::ProtocolError(7))
        );
        assert_eq!(
            parse_marker("compose-rust: mark list ready\r"),
            Some(Marker::Mark("list ready".into()))
        );
        assert_eq!(parse_marker("compose-rust protocol error 3: bad"), None);
        assert_eq!(parse_marker("compose-rust: first-frame wide"), None);
        assert_eq!(parse_marker("hello"), None);
    }

    #[test]
    fn fr95_the_verdict_follows_the_table() {
        let mut watch = Watch::new(vec!["ready".into()], false);
        assert_eq!(watch.verdict(false).0, Outcome::Timeout);
        assert_eq!(watch.verdict(true).0, Outcome::Crashed);
        watch.see(
            Marker::FirstFrame {
                width: 1,
                height: 1,
            },
            0.5,
        );
        assert!(!watch.complete());
        assert_eq!(watch.verdict(false).0, Outcome::Assertion);
        watch.see(Marker::Mark("ready".into()), 0.6);
        assert!(watch.complete());
        assert_eq!(watch.verdict(false).0, Outcome::Passed);
        watch.see(Marker::ProtocolError(5), 0.7);
        assert_eq!(watch.verdict(false).0, Outcome::Assertion);
        watch.allow_protocol_error = true;
        assert_eq!(watch.verdict(false).0, Outcome::Passed);
    }

    #[test]
    fn fr95_several_screenshots_are_numbered() {
        assert_eq!(
            numbered(Path::new("out/shot.png"), 2),
            PathBuf::from("out/shot-2.png")
        );
        assert_eq!(numbered(Path::new("shot"), 0), PathBuf::from("shot-0"));
    }
}
