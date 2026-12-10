//! Builds a crate's `#[Preview]` functions and composes them into mutation batches.
//!
//! `#[Preview]` adds, under `--cfg compose_rust_preview`, one library test per preview
//! function. This module builds the crate's library tests with that flag in a build
//! directory of its own, runs the one test that belongs to the requested preview, and
//! passes it the variants to compose through [`PREVIEW_JOBS_ENV`]. The test calls the
//! preview function through `compose_rust::preview::render_to_batch` and writes one batch
//! per variant, which the renderer then draws.
//!
//! Using the crate's own test target means the build uses the crate's workspace, lockfile,
//! patches and features exactly as the application's own build does, needs no `build.rs`
//! in the application, and runs no code before `main`.

use compose_rust::preview::{PREVIEW_JOBS_ENV, PreviewJob};
use std::path::{Path, PathBuf};
use std::process::Command;

/// The flag that turns on preview registration in a build.
pub const PREVIEW_CFG: &str = "--cfg compose_rust_preview";

/// The name, as the test harness knows it, of the test `#[Preview]` adds for `id`.
///
/// `id` is `<crate>::<module path>::<function>`; test names leave out the crate.
pub fn harness_test_name(id: &str) -> String {
    let mut parts: Vec<&str> = id.split("::").collect();
    let function = parts.pop().unwrap_or(id);
    let modules = if parts.is_empty() {
        &[][..]
    } else {
        &parts[1..]
    };
    let mut name = String::new();
    for m in modules {
        name.push_str(m);
        name.push_str("::");
    }
    name.push_str("__compose_rust_preview_");
    name.push_str(function);
    name.push_str("::run");
    name
}

/// The build directory preview builds use: `target/compose-rust-preview/` of the crate's
/// workspace, so that the preview flag does not invalidate the application's usual build.
pub fn preview_target_dir(crate_dir: &Path) -> PathBuf {
    let cargo = cargo_program();
    let root = Command::new(&cargo)
        .args(["locate-project", "--workspace", "--message-format", "plain"])
        .current_dir(crate_dir)
        .output()
        .ok()
        .filter(|o| o.status.success())
        .and_then(|o| String::from_utf8(o.stdout).ok())
        .and_then(|s| PathBuf::from(s.trim()).parent().map(Path::to_path_buf))
        .unwrap_or_else(|| crate_dir.to_path_buf());
    root.join("target").join("compose-rust-preview")
}

fn cargo_program() -> PathBuf {
    std::env::var_os("CARGO")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("cargo"))
}

/// The `RUSTFLAGS` a preview build uses: whatever the caller already had, plus the preview
/// flag. `CARGO_ENCODED_RUSTFLAGS` would win over `RUSTFLAGS`, so it is folded in here and
/// removed from the child's environment.
fn preview_rustflags() -> String {
    let mut flags: Vec<String> = Vec::new();
    if let Ok(encoded) = std::env::var("CARGO_ENCODED_RUSTFLAGS") {
        flags.extend(
            encoded
                .split('\u{1f}')
                .filter(|f| !f.is_empty())
                .map(str::to_string),
        );
    } else if let Ok(plain) = std::env::var("RUSTFLAGS") {
        flags.extend(plain.split_whitespace().map(str::to_string));
    }
    flags.push(PREVIEW_CFG.to_string());
    flags.join(" ")
}

/// Build `crate_name` with previews on and compose preview `id` once per job.
///
/// Every job's batch is at its `out` path when this returns `Ok`. `features`, when given,
/// is passed to cargo as `--features`. Cargo's own output goes to this process's standard
/// error so a compile error is visible.
pub fn build_preview_batches(
    crate_dir: &Path,
    crate_name: &str,
    target_dir: &Path,
    features: Option<&str>,
    id: &str,
    jobs: &[PreviewJob],
) -> Result<(), String> {
    if jobs.is_empty() {
        return Ok(());
    }
    for job in jobs {
        let _ = std::fs::remove_file(&job.out);
    }
    let lines: Vec<String> = jobs.iter().map(PreviewJob::to_line).collect();
    let test_name = harness_test_name(id);

    let mut cmd = Command::new(cargo_program());
    cmd.current_dir(crate_dir)
        .args(["test", "-p", crate_name, "--lib", "--target-dir"])
        .arg(target_dir);
    if let Some(f) = features {
        cmd.args(["--features", f]);
    }
    cmd.args([
        "--",
        "--exact",
        &test_name,
        "--nocapture",
        "--test-threads=1",
    ])
    .env_remove("CARGO_ENCODED_RUSTFLAGS")
    .env("RUSTFLAGS", preview_rustflags())
    .env(PREVIEW_JOBS_ENV, lines.join("\n"));

    let status = cmd
        .status()
        .map_err(|e| format!("failed to run cargo for the preview build of `{crate_name}`: {e}"))?;
    if !status.success() {
        return Err(format!(
            "the preview build of `{crate_name}` failed ({status}); cargo's output is above"
        ));
    }
    let missing: Vec<String> = jobs
        .iter()
        .filter(|j| !j.out.is_file())
        .map(|j| j.out.display().to_string())
        .collect();
    if !missing.is_empty() {
        return Err(format!(
            "the preview build of `{crate_name}` ran but `{id}` wrote no batch to {}. \
             Its test `{test_name}` was not found: the preview must be in the crate's \
             library (`src/`), and the library's tests must not be turned off with \
             `test = false`",
            missing.join(", ")
        ));
    }
    Ok(())
}
