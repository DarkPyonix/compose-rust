//! The iOS renderer: found, downloaded, checked, and the slice for the target picked.
//!
//! The release of every compose-rust version carries the renderer as an XCFramework,
//! `compose-rust-renderer-v<version>-ios.tar.gz`, beside its `.sha256`. The `renderer-dev`
//! release carries the same thing by schema hash, `compose-rust-renderer-schema-<hash>-ios
//! .tar.gz`, for a git dependency whose version names a renderer of another schema. Each
//! archive holds `schema-hash.txt`, the schema the renderer was generated from, and a
//! renderer is only used when that is the schema of the compose-rust the application
//! builds against: two that disagree read each other's records wrongly.

use std::fmt;
use std::path::{Path, PathBuf};
use std::process::Command;

use crate::args::Target;
use crate::process::{self, Failure};
use crate::sha;

pub const RELEASE_BASE_URL: &str = "https://github.com/DarkPyonix/compose-rust/releases";
/// Replaces [`RELEASE_BASE_URL`], for a mirror. The crate's build script reads the same one.
pub const RENDERER_URL_ENV: &str = "COMPOSE_RUST_RENDERER_URL";
pub const SCHEMA_RELEASE_TAG: &str = "renderer-dev";
pub const ARCHIVE_NAME: &str = "libcompose_rust_renderer.a";

/// Sixteen lowercase hex digits without `0x`, however the hash was written.
pub fn schema_digits(hash: &str) -> Option<String> {
    let trimmed = hash.trim();
    let digits = trimmed
        .strip_prefix("0x")
        .or_else(|| trimmed.strip_prefix("0X"))
        .unwrap_or(trimmed);
    if digits.is_empty() || digits.len() > 16 || !digits.chars().all(|c| c.is_ascii_hexdigit()) {
        return None;
    }
    Some(format!("{:016x}", u64::from_str_radix(digits, 16).ok()?))
}

/// How the application depends on compose-rust, which decides where its renderer is
/// looked for first.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DependencyKind {
    /// crates.io: the version's own release first.
    Registry,
    /// git or a path: the schema's renderer first, because the version may be behind it.
    Development,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Asset {
    pub name: String,
    pub url: String,
}

/// The archives to try, in order.
pub fn candidates(
    base: &str,
    version: &str,
    schema_hash: &str,
    kind: DependencyKind,
) -> Vec<Asset> {
    let base = base.trim_end_matches('/');
    let release = Asset {
        name: format!("compose-rust-renderer-v{version}-ios.tar.gz"),
        url: format!("{base}/download/v{version}/compose-rust-renderer-v{version}-ios.tar.gz"),
    };
    let digits = schema_digits(schema_hash).unwrap_or_else(|| schema_hash.trim().to_owned());
    let schema = Asset {
        name: format!("compose-rust-renderer-schema-{digits}-ios.tar.gz"),
        url: format!(
            "{base}/download/{SCHEMA_RELEASE_TAG}/compose-rust-renderer-schema-{digits}-ios.tar.gz"
        ),
    };
    match kind {
        DependencyKind::Registry => vec![release, schema],
        DependencyKind::Development => vec![schema, release],
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RendererError {
    /// The archive is not the one its `.sha256` names. Never retried with another source:
    /// a download that is not what was published is not something to work around.
    Checksum {
        asset: String,
        expected: String,
        actual: String,
    },
    /// The renderer was generated from another schema.
    Schema {
        source: String,
        expected: String,
        found: Option<String>,
    },
    Other(String),
}

impl fmt::Display for RendererError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            RendererError::Checksum {
                asset,
                expected,
                actual,
            } => write!(
                f,
                "{asset} does not match its checksum: expected sha256 {expected}, got {actual}"
            ),
            RendererError::Schema {
                source,
                expected,
                found: Some(found),
            } => write!(
                f,
                "{source} was generated from schema 0x{found}, and the compose-rust this application builds against is schema 0x{expected}"
            ),
            RendererError::Schema {
                source,
                expected,
                found: None,
            } => write!(
                f,
                "{source} has no schema-hash.txt, so it cannot be checked against schema 0x{expected}"
            ),
            RendererError::Other(message) => f.write_str(message),
        }
    }
}

/// Checks a downloaded archive against the text of its `.sha256`.
pub fn verify_checksum(
    archive: &Path,
    sha256_file: &str,
    asset: &str,
) -> Result<(), RendererError> {
    let expected = sha::stated(sha256_file).ok_or_else(|| {
        RendererError::Other(format!(
            "{asset}.sha256 does not hold a sha256: {sha256_file:?}"
        ))
    })?;
    let actual = sha::of_file(archive)
        .map_err(|e| RendererError::Other(format!("could not read {}: {e}", archive.display())))?;
    if actual != expected {
        return Err(RendererError::Checksum {
            asset: asset.to_owned(),
            expected,
            actual,
        });
    }
    Ok(())
}

/// Compares the schema a renderer states with the one expected.
pub fn check_schema(
    source: &str,
    stated: Option<&str>,
    expected: &str,
) -> Result<(), RendererError> {
    let expected_digits = schema_digits(expected).unwrap_or_else(|| expected.trim().to_owned());
    let found = stated.map(|s| schema_digits(s).unwrap_or_else(|| s.trim().to_owned()));
    if found.as_deref() == Some(expected_digits.as_str()) {
        return Ok(());
    }
    Err(RendererError::Schema {
        source: source.to_owned(),
        expected: expected_digits,
        found,
    })
}

fn read_schema(dir: &Path) -> Option<String> {
    std::fs::read_to_string(dir.join("schema-hash.txt")).ok()
}

/// Finds `<something>.xcframework` directly inside `dir`.
pub fn find_xcframework(dir: &Path) -> Option<PathBuf> {
    let mut found: Vec<PathBuf> = std::fs::read_dir(dir)
        .ok()?
        .filter_map(|e| e.ok().map(|e| e.path()))
        .filter(|p| p.extension().and_then(|e| e.to_str()) == Some("xcframework") && p.is_dir())
        .collect();
    found.sort();
    found.into_iter().next()
}

/// The slice of an XCFramework for a target: `ios-arm64` for a device and
/// `ios-arm64-simulator` (or any `-simulator` slice holding arm64) for the simulator.
pub fn slice(xcframework: &Path, target: Target) -> Result<PathBuf, RendererError> {
    let mut slices: Vec<PathBuf> = std::fs::read_dir(xcframework)
        .map_err(|e| {
            RendererError::Other(format!("could not read {}: {e}", xcframework.display()))
        })?
        .filter_map(|e| e.ok().map(|e| e.path()))
        .filter(|p| p.join(ARCHIVE_NAME).is_file())
        .collect();
    slices.sort();
    let wanted = slices.into_iter().find(|p| {
        let name = p.file_name().and_then(|n| n.to_str()).unwrap_or("");
        let simulator = name.ends_with("-simulator");
        name.starts_with("ios-")
            && name.contains("arm64")
            && simulator == (target == Target::Simulator)
    });
    wanted.map(|p| p.join(ARCHIVE_NAME)).ok_or_else(|| {
        RendererError::Other(format!(
            "{} has no {} slice with {ARCHIVE_NAME}",
            xcframework.display(),
            match target {
                Target::Simulator => "ios-arm64-simulator",
                Target::Device => "ios-arm64",
            }
        ))
    })
}

/// The renderer archive for `target` from a path given with `--renderer`: an XCFramework,
/// a directory holding one, or a directory holding `libcompose_rust_renderer.a`. Its
/// `schema-hash.txt` is looked for beside the archive, beside the XCFramework, and in the
/// directory given.
pub fn local(path: &Path, target: Target, expected_schema: &str) -> Result<PathBuf, RendererError> {
    let source = path.display().to_string();
    if path.join(ARCHIVE_NAME).is_file() {
        check_schema(&source, read_schema(path).as_deref(), expected_schema)?;
        return Ok(path.join(ARCHIVE_NAME));
    }
    let xcframework = if path.extension().and_then(|e| e.to_str()) == Some("xcframework") {
        path.to_path_buf()
    } else {
        find_xcframework(path).ok_or_else(|| {
            RendererError::Other(format!(
                "{source} is neither an .xcframework nor a directory holding {ARCHIVE_NAME} or an .xcframework"
            ))
        })?
    };
    let schema = read_schema(&xcframework)
        .or_else(|| xcframework.parent().and_then(read_schema))
        .or_else(|| read_schema(path));
    check_schema(&source, schema.as_deref(), expected_schema)?;
    slice(&xcframework, target)
}

/// Unpacks a checked archive into `dir` and returns the XCFramework it holds, once its
/// schema is the expected one.
pub fn unpack(
    archive: &Path,
    dir: &Path,
    asset: &str,
    expected_schema: &str,
) -> Result<PathBuf, RendererError> {
    let _ = std::fs::remove_dir_all(dir);
    std::fs::create_dir_all(dir)
        .map_err(|e| RendererError::Other(format!("could not create {}: {e}", dir.display())))?;
    process::output(
        Command::new("tar")
            .arg("-xzf")
            .arg(archive)
            .arg("-C")
            .arg(dir),
    )
    .map_err(|f| RendererError::Other(f.message))?;
    let xcframework = find_xcframework(dir)
        .ok_or_else(|| RendererError::Other(format!("{asset} holds no .xcframework")))?;
    let schema = read_schema(dir).or_else(|| read_schema(&xcframework));
    check_schema(asset, schema.as_deref(), expected_schema)?;
    Ok(xcframework)
}

/// Where a download goes: `<target dir>/compose-rust-ios/renderer/<asset without .tar.gz>/`.
pub fn cache_dir(target_dir: &Path, asset: &Asset) -> PathBuf {
    target_dir
        .join("compose-rust-ios")
        .join("renderer")
        .join(asset.name.trim_end_matches(".tar.gz"))
}

enum Fetched {
    Ok,
    NotPublished,
}

fn fetch(url: &str, destination: &Path) -> Result<Fetched, Failure> {
    // -f makes an HTTP error a failure; 22 is what curl exits with for one, and a 404 is
    // "not published here", which sends the search on to the next source.
    let output = Command::new("curl")
        .args(["-fsSL", "--retry", "3", "--retry-delay", "2", "-o"])
        .arg(destination)
        .arg(url)
        .output()
        .map_err(|e| Failure::new(format!("could not run curl to download {url}: {e}")))?;
    if output.status.success() {
        return Ok(Fetched::Ok);
    }
    let stderr = String::from_utf8_lossy(&output.stderr);
    if output.status.code() == Some(22) && stderr.contains("404") {
        return Ok(Fetched::NotPublished);
    }
    Err(Failure::new(format!(
        "downloading {url} failed ({}): {}",
        output.status,
        stderr.trim()
    )))
}

/// Downloads, checks and unpacks the renderer, trying each candidate in turn. Stops at
/// once on a checksum mismatch; a schema mismatch moves on to the next candidate.
pub fn download(
    target_dir: &Path,
    version: &str,
    schema_hash: &str,
    kind: DependencyKind,
) -> Result<PathBuf, Failure> {
    let base = std::env::var(RENDERER_URL_ENV).unwrap_or_else(|_| RELEASE_BASE_URL.to_owned());
    let mut tried = Vec::new();
    for asset in candidates(&base, version, schema_hash, kind) {
        let dir = cache_dir(target_dir, &asset);
        let stamp = dir.join(".checked");
        if stamp.is_file() {
            if let Some(xcframework) = find_xcframework(&dir) {
                eprintln!(
                    "==> using the renderer already unpacked in {}",
                    dir.display()
                );
                return Ok(xcframework);
            }
        }
        let downloads = target_dir.join("compose-rust-ios").join("downloads");
        std::fs::create_dir_all(&downloads)
            .map_err(|e| Failure::new(format!("could not create {}: {e}", downloads.display())))?;
        let archive = downloads.join(&asset.name);
        let checksum = downloads.join(format!("{}.sha256", asset.name));
        eprintln!("==> downloading {}", asset.url);
        if let Fetched::NotPublished = fetch(&format!("{}.sha256", asset.url), &checksum)? {
            tried.push(format!("{} is not published", asset.url));
            continue;
        }
        if let Fetched::NotPublished = fetch(&asset.url, &archive)? {
            tried.push(format!("{} is not published", asset.url));
            continue;
        }
        let stated = std::fs::read_to_string(&checksum).unwrap_or_default();
        verify_checksum(&archive, &stated, &asset.name).map_err(|e| Failure::new(e.to_string()))?;
        match unpack(&archive, &dir, &asset.name, schema_hash) {
            Ok(xcframework) => {
                let _ = std::fs::write(&stamp, stated);
                return Ok(xcframework);
            }
            Err(error @ RendererError::Schema { .. }) => {
                tried.push(error.to_string());
                let _ = std::fs::remove_dir_all(&dir);
            }
            Err(error) => return Err(Failure::new(error.to_string())),
        }
    }
    Err(Failure::with_fix(
        format!(
            "no iOS renderer for compose-rust {version} (schema 0x{}):\n  {}",
            schema_digits(schema_hash).unwrap_or_else(|| schema_hash.to_owned()),
            tried.join("\n  ")
        ),
        "depend on a released compose-rust version, or build the renderer and pass --renderer <path>",
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    use crate::scratch;

    #[test]
    fn fr94_a_released_crate_looks_in_its_release_first() {
        let list = candidates(
            RELEASE_BASE_URL,
            "0.0.13",
            "0x7ad61ec8fb100cee",
            DependencyKind::Registry,
        );
        assert_eq!(
            list[0].url,
            "https://github.com/DarkPyonix/compose-rust/releases/download/v0.0.13/compose-rust-renderer-v0.0.13-ios.tar.gz"
        );
        assert_eq!(
            list[1].url,
            "https://github.com/DarkPyonix/compose-rust/releases/download/renderer-dev/compose-rust-renderer-schema-7ad61ec8fb100cee-ios.tar.gz"
        );
        let list = candidates(
            "https://mirror/",
            "0.0.13",
            "0x7ad61ec8fb100cee",
            DependencyKind::Development,
        );
        assert!(list[0].name.starts_with("compose-rust-renderer-schema-"));
        assert!(
            list[0]
                .url
                .starts_with("https://mirror/download/renderer-dev/")
        );
    }

    #[test]
    fn fr94_renderer_checksum_mismatch_stops() {
        let dir = scratch("checksum");
        let archive = dir.join("r.tar.gz");
        std::fs::write(&archive, b"abc").unwrap();
        let good = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad  r.tar.gz\n";
        assert!(verify_checksum(&archive, good, "r.tar.gz").is_ok());
        let bad = format!("{}  r.tar.gz\n", "0".repeat(64));
        let error = verify_checksum(&archive, &bad, "r.tar.gz").unwrap_err();
        let text = error.to_string();
        assert!(text.contains(&"0".repeat(64)), "{text}");
        assert!(
            text.contains("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"),
            "{text}"
        );
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn fr94_renderer_schema_mismatch_stops() {
        assert!(check_schema("r", Some("0x7ad61ec8fb100cee\n"), "0x7AD61EC8FB100CEE").is_ok());
        let error =
            check_schema("r", Some("0x0000000000000001"), "0x7ad61ec8fb100cee").unwrap_err();
        let text = error.to_string();
        assert!(
            text.contains("0x0000000000000001") && text.contains("0x7ad61ec8fb100cee"),
            "{text}"
        );
        let error = check_schema("r", None, "0x7ad61ec8fb100cee").unwrap_err();
        assert!(error.to_string().contains("no schema-hash.txt"));

        // And through a local renderer, the way --renderer reads one.
        let dir = scratch("schema");
        std::fs::write(dir.join(ARCHIVE_NAME), b"!<arch>\n").unwrap();
        std::fs::write(dir.join("schema-hash.txt"), "0x0000000000000001\n").unwrap();
        let error = local(&dir, Target::Simulator, "0x7ad61ec8fb100cee").unwrap_err();
        assert!(matches!(error, RendererError::Schema { .. }), "{error}");
        std::fs::write(dir.join("schema-hash.txt"), "0x7ad61ec8fb100cee\n").unwrap();
        assert_eq!(
            local(&dir, Target::Simulator, "0x7ad61ec8fb100cee").unwrap(),
            dir.join(ARCHIVE_NAME)
        );
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn fr94_the_slice_follows_the_target() {
        let dir = scratch("slices");
        let xcframework = dir.join("r.xcframework");
        for name in ["ios-arm64", "ios-arm64-simulator"] {
            std::fs::create_dir_all(xcframework.join(name)).unwrap();
            std::fs::write(xcframework.join(name).join(ARCHIVE_NAME), b"").unwrap();
        }
        std::fs::write(dir.join("schema-hash.txt"), "0x01\n").unwrap();
        assert_eq!(
            local(&xcframework, Target::Device, "1").unwrap(),
            xcframework.join("ios-arm64").join(ARCHIVE_NAME)
        );
        assert_eq!(
            local(&dir, Target::Simulator, "0x1").unwrap(),
            xcframework.join("ios-arm64-simulator").join(ARCHIVE_NAME)
        );
        let _ = std::fs::remove_dir_all(dir);
    }
}
