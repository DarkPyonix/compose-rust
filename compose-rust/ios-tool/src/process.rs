//! Running the tools this one drives: cargo, xcrun, codesign, curl, tar.

use std::fmt;
use std::path::Path;
use std::process::{Command, Output, Stdio};

/// A failure, with what to do about it when there is something.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Failure {
    pub message: String,
    pub fix: Option<String>,
}

impl Failure {
    pub fn new(message: impl Into<String>) -> Self {
        Failure {
            message: message.into(),
            fix: None,
        }
    }

    pub fn with_fix(message: impl Into<String>, fix: impl Into<String>) -> Self {
        Failure {
            message: message.into(),
            fix: Some(fix.into()),
        }
    }
}

impl fmt::Display for Failure {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "error: {}", self.message)?;
        if let Some(fix) = &self.fix {
            write!(f, "\nfix: {fix}")?;
        }
        Ok(())
    }
}

impl From<crate::config::ConfigError> for Failure {
    fn from(error: crate::config::ConfigError) -> Self {
        Failure::new(error.0)
    }
}

pub fn describe(command: &Command) -> String {
    let mut text = command.get_program().to_string_lossy().into_owned();
    for argument in command.get_args() {
        let argument = argument.to_string_lossy();
        if argument.contains(' ') {
            text.push_str(&format!(" '{argument}'"));
        } else {
            text.push(' ');
            text.push_str(&argument);
        }
    }
    text
}

/// Runs a command with its output shown, and fails when it does.
pub fn run(command: &mut Command) -> Result<(), Failure> {
    eprintln!("==> {}", describe(command));
    let status = command.status().map_err(|e| not_started(command, &e))?;
    if !status.success() {
        return Err(Failure::new(format!(
            "{} failed ({status})",
            describe(command)
        )));
    }
    Ok(())
}

/// Runs a command for its output, and fails when it does.
pub fn output(command: &mut Command) -> Result<Output, Failure> {
    let output = command
        .stdin(Stdio::null())
        .output()
        .map_err(|e| not_started(command, &e))?;
    if !output.status.success() {
        return Err(Failure::new(format!(
            "{} failed ({}): {}",
            describe(command),
            output.status,
            String::from_utf8_lossy(&output.stderr).trim()
        )));
    }
    Ok(output)
}

pub fn not_started(command: &Command, error: &std::io::Error) -> Failure {
    let program = command.get_program().to_string_lossy().into_owned();
    match program.as_str() {
        "xcrun" | "codesign" | "ditto" | "security" | "/usr/libexec/PlistBuddy" => {
            Failure::with_fix(
                format!("could not run {program}: {error}"),
                "this needs macOS with Xcode: install Xcode, then xcode-select --install",
            )
        }
        _ => Failure::new(format!("could not run {program}: {error}")),
    }
}

/// Runs `command` through the shell with `path` as its last argument, the way the
/// `--sign-command` hook is called: `sh -c '<command> "$1"' compose-rust-ios <path>`.
pub fn hook(command: &str, path: &Path) -> Command {
    let mut shell = Command::new("sh");
    shell
        .arg("-c")
        .arg(format!("{command} \"$1\""))
        .arg("compose-rust-ios")
        .arg(path);
    shell
}
