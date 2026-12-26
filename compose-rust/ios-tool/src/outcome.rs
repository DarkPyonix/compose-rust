//! What `run` ends with: an exit code and `result.json`.

use std::path::PathBuf;

/// The exit codes of `run`. A CI job branches on these, so they never change meaning.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Outcome {
    Passed = 0,
    /// The first frame came, but an expected mark did not, or a protocol error did.
    Assertion = 1,
    /// No first frame within `--timeout`.
    Timeout = 2,
    /// The application ended before it had passed.
    Crashed = 3,
    /// Xcode, a runtime or a device is missing, or the bundle cannot be read.
    Environment = 4,
}

impl Outcome {
    pub fn code(self) -> i32 {
        self as i32
    }

    pub fn name(self) -> &'static str {
        match self {
            Outcome::Passed => "passed",
            Outcome::Assertion => "assertion",
            Outcome::Timeout => "timeout",
            Outcome::Crashed => "crashed",
            Outcome::Environment => "environment",
        }
    }
}

/// One marker line, with the seconds since launch it arrived at.
#[derive(Debug, Clone, PartialEq)]
pub struct SeenMarker {
    pub kind: String,
    pub value: String,
    pub seconds: f64,
}

#[derive(Debug, Clone, Default, PartialEq)]
pub struct Report {
    pub app: PathBuf,
    pub bundle_id: Option<String>,
    pub device_name: Option<String>,
    pub device_udid: Option<String>,
    pub runtime: Option<String>,
    pub markers: Vec<SeenMarker>,
    pub missing_marks: Vec<String>,
    pub screenshots: Vec<PathBuf>,
    pub message: String,
    pub fix: Option<String>,
    pub started_at: String,
}

/// `result.json`. Keys are sorted, so two runs that saw the same things write the same file.
pub fn result_json(outcome: Outcome, report: &Report) -> String {
    use serde_json::{Value, json};
    let markers: Vec<Value> = report
        .markers
        .iter()
        .map(|m| json!({"kind": m.kind, "value": m.value, "seconds": (m.seconds * 1000.0).round() / 1000.0}))
        .collect();
    let path = |p: &PathBuf| p.to_string_lossy().into_owned();
    let value = json!({
        "exit_code": outcome.code(),
        "outcome": outcome.name(),
        "app": path(&report.app),
        "bundle_id": report.bundle_id,
        "device": {"name": report.device_name, "udid": report.device_udid},
        "runtime": report.runtime,
        "markers": markers,
        "missing_marks": report.missing_marks,
        "screenshots": report.screenshots.iter().map(path).collect::<Vec<_>>(),
        "message": report.message,
        "fix": report.fix,
        "started_at": report.started_at,
    });
    let mut text = serde_json::to_string_pretty(&value).expect("a JSON value always serialises");
    text.push('\n');
    text
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fr95_exit_codes_are_fixed() {
        let table = [
            (Outcome::Passed, 0, "passed"),
            (Outcome::Assertion, 1, "assertion"),
            (Outcome::Timeout, 2, "timeout"),
            (Outcome::Crashed, 3, "crashed"),
            (Outcome::Environment, 4, "environment"),
        ];
        for (outcome, code, name) in table {
            assert_eq!(outcome.code(), code);
            assert_eq!(outcome.name(), name);
        }
    }

    #[test]
    fn fr95_result_json_states_the_outcome_and_the_markers() {
        let report = Report {
            app: "A.app".into(),
            bundle_id: Some("com.example.a".into()),
            device_name: Some("iPhone 16".into()),
            device_udid: Some("UDID".into()),
            runtime: Some("iOS 18.2".into()),
            markers: vec![SeenMarker {
                kind: "first-frame".into(),
                value: "390x844".into(),
                seconds: 1.23456,
            }],
            missing_marks: vec!["ready".into()],
            message: "the mark ready never came".into(),
            ..Report::default()
        };
        let text = result_json(Outcome::Assertion, &report);
        let value: serde_json::Value = serde_json::from_str(&text).unwrap();
        assert_eq!(value["exit_code"], 1);
        assert_eq!(value["outcome"], "assertion");
        assert_eq!(value["device"]["name"], "iPhone 16");
        assert_eq!(value["markers"][0]["kind"], "first-frame");
        assert_eq!(value["markers"][0]["seconds"], 1.235);
        assert_eq!(value["missing_marks"][0], "ready");
        assert_eq!(text, result_json(Outcome::Assertion, &report));
    }
}
