//! `compose-rust-ios run` against a stand-in `xcrun`, put first on PATH, that plays each
//! of the ways a run can end. No Xcode and no simulator: it runs wherever a shell does.

#![cfg(unix)]

use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::process::Command;

const FAKE_XCRUN: &str = r#"#!/bin/sh
# Records every call, then answers as the scenario in FAKE_SCENARIO says.
echo "$*" >> "$FAKE_RECORD"
[ "$1" = "simctl" ] || exit 1
shift
case "$1" in
  list)
    [ "$FAKE_SCENARIO" = "environment" ] && { echo "CoreSimulator is not available" >&2; exit 1; }
    case "$3" in
      runtimes) echo '{"runtimes":[{"identifier":"com.apple.CoreSimulator.SimRuntime.iOS-18-2","name":"iOS 18.2","version":"18.2","platform":"iOS","isAvailable":true}]}' ;;
      devices) echo '{"devices":{"com.apple.CoreSimulator.SimRuntime.iOS-18-2":[{"udid":"FAKE-UDID","name":"iPhone 16","state":"Shutdown","isAvailable":true}]}}' ;;
      devicetypes) echo '{"devicetypes":[{"identifier":"com.apple.CoreSimulator.SimDeviceType.iPhone-16","name":"iPhone 16"}]}' ;;
    esac
    ;;
  io) touch "$4" ;;
  spawn) echo "unified log" ;;
  launch)
    env | grep '^SIMCTL_CHILD_' | sort >> "$FAKE_RECORD"
    echo "compose-rust: host-init"
    case "$FAKE_SCENARIO" in
      passed) echo "compose-rust: first-frame 390x844"; echo "compose-rust: mark ready"; exec sleep 30 ;;
      assertion) echo "compose-rust: first-frame 390x844"; echo "compose-rust: protocol-error 7"; echo "compose-rust: mark ready"; exec sleep 30 ;;
      timeout) exec sleep 30 ;;
      crashed) echo "fatal: panicked at startup"; exit 1 ;;
    esac
    ;;
esac
exit 0
"#;

fn scratch(name: &str) -> PathBuf {
    let dir = Path::new(env!("CARGO_TARGET_TMPDIR")).join(format!("run-{name}"));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

struct Ran {
    code: i32,
    result: serde_json::Value,
    record: String,
    out: PathBuf,
}

fn run(scenario: &str) -> Ran {
    let dir = scratch(scenario);
    let bin = dir.join("bin");
    fs::create_dir_all(&bin).unwrap();
    let xcrun = bin.join("xcrun");
    fs::write(&xcrun, FAKE_XCRUN).unwrap();
    fs::set_permissions(&xcrun, fs::Permissions::from_mode(0o755)).unwrap();

    let app = dir.join("Fake.app");
    fs::create_dir_all(&app).unwrap();
    fs::write(
        app.join("Info.plist"),
        "<plist><dict>\n<key>CFBundleExecutable</key><string>fake</string>\n<key>CFBundleIdentifier</key><string>com.example.fake</string>\n</dict></plist>\n",
    )
    .unwrap();
    let record = dir.join("record.txt");
    let out = dir.join("out");
    let path = format!(
        "{}:{}",
        bin.display(),
        std::env::var("PATH").unwrap_or_default()
    );
    let status = Command::new(env!("CARGO_BIN_EXE_compose-rust-ios"))
        .args(["run"])
        .arg(&app)
        .args([
            "--timeout",
            "2",
            "--expect-mark",
            "ready",
            "--env",
            "API_URL=http://x",
        ])
        .arg("--screenshot")
        .arg(out.join("shot.png"))
        .arg("--out")
        .arg(&out)
        .env("PATH", path)
        .env("FAKE_SCENARIO", scenario)
        .env("FAKE_RECORD", &record)
        .env("HOME", &dir)
        .status()
        .unwrap();
    let result = fs::read_to_string(out.join("result.json")).unwrap_or_else(|_| "{}".into());
    Ran {
        code: status.code().unwrap_or(-1),
        result: serde_json::from_str(&result).unwrap(),
        record: fs::read_to_string(&record).unwrap_or_default(),
        out,
    }
}

#[test]
fn fr95_exit_codes_distinguish_timeout_crash_and_assertion() {
    for (scenario, code) in [
        ("passed", 0),
        ("assertion", 1),
        ("timeout", 2),
        ("crashed", 3),
        ("environment", 4),
    ] {
        let ran = run(scenario);
        assert_eq!(ran.code, code, "{scenario}: exit code\n{}", ran.record);
        assert_eq!(
            ran.result["exit_code"], code,
            "{scenario}: result.json {}",
            ran.result
        );
        assert_eq!(
            ran.result["outcome"], scenario,
            "{scenario}: result.json {}",
            ran.result
        );
    }
}

#[test]
fn fr95_a_passing_run_boots_installs_launches_and_shoots() {
    let ran = run("passed");
    assert_eq!(ran.code, 0, "{}", ran.record);
    for call in [
        "simctl boot FAKE-UDID",
        "simctl bootstatus FAKE-UDID -b",
        "simctl install FAKE-UDID",
        "simctl launch --console-pty --terminate-running-process FAKE-UDID com.example.fake",
        "simctl terminate FAKE-UDID com.example.fake",
        "simctl shutdown FAKE-UDID",
    ] {
        assert!(ran.record.contains(call), "no {call:?} in\n{}", ran.record);
    }
    assert!(
        ran.record
            .contains("SIMCTL_CHILD_COMPOSE_RUST_TEST_MARKERS=1"),
        "{}",
        ran.record
    );
    assert!(
        ran.record.contains("SIMCTL_CHILD_API_URL=http://x"),
        "{}",
        ran.record
    );
    assert!(ran.out.join("shot.png").is_file());
    assert!(ran.out.join("console.log").is_file());
    assert_eq!(ran.result["markers"][1]["kind"], "first-frame");
    assert_eq!(ran.result["device"]["name"], "iPhone 16");
}

#[test]
fn fr95_a_failed_run_keeps_the_unified_log() {
    let ran = run("crashed");
    assert_eq!(ran.code, 3);
    assert!(ran.out.join("unified.log").is_file());
}
