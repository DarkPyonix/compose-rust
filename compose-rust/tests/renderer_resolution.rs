//! The rules the build script acquires the renderer by, exercised directly.
//!
//! `build/renderer_dir.rs` is included from `build.rs`, and a build script is never
//! compiled for test, so anything asserted inside it is asserted nowhere. Including the
//! same file here is what gives it coverage.
//!
//! Nothing here touches the network. The module takes its downloader as a closure for
//! exactly that reason, so every branch of the search order, including the one that
//! downloads, runs from a temporary directory in a few milliseconds.

#![allow(dead_code)]

mod renderer_dir {
    include!("../build/renderer_dir.rs");
}

use renderer_dir::elf;
use renderer_dir::sha256::{Sha256, checksum_from_sha256_file, sha256_file, sha256_hex};
use renderer_dir::{
    CACHE_DIR_ENV, Fetch, FetchError, PUBLISHED_TARGETS, RENDERER_DIR_ENV, Renderer, RendererKind,
    RendererSource, Request, STATIC_TARGETS, acquire_renderer, artifact_file_name, artifact_target,
    artifact_url, cached_renderer_dir, default_cache_root, download_dir, every_failure_message,
    renderer_lib_file, renderer_lib_subdir, renderer_static_file, sibling_checksum,
};
use std::path::{Path, PathBuf};

/// The crate version the published release this test suite describes was cut for.
const SAMPLE_VERSION: &str = "0.0.0";
/// The desktop target these tests build their fixtures for. Passed in rather than taken
/// from the host, so the same assertions run identically on every machine, and Linux
/// rather than macOS because a macOS fixture would have to be a real Mach-O library for
/// the naming step to accept it. That step has a test of its own, further down, which
/// only runs where it can build one.
const SAMPLE_TARGET: &str = "linux-x64";
const SAMPLE_TARGET_OS: &str = "linux";

// -------------------------------------------------------------------------------------
// Artifact naming
// -------------------------------------------------------------------------------------

/// Every one of these has to name a file the release actually publishes, or the crate's
/// instructions send someone to a download link for something that does not exist.
///
/// Cargo and the release artifacts do not spell architectures the same way. Joining the
/// two halves raw was correct on exactly one platform, macOS, which is the platform
/// everything here was checked on.
#[test]
fn nfr4_target_names_match_the_published_artifacts() {
    assert_eq!(artifact_target("macos", "aarch64"), "macos-aarch64");
    assert_eq!(artifact_target("linux", "x86_64"), "linux-x64");
    assert_eq!(artifact_target("linux", "aarch64"), "linux-arm64");
    assert_eq!(artifact_target("windows", "x86_64"), "windows-x64");
}

/// The four names above are the four the build script will download for, and no more.
/// A target that reaches the download step with a name outside this list would ask for a
/// URL that does not exist.
#[test]
fn nfr11_the_downloadable_targets_are_the_ones_the_release_builds() {
    let built_by_the_release_workflow: Vec<String> = [
        ("macos", "aarch64"),
        ("windows", "x86_64"),
        ("linux", "x86_64"),
        ("linux", "aarch64"),
    ]
    .into_iter()
    .map(|(os, arch)| artifact_target(os, arch))
    .collect();
    assert_eq!(PUBLISHED_TARGETS, built_by_the_release_workflow);
}

/// The address the build script fetches from, spelled out once so that a change to it
/// has to be a deliberate edit to a test rather than a silent 404 on someone's machine.
#[test]
fn nfr11_the_download_address_is_the_release_for_this_crate_version() {
    let artifact = artifact_file_name("0.0.0", "macos-aarch64");
    assert_eq!(
        artifact,
        "compose-rust-renderer-v0.0.0-macos-aarch64.tar.gz"
    );
    assert_eq!(
        artifact_url("0.0.0", &artifact),
        "https://github.com/DarkPyonix/compose-rust/releases/download/v0.0.0/\
         compose-rust-renderer-v0.0.0-macos-aarch64.tar.gz"
    );
    assert_eq!(
        sibling_checksum(Path::new(&artifact)).to_string_lossy(),
        format!("{artifact}.sha256")
    );
}

// -------------------------------------------------------------------------------------
// The checksum the build script verifies with
// -------------------------------------------------------------------------------------

/// FIPS 180-4's own vectors. The build script refuses to unpack anything whose digest it
/// cannot reproduce, so a hash that is subtly wrong would refuse every artifact the
/// release publishes, and a hash that is wrong in the other direction would accept
/// anything at all.
#[test]
fn nfr11_sha256_reproduces_the_published_vectors() {
    assert_eq!(
        sha256_hex(b""),
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    );
    assert_eq!(
        sha256_hex(b"abc"),
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    );
    assert_eq!(
        sha256_hex(b"abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"),
        "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
    );
    // A million bytes, which is the vector that catches a broken length field: everything
    // shorter fits in a block count whose top bytes are zero.
    let mut million = Sha256::new();
    for _ in 0..1000 {
        million.update(&[b'a'; 1000]);
    }
    assert_eq!(
        million.finish_hex(),
        "cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0"
    );
}

/// The `.sha256` files on the release are `shasum -a 256` output: the digest, two spaces,
/// the file name. Only the digest is read, because the name in the file is whatever the
/// release job passed on its command line.
#[test]
fn nfr11_the_checksum_file_is_read_as_shasum_writes_it() {
    let line = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855  \
                compose-rust-renderer-v0.0.0-macos-aarch64.tar.gz\n";
    assert_eq!(
        checksum_from_sha256_file(line).as_deref(),
        Some("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
    );
    assert_eq!(checksum_from_sha256_file(""), None);
    assert_eq!(checksum_from_sha256_file("not a digest  file"), None);
    // 63 characters. Close enough to look right in a log and wrong enough to accept a
    // different file.
    assert_eq!(
        checksum_from_sha256_file(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b85  file"
        ),
        None
    );
}

// -------------------------------------------------------------------------------------
// The cache
// -------------------------------------------------------------------------------------

/// Outside `target/`, and keyed by both version and target. Inside `target/` it would be
/// re-downloaded after every `cargo clean` and duplicated for every project on the
/// machine; keyed by less than both, two crate versions or two architectures would land
/// on top of each other.
#[test]
fn nfr11_the_cache_lives_outside_target_and_is_keyed_by_version_and_target() {
    // Both names are a published contract: people set them in CI files and shell profiles,
    // so renaming one is a breaking change rather than a refactor.
    assert_eq!(RENDERER_DIR_ENV, "COMPOSE_RUST_RENDERER_DIR");
    assert_eq!(CACHE_DIR_ENV, "COMPOSE_RUST_CACHE_DIR");

    let unix = default_cache_root(Some(Path::new("/home/dev")), None, false).unwrap();
    assert_eq!(unix, Path::new("/home/dev/.cache/compose-rust"));

    let windows = default_cache_root(None, Some(Path::new("C:/Users/dev/AppData/Local")), true);
    assert_eq!(
        windows.unwrap(),
        Path::new("C:/Users/dev/AppData/Local/compose-rust")
    );
    // Nowhere to put it is a case with its own message, not a panic and not `target/`.
    assert_eq!(default_cache_root(None, None, false), None);

    let root = Path::new("/cache");
    assert_eq!(
        cached_renderer_dir(root, "0.1.0", "linux-x64"),
        Path::new("/cache/renderer/v0.1.0/linux-x64")
    );
    for (version, target) in [("0.1.0", "linux-arm64"), ("0.2.0", "linux-x64")] {
        assert_ne!(
            cached_renderer_dir(root, version, target),
            cached_renderer_dir(root, "0.1.0", "linux-x64"),
            "{version} {target} must not share a directory with 0.1.0 linux-x64"
        );
    }
    assert!(
        !cached_renderer_dir(root, "0.1.0", "linux-x64")
            .to_string_lossy()
            .contains("target"),
        "the cache must survive cargo clean"
    );
}

// -------------------------------------------------------------------------------------
// The search order
// -------------------------------------------------------------------------------------

/// The variable wins over everything, including a cache that is already populated and a
/// download that would otherwise happen. A build that was deliberately pointed at a
/// renderer, to test a local build of it or because the machine is air-gapped, must not
/// quietly acquire a different one.
#[test]
fn nfr10_the_renderer_dir_variable_beats_the_cache_and_the_download() {
    let temp = TempDir::new("env-wins");
    let pointed_at = renderer_tree(&temp.path().join("somewhere-else"));
    // A cache entry that would have answered, had the variable not been set.
    renderer_tree(&cached_renderer_dir(
        &temp.path().join("cache"),
        SAMPLE_VERSION,
        SAMPLE_TARGET,
    ));

    let renderer =
        acquire(&temp, Some(&pointed_at), Network::Forbidden).expect("the variable is set");
    assert_eq!(renderer.source, RendererSource::Environment);
    assert_eq!(
        renderer.lib_dir,
        pointed_at.join(renderer_lib_subdir(SAMPLE_TARGET_OS))
    );
}

/// Set but wrong is a failure, not a fallback. Falling through to the download would mean
/// a typo in the variable silently builds against something other than what it names.
#[test]
fn nfr10_a_renderer_dir_with_nothing_in_it_fails_rather_than_downloading() {
    let temp = TempDir::new("env-empty");
    let empty = temp.path().join("empty");
    std::fs::create_dir_all(&empty).unwrap();
    renderer_tree(&cached_renderer_dir(
        &temp.path().join("cache"),
        SAMPLE_VERSION,
        SAMPLE_TARGET,
    ));

    let message = acquire(&temp, Some(&empty), Network::Forbidden).expect_err("nothing is there");
    assert!(message.contains(RENDERER_DIR_ENV), "{message}");
    assert!(
        message.contains(renderer_lib_file(SAMPLE_TARGET_OS)),
        "the message has to name what it looked for: {message}"
    );
    assert!(
        message.contains("Nothing was downloaded"),
        "the message has to say why the cache and the release were not consulted: {message}"
    );
}

/// An unpacked renderer in the cache is the whole point of the cache: the second project
/// on the machine, and every build after `cargo clean`, costs no network at all.
#[test]
fn nfr11_a_cached_renderer_is_used_with_no_network() {
    let temp = TempDir::new("cache-hit");
    let cached = renderer_tree(&cached_renderer_dir(
        &temp.path().join("cache"),
        SAMPLE_VERSION,
        SAMPLE_TARGET,
    ));

    let renderer = acquire(&temp, None, Network::Forbidden).expect("the cache holds one");
    assert_eq!(renderer.source, RendererSource::Cache);
    assert_eq!(
        renderer.lib_dir,
        cached.join(renderer_lib_subdir(SAMPLE_TARGET_OS))
    );
}

/// The cache is keyed by version, so a renderer cached for another version is not this
/// version's renderer and must not be linked into it.
#[test]
fn nfr11_a_renderer_cached_for_another_version_is_not_a_cache_hit() {
    let temp = TempDir::new("cache-other-version");
    renderer_tree(&cached_renderer_dir(
        &temp.path().join("cache"),
        "0.9.9",
        SAMPLE_TARGET,
    ));

    let message = acquire(&temp, None, Network::Forbidden).expect_err("no entry for this version");
    assert!(
        message.contains(&artifact_file_name(SAMPLE_VERSION, SAMPLE_TARGET)),
        "{message}"
    );
}

/// The artifact already sitting in the download directory is unpacked without a network.
/// This is what makes the offline instructions real rather than an apology: the message
/// says to put two files somewhere, and putting them there works.
#[test]
fn nfr11_an_artifact_already_downloaded_is_verified_and_unpacked_offline() {
    let temp = TempDir::new("local-artifact");
    stage_artifact(&temp, Checksum::Correct);

    let renderer = acquire(&temp, None, Network::Forbidden).expect("the tarball is here");
    assert_eq!(renderer.source, RendererSource::LocalArtifact);
    assert!(
        renderer
            .lib_dir
            .join(renderer_lib_file(SAMPLE_TARGET_OS))
            .is_file(),
        "the renderer has to be unpacked at {}",
        renderer.lib_dir.display()
    );
}

/// The download path, with the network stubbed by a closure that copies a prepared file.
/// Everything after the transfer, which is the verification, the unpacking and the layout
/// check, is the real code.
#[test]
fn nfr11_a_downloaded_artifact_is_verified_and_unpacked() {
    let temp = TempDir::new("download");
    let prepared = build_artifact(&temp.path().join("release"), Checksum::Correct);

    let served = prepared.clone();
    let fetch = move |url: &str, destination: &Path| -> Result<(), FetchError> {
        let source = if url.ends_with(".sha256") {
            sibling_checksum(&served)
        } else {
            served.clone()
        };
        std::fs::copy(source, destination)
            .map(|_| ())
            .map_err(|error| FetchError::Failed(error.to_string()))
    };

    let renderer =
        acquire(&temp, None, Network::Allowed(&fetch)).expect("the release serves this target");
    assert_eq!(renderer.source, RendererSource::Download);
    assert!(
        renderer
            .lib_dir
            .join(renderer_lib_file(SAMPLE_TARGET_OS))
            .is_file(),
        "the renderer has to be unpacked at {}",
        renderer.lib_dir.display()
    );

    // And the next build is a cache hit that needs nothing at all.
    let again = acquire(&temp, None, Network::Forbidden).expect("now cached");
    assert_eq!(again.source, RendererSource::Cache);
    assert_eq!(again.lib_dir, renderer.lib_dir);
}

// -------------------------------------------------------------------------------------
// The static renderer: one executable
// -------------------------------------------------------------------------------------

/// Stand-in bytes for a static archive. Nothing reads inside one before the linker does,
/// so its content only has to survive the trip unchanged.
const ARCHIVE_BYTES: &[u8] = b"!<arch>\nstand-in for the renderer's static archive\n";

/// A distribution holding the static renderer: `lib/` for an unpacked artifact, or the
/// archive straight in the directory, which is how `build-macos.sh` and `build-linux.sh`
/// lay out what they write.
fn static_tree(root: &Path, flat: bool) -> PathBuf {
    let lib_dir = if flat {
        root.to_path_buf()
    } else {
        root.join("lib")
    };
    std::fs::create_dir_all(&lib_dir).unwrap();
    std::fs::write(
        lib_dir.join(renderer_static_file(SAMPLE_TARGET_OS)),
        ARCHIVE_BYTES,
    )
    .unwrap();
    lib_dir
}

/// Every target published as a static archive is a target the release publishes at all,
/// so a static target cannot be one nothing can download.
#[test]
fn nfr14_the_static_targets_are_published_targets() {
    assert!(!STATIC_TARGETS.is_empty());
    for target in STATIC_TARGETS {
        assert!(
            PUBLISHED_TARGETS.contains(target),
            "{target} is said to be static and is not published"
        );
    }
    for target in ["macos-aarch64", "linux-x64"] {
        assert!(
            STATIC_TARGETS.contains(&target),
            "{target} has a static renderer and has to be published as one"
        );
    }
}

/// The release artifact for macOS and Linux is the static archive. It is downloaded,
/// verified and unpacked the same way as a shared library, and then left exactly as it
/// arrived: it has no name for an executable to record, because it ends up inside it.
#[test]
fn nfr15_a_static_archive_is_downloaded_unpacked_and_left_as_it_arrived() {
    let temp = TempDir::new("static-download");
    let release = temp.path().join("release");
    static_tree(&release.join("staging"), false);
    let prepared = pack(
        &release.join("staging"),
        &release,
        Checksum::Correct,
        SAMPLE_TARGET,
    );

    let served = prepared.clone();
    let fetch = move |url: &str, destination: &Path| -> Result<(), FetchError> {
        let source = if url.ends_with(".sha256") {
            sibling_checksum(&served)
        } else {
            served.clone()
        };
        std::fs::copy(source, destination)
            .map(|_| ())
            .map_err(|error| FetchError::Failed(error.to_string()))
    };

    let renderer =
        acquire(&temp, None, Network::Allowed(&fetch)).expect("the release serves this target");
    assert_eq!(renderer.source, RendererSource::Download);
    assert_eq!(renderer.kind, RendererKind::Static);
    let archive = renderer
        .lib_dir
        .join(renderer_static_file(SAMPLE_TARGET_OS));
    assert_eq!(
        std::fs::read(&archive).unwrap(),
        ARCHIVE_BYTES,
        "the archive was changed on its way in"
    );

    let again = acquire(&temp, None, Network::Forbidden).expect("now cached");
    assert_eq!(again.source, RendererSource::Cache);
    assert_eq!(again.kind, RendererKind::Static);
    assert_eq!(again.lib_dir, renderer.lib_dir);
}

/// The variable takes the directory a static build wrote, which holds the archive with no
/// `lib/` around it.
#[test]
fn nfr10_the_variable_accepts_the_directory_a_static_build_wrote() {
    let temp = TempDir::new("static-env");
    let built = static_tree(&temp.path().join("build/linux"), true);

    let renderer = acquire(&temp, Some(&built), Network::Forbidden).expect("an archive is there");
    assert_eq!(renderer.source, RendererSource::Environment);
    assert_eq!(renderer.kind, RendererKind::Static);
    assert_eq!(renderer.lib_dir, built);
}

/// A directory holding both is linked as the archive, because the archive is what makes
/// the application one file.
#[test]
fn nfr15_the_static_archive_wins_where_a_distribution_holds_both() {
    let temp = TempDir::new("static-and-shared");
    let root = renderer_tree(&temp.path().join("both"));
    static_tree(&root, false);

    let renderer = acquire(&temp, Some(&root), Network::Forbidden).expect("both are there");
    assert_eq!(renderer.kind, RendererKind::Static);
    assert_eq!(renderer.lib_dir, root.join("lib"));
}

/// A checkout's static build comes before its native image, and the native image still
/// answers when there is no static build.
#[test]
fn nfr14_a_workspace_static_build_comes_before_the_native_image() {
    let temp = TempDir::new("workspace-order");
    let static_dir = temp.path().join("build/linux");
    let shared_root = renderer_tree(&temp.path().join("build/native-image/dist"));
    let shared_dir = shared_root.join(renderer_lib_subdir(SAMPLE_TARGET_OS));
    let request = |workspace: &[&Path]| {
        acquire_renderer(&Request {
            env_dir: None,
            workspace_dirs: workspace,
            cache_root: Some(&temp.path().join("cache")),
            crate_version: SAMPLE_VERSION,
            target: SAMPLE_TARGET,
            target_os: SAMPLE_TARGET_OS,
            crate_schema_hash: None,
            crate_renderer_tree: None,
            release_base_url: None,
            frame_phases: false,
            fetch: None,
        })
    };

    let shared =
        request(&[static_dir.as_path(), shared_dir.as_path()]).expect("the native image is there");
    assert_eq!(shared.source, RendererSource::Workspace);
    assert_eq!(shared.kind, RendererKind::Shared);

    static_tree(&static_dir, true);
    let archive =
        request(&[static_dir.as_path(), shared_dir.as_path()]).expect("the static build is there");
    assert_eq!(archive.source, RendererSource::Workspace);
    assert_eq!(archive.kind, RendererKind::Static);
    assert_eq!(archive.lib_dir, static_dir);
}

// -------------------------------------------------------------------------------------
// Windows: the static kit is the renderer
// -------------------------------------------------------------------------------------

const WINDOWS_TARGET: &str = "windows-x64";
const WINDOWS_OS: &str = "windows";

/// What `build-windows.sh` writes into `renderer/build/windows`, and what the release
/// tarball carries at its root: the archive with `native/`, `gcc/` and `skiko/` beside it.
fn windows_kit(root: &Path) -> PathBuf {
    std::fs::create_dir_all(root.join("native")).unwrap();
    std::fs::write(root.join(renderer_static_file(WINDOWS_OS)), ARCHIVE_BYTES).unwrap();
    std::fs::write(root.join("native/dxc-windows-native.lib"), b"lib").unwrap();
    root.to_path_buf()
}

/// Windows ships the Kotlin/Native static kit, so it is a static target, and the
/// GraalVM DLL is no longer a renderer there.
#[test]
fn nfr14_windows_is_a_static_target() {
    assert!(STATIC_TARGETS.contains(&WINDOWS_TARGET));
    assert!(PUBLISHED_TARGETS.contains(&WINDOWS_TARGET));
}

/// The directory `build-windows.sh` writes resolves as a static renderer, kit root and all.
#[test]
fn nfr14_a_windows_workspace_kit_is_static() {
    let temp = TempDir::new("windows-workspace");
    let kit = windows_kit(&temp.path().join("build/windows"));
    let renderer = acquire_renderer(&Request {
        env_dir: None,
        workspace_dirs: &[kit.as_path()],
        cache_root: Some(&temp.path().join("cache")),
        crate_version: SAMPLE_VERSION,
        target: WINDOWS_TARGET,
        target_os: WINDOWS_OS,
        crate_schema_hash: None,
        crate_renderer_tree: None,
        release_base_url: None,
        frame_phases: false,
        fetch: None,
    })
    .expect("the kit is there");
    assert_eq!(renderer.source, RendererSource::Workspace);
    assert_eq!(renderer.kind, RendererKind::Static);
    assert_eq!(renderer.lib_dir, kit);
}

/// A downloaded `compose-rust-renderer-v<ver>-windows-x64.tar.gz` is unpacked and linked as
/// the static kit, with its sibling directories intact.
#[test]
fn nfr15_a_windows_tarball_is_unpacked_as_the_static_kit() {
    let temp = TempDir::new("windows-download");
    let release = temp.path().join("release");
    windows_kit(&release.join("staging"));
    let prepared = pack(
        &release.join("staging"),
        &release,
        Checksum::Correct,
        WINDOWS_TARGET,
    );
    let served = prepared.clone();
    let fetch = move |url: &str, destination: &Path| -> Result<(), FetchError> {
        let source = if url.ends_with(".sha256") {
            sibling_checksum(&served)
        } else {
            served.clone()
        };
        std::fs::copy(source, destination)
            .map(|_| ())
            .map_err(|error| FetchError::Failed(error.to_string()))
    };
    let cache = temp.path().join("cache");
    let renderer = acquire_for(
        WINDOWS_TARGET,
        WINDOWS_OS,
        &temp,
        None,
        Network::Allowed(&fetch),
        &cache,
    )
    .expect("the release serves this target");
    assert_eq!(renderer.source, RendererSource::Download);
    assert_eq!(renderer.kind, RendererKind::Static);
    assert!(
        renderer
            .lib_dir
            .join("native/dxc-windows-native.lib")
            .is_file()
    );
    assert!(
        renderer
            .lib_dir
            .join(renderer_static_file(WINDOWS_OS))
            .is_file()
    );
}

/// A leftover GraalVM DLL is not a renderer on Windows: the directory holding only it
/// is refused instead of linked.
#[test]
fn nfr14_a_windows_dll_alone_is_not_a_renderer() {
    let temp = TempDir::new("windows-dll");
    let bin = temp.path().join("dist/bin");
    std::fs::create_dir_all(&bin).unwrap();
    std::fs::write(bin.join("libcompose_rust_renderer.dll"), b"MZ").unwrap();
    let cache = temp.path().join("cache");
    let error = acquire_for(
        WINDOWS_TARGET,
        WINDOWS_OS,
        &temp,
        Some(&temp.path().join("dist")),
        Network::Forbidden,
        &cache,
    )
    .expect_err("a DLL is not the Windows renderer any more");
    assert!(error.contains(renderer_static_file(WINDOWS_OS)), "{error}");
}

// -------------------------------------------------------------------------------------
// Refusals
// -------------------------------------------------------------------------------------

/// A digest that does not match means the bytes are not the bytes the release published,
/// and they are not unpacked. Much the likeliest cause is a transfer that was cut short,
/// which would otherwise unpack into a renderer that fails at link time with nothing
/// pointing back at the download.
#[test]
fn nfr11_an_artifact_whose_checksum_does_not_match_is_not_unpacked() {
    let temp = TempDir::new("bad-checksum");
    let tarball = stage_artifact(&temp, Checksum::Wrong);
    let unpacked = cached_renderer_dir(&temp.path().join("cache"), SAMPLE_VERSION, SAMPLE_TARGET);

    let message = acquire(&temp, None, Network::Forbidden).expect_err("the digest is wrong");
    assert!(
        message.contains(&sha256_file(&tarball).unwrap()),
        "the message has to show what the file actually hashes to: {message}"
    );
    assert!(
        message.contains("0000000000000000000000000000000000000000000000000000000000000000"),
        "the message has to show what was expected: {message}"
    );
    assert!(
        !unpacked.exists(),
        "nothing may be unpacked at {}",
        unpacked.display()
    );
}

/// A target the release does not build is told so by name. A bare 404 cannot distinguish
/// "this platform has no renderer" from "this release is missing", and those have
/// completely different answers.
#[test]
fn nfr11_a_target_with_no_published_artifact_says_so_instead_of_downloading() {
    let temp = TempDir::new("unpublished");
    let cache = temp.path().join("cache");
    let message = acquire_for(
        "freebsd-x86_64",
        "freebsd",
        &temp,
        None,
        Network::Forbidden,
        &cache,
    )
    .expect_err("freebsd is not published");

    assert!(message.contains("freebsd-x86_64"), "{message}");
    for published in PUBLISHED_TARGETS {
        assert!(
            message.contains(published),
            "the message has to list what is published, and {published} is missing: {message}"
        );
    }
    assert!(
        !message.contains("Put these two files"),
        "this is not the offline failure and must not read like one: {message}"
    );
}

/// No network means the build names the two files and the directory to put them in. A
/// build that could only say "network error" would leave an air-gapped machine with no
/// route at all.
#[test]
fn nfr11_an_offline_build_names_the_file_and_where_to_put_it() {
    let temp = TempDir::new("offline");
    let unreachable = |_: &str, _: &Path| -> Result<(), FetchError> {
        Err(FetchError::Unreachable(
            "curl could not resolve github.com".to_string(),
        ))
    };
    let message = acquire(&temp, None, Network::Allowed(&unreachable)).expect_err("no network");

    let artifact = artifact_file_name(SAMPLE_VERSION, SAMPLE_TARGET);
    let downloads = download_dir(&temp.path().join("cache"));
    assert!(message.contains(&artifact), "{message}");
    assert!(message.contains(&format!("{artifact}.sha256")), "{message}");
    assert!(
        message.contains(&downloads.display().to_string()),
        "the message has to give the directory to put them in: {message}"
    );
    assert!(
        message.contains("curl could not resolve github.com"),
        "the message has to say what actually failed: {message}"
    );

    // And the route it describes is a route: put the files there and the build works.
    stage_artifact(&temp, Checksum::Correct);
    let renderer = acquire(&temp, None, Network::Forbidden).expect("the instructions work");
    assert_eq!(renderer.source, RendererSource::LocalArtifact);
}

/// The server answering "no such file" is a different failure from not reaching it, and
/// gets a different message. This is the one a 404 would otherwise be.
#[test]
fn nfr11_a_release_that_does_not_carry_the_artifact_is_told_apart_from_being_offline() {
    let temp = TempDir::new("not-in-release");
    let missing = |_: &str, _: &Path| -> Result<(), FetchError> { Err(FetchError::NotFound) };
    let message = acquire(&temp, None, Network::Allowed(&missing)).expect_err("not published");

    assert!(
        message.contains(&artifact_file_name(SAMPLE_VERSION, SAMPLE_TARGET)),
        "{message}"
    );
    assert!(
        message.contains("network problem"),
        "the message has to rule out the failure it is not: {message}"
    );
    assert!(
        message.contains(&format!("releases/tag/v{SAMPLE_VERSION}")),
        "the message has to say where to look: {message}"
    );
}

/// A partially transferred file is never left where the next build would read it as a
/// complete download.
#[test]
fn nfr11_an_interrupted_download_is_not_mistaken_for_a_complete_one() {
    let temp = TempDir::new("interrupted");
    let cut_short = |_: &str, destination: &Path| -> Result<(), FetchError> {
        std::fs::write(destination, b"half a tarball").unwrap();
        Err(FetchError::Failed("the connection was reset".to_string()))
    };
    acquire(&temp, None, Network::Allowed(&cut_short)).expect_err("the transfer failed");

    let downloads = download_dir(&temp.path().join("cache"));
    let left_behind: Vec<PathBuf> = std::fs::read_dir(&downloads)
        .map(|entries| entries.flatten().map(|entry| entry.path()).collect())
        .unwrap_or_default();
    assert!(
        left_behind.is_empty(),
        "a failed download must leave nothing behind, found {left_behind:?}"
    );
}

/// An artifact for the wrong platform unpacks perfectly well and contains no renderer.
/// Saying that beats an undefined-symbol dump from the linker.
#[test]
fn nfr11_an_artifact_without_a_renderer_in_it_is_reported_as_such() {
    let temp = TempDir::new("wrong-platform");
    let staging = temp.path().join("staging");
    std::fs::create_dir_all(staging.join("lib")).unwrap();
    std::fs::write(staging.join("lib").join("something-else.so"), b"not it").unwrap();
    let tarball = pack(
        &staging,
        &download_dir(&temp.path().join("cache")),
        Checksum::Correct,
        SAMPLE_TARGET,
    );

    let message = acquire(&temp, None, Network::Forbidden).expect_err("no renderer inside");
    assert!(
        message.contains(renderer_lib_file(SAMPLE_TARGET_OS)),
        "the message has to name what was missing: {message}"
    );
    assert!(
        message.contains(&tarball.display().to_string()),
        "{message}"
    );
}

/// An unpacked macOS renderer is named after the cache entry it lives in, so that an
/// application which only depends on this crate can load it.
///
/// The artifact is built with the name `@rpath/libcompose_rust_renderer.dylib`, and
/// `@rpath` is resolved against the rpaths of whatever loaded it. Cargo hands a
/// dependency's link search paths and link libraries down to the final binary but not its
/// link arguments, and an rpath is a link argument, so the application has none. It links
/// cleanly and then dies on startup with dyld unable to find a library that is sitting in
/// the cache. This is the step that stops that, and a real Mach-O library is the only
/// thing that can prove it happened.
#[cfg(target_os = "macos")]
#[test]
fn nfr11_the_unpacked_macos_renderer_is_named_after_where_it_will_live() {
    let temp = TempDir::new("install-name");
    let staging = temp.path().join("staging");
    let lib_dir = staging.join(renderer_lib_subdir("macos"));
    std::fs::create_dir_all(&lib_dir).unwrap();

    // A real dylib, carrying the same name the release artifact carries.
    let source = temp.path().join("renderer.c");
    std::fs::write(
        &source,
        "int compose_rust_renderer_run(void) { return 0; }\n",
    )
    .unwrap();
    let library = lib_dir.join(renderer_lib_file("macos"));
    let built = std::process::Command::new("cc")
        // The renderer's own image is linked with room to grow its load commands, which
        // is what lets its install name be replaced with a longer one. A fixture linked
        // without that padding is rejected, correctly, so it asks for the same padding.
        .args([
            "-dynamiclib",
            "-Wl,-headerpad_max_install_names",
            "-install_name",
        ])
        .arg(format!("@rpath/{}", renderer_lib_file("macos")))
        .arg("-o")
        .arg(&library)
        .arg(&source)
        .status()
        .expect("cc comes with the tools the Rust linker already needs");
    assert!(built.success(), "building the fixture library failed");

    let cache = temp.path().join("cache");
    pack(
        &staging,
        &download_dir(&cache),
        Checksum::Correct,
        "macos-aarch64",
    );
    let renderer = acquire_for(
        "macos-aarch64",
        "macos",
        &temp,
        None,
        Network::Forbidden,
        &cache,
    )
    .expect("the tarball is here");

    let installed = renderer.lib_dir.join(renderer_lib_file("macos"));
    let name = std::process::Command::new("otool")
        .arg("-D")
        .arg(&installed)
        .output()
        .expect("otool comes with the same tools");
    let name = String::from_utf8_lossy(&name.stdout);
    let recorded = name.lines().nth(1).unwrap_or_default().trim();
    assert_eq!(
        recorded,
        installed.to_string_lossy(),
        "the unpacked library still answers to {recorded}, which no dependent can resolve"
    );
}

/// The same naming happens to a renderer that was never downloaded.
///
/// A checkout of this repository builds its own renderer and the build script finds it in
/// the workspace, which is the path everyone working here uses every day. Naming only the
/// unpacked artifact would leave that path loading the renderer by an rpath no consumer
/// has, and an rpath is exactly what hid this failure for as long as it did.
#[cfg(target_os = "macos")]
#[test]
fn nfr11_a_renderer_built_in_the_workspace_is_named_after_where_it_sits() {
    let temp = TempDir::new("workspace-name");
    let lib_dir = temp.path().join("dist/lib");
    let library = macos_renderer(&lib_dir, "@rpath/libcompose_rust_renderer.dylib");

    let renderer = acquire_renderer(&Request {
        env_dir: None,
        workspace_dirs: &[lib_dir.as_path()],
        cache_root: Some(&temp.path().join("cache")),
        crate_version: SAMPLE_VERSION,
        target: "macos-aarch64",
        target_os: "macos",
        crate_schema_hash: None,
        crate_renderer_tree: None,
        release_base_url: None,
        frame_phases: false,
        fetch: None,
    })
    .expect("the workspace has a renderer in it");

    assert_eq!(renderer.source, RendererSource::Workspace);
    assert_eq!(
        install_name(&library),
        library.to_string_lossy(),
        "a renderer built in the workspace still answers to a name no application can \
         resolve"
    );
}

/// And to one the variable points at, which is how a vendored or hand built renderer
/// arrives. Every route through the search order ends in the same place.
#[cfg(target_os = "macos")]
#[test]
fn nfr10_a_renderer_the_variable_points_at_is_named_after_where_it_sits() {
    let temp = TempDir::new("env-name");
    let root = temp.path().join("vendored");
    let library = macos_renderer(&root.join("lib"), "@rpath/libcompose_rust_renderer.dylib");

    let renderer = acquire_renderer(&Request {
        env_dir: Some(&root),
        workspace_dirs: &[temp.path().join("no-workspace/lib").as_path()],
        cache_root: Some(&temp.path().join("cache")),
        crate_version: SAMPLE_VERSION,
        target: "macos-aarch64",
        target_os: "macos",
        crate_schema_hash: None,
        crate_renderer_tree: None,
        release_base_url: None,
        frame_phases: false,
        fetch: None,
    })
    .expect("the variable points at a renderer");

    assert_eq!(renderer.source, RendererSource::Environment);
    assert_eq!(install_name(&library), library.to_string_lossy());
}

/// A directory reached through a relative path is spelled absolutely before it becomes a
/// name.
///
/// `COMPOSE_RUST_RENDERER_DIR` is routinely set to a path relative to the build, which
/// is what the sample release workflow does. The name written into the library is the name
/// every application that links it looks it up by, and a relative one would be resolved
/// against whatever directory that application happens to be started from.
#[test]
fn nfr10_a_renderer_reached_by_a_relative_path_is_named_absolutely() {
    let resolved = renderer_dir::absolute(Path::new("dist/lib"));
    assert!(
        resolved.is_absolute(),
        "{} would be resolved against the working directory of whatever runs the program",
        resolved.display()
    );
    assert!(resolved.ends_with("dist/lib"));

    // A path with no drive is relative to the current drive on Windows.
    let already = Path::new(if cfg!(windows) {
        "C:/somewhere/lib"
    } else {
        "/somewhere/lib"
    });
    assert_eq!(
        renderer_dir::absolute(already),
        already,
        "an absolute path is left exactly as it was spelled, symbolic links and all"
    );
}

/// A renderer that already carries the right name is not touched.
///
/// Every build runs through this step. Rewriting sixty megabytes each time would be a
/// waste, and it would turn a renderer someone has vendored into a read-only directory
/// from something that works into a build failure. The read-only library here is the
/// assertion: a build that writes fails, and this one must not.
#[cfg(target_os = "macos")]
#[test]
fn nfr11_a_renderer_that_already_answers_to_its_location_is_left_alone() {
    let temp = TempDir::new("already-named");
    let lib_dir = temp.path().join("dist/lib");
    let library = macos_renderer(&lib_dir, "placeholder");
    let absolute = library.to_string_lossy().to_string();
    let named = std::process::Command::new("install_name_tool")
        .args(["-id", &absolute])
        .arg(&library)
        .status()
        .expect("install_name_tool comes with the tools the Rust linker needs");
    assert!(named.success());
    read_only(&library);

    let renderer = acquire_renderer(&Request {
        env_dir: None,
        workspace_dirs: &[lib_dir.as_path()],
        cache_root: Some(&temp.path().join("cache")),
        crate_version: SAMPLE_VERSION,
        target: "macos-aarch64",
        target_os: "macos",
        crate_schema_hash: None,
        crate_renderer_tree: None,
        release_base_url: None,
        frame_phases: false,
        fetch: None,
    });

    let renderer = renderer.unwrap_or_else(|message| {
        panic!("a renderer that is already named after itself was rewritten anyway:\n{message}")
    });
    assert_eq!(renderer.source, RendererSource::Workspace);
    assert_eq!(install_name(&library), absolute);
}

// -------------------------------------------------------------------------------------
// The Linux half of the same rule: a SONAME that is the library's absolute path
// -------------------------------------------------------------------------------------

/// The renderer is published with no SONAME, and GNU ld records a library with none that
/// it found through `-l` by its bare file name. The loader then has to search for that on
/// a path an application that merely depends on this crate does not have, which is how
/// every Linux binary linking the renderer died with "cannot open shared object file".
/// Every linker copies a SONAME into `DT_NEEDED` verbatim, so naming the library after its
/// absolute path is what makes the dependents record that path.
#[test]
fn nfr11_a_linux_renderer_is_named_after_where_it_is_unpacked() {
    let temp = TempDir::new("soname");
    let staging = temp.path().join("staging");
    renderer_tree(&staging);
    let cache = temp.path().join("cache");
    pack(
        &staging,
        &download_dir(&cache),
        Checksum::Correct,
        SAMPLE_TARGET,
    );

    let before = staging
        .join(renderer_lib_subdir(SAMPLE_TARGET_OS))
        .join(renderer_lib_file(SAMPLE_TARGET_OS));
    assert_eq!(
        elf::soname(&before).unwrap(),
        None,
        "the fixture was supposed to look like the published renderer, which has no SONAME"
    );

    let renderer = acquire_for(
        SAMPLE_TARGET,
        SAMPLE_TARGET_OS,
        &temp,
        None,
        Network::Forbidden,
        &cache,
    )
    .expect("the tarball is here");

    // The name is where the library ended up, not the scratch directory it was unpacked
    // into before being moved there.
    let after = renderer.lib_dir.join(renderer_lib_file(SAMPLE_TARGET_OS));
    assert!(after.is_absolute());
    assert_eq!(
        elf::soname(&after).unwrap().as_deref(),
        Some(after.to_str().unwrap()),
        "the unpacked library does not answer to its own path, so anything linking it would \
         look for a bare file name on a search path it does not have"
    );
}

/// An artifact that was linked with a bare SONAME is renamed the same way, rather than
/// left to be recorded by that bare name.
#[test]
fn nfr11_a_linux_renderer_that_carries_a_bare_soname_is_renamed() {
    let temp = TempDir::new("bare-soname");
    let staging = temp.path().join("staging");
    renderer_tree_named(&staging, Some("libcompose_rust_renderer.so"));
    let cache = temp.path().join("cache");
    pack(
        &staging,
        &download_dir(&cache),
        Checksum::Correct,
        SAMPLE_TARGET,
    );

    let renderer = acquire_for(
        SAMPLE_TARGET,
        SAMPLE_TARGET_OS,
        &temp,
        None,
        Network::Forbidden,
        &cache,
    )
    .expect("the tarball is here");

    let after = renderer.lib_dir.join(renderer_lib_file(SAMPLE_TARGET_OS));
    assert_eq!(
        elf::soname(&after).unwrap().as_deref(),
        Some(after.to_str().unwrap())
    );
}

/// A renderer built in the workspace or pointed at by the variable is named the same way
/// as one that was downloaded, so the route people use every day is the route consumers
/// get.
#[test]
fn nfr10_a_linux_renderer_the_variable_points_at_is_named_after_where_it_sits() {
    let temp = TempDir::new("env-soname");
    let root = renderer_tree(&temp.path().join("vendored"));

    let renderer = acquire(&temp, Some(&root), Network::Forbidden).expect("the variable is set");
    assert_eq!(renderer.source, RendererSource::Environment);

    let library = renderer.lib_dir.join(renderer_lib_file(SAMPLE_TARGET_OS));
    assert_eq!(
        elf::soname(&library).unwrap().as_deref(),
        Some(library.to_str().unwrap())
    );
}

/// A Linux renderer that already answers to its location is not written to. The read-only
/// file is the assertion: a build that writes fails, and this one must not.
#[cfg(unix)]
#[test]
fn nfr11_a_linux_renderer_that_already_answers_to_its_location_is_left_alone() {
    let temp = TempDir::new("soname-already");
    let root = renderer_tree(&temp.path().join("vendored"));
    let library = root
        .join(renderer_lib_subdir(SAMPLE_TARGET_OS))
        .join(renderer_lib_file(SAMPLE_TARGET_OS));
    assert!(elf::set_soname(&library, library.to_str().unwrap()).unwrap());
    let named = std::fs::read(&library).unwrap();
    read_only(&library);

    let renderer = acquire(&temp, Some(&root), Network::Forbidden);
    let renderer = renderer.unwrap_or_else(|message| {
        panic!("a renderer that is already named after itself was rewritten anyway:\n{message}")
    });
    assert_eq!(renderer.source, RendererSource::Environment);
    assert_eq!(std::fs::read(&library).unwrap(), named);
}

/// A renderer that cannot be named fails the build with the message that says why and
/// what to do, rather than producing binaries that link and cannot start.
#[test]
fn nfr11_a_linux_renderer_that_cannot_be_named_fails_the_build() {
    let temp = TempDir::new("soname-no-slot");
    let root = temp.path().join("vendored");
    let lib_dir = root.join(renderer_lib_subdir(SAMPLE_TARGET_OS));
    std::fs::create_dir_all(&lib_dir).unwrap();
    std::fs::write(
        lib_dir.join(renderer_lib_file(SAMPLE_TARGET_OS)),
        elf::fixture::shared_object(elf::fixture::Shape {
            spare_slots: 0,
            ..elf::fixture::Shape::default()
        }),
    )
    .unwrap();

    let message = acquire(&temp, Some(&root), Network::Forbidden)
        .expect_err("there is no slot for the SONAME");
    assert!(message.contains("SONAME"), "{message}");
    assert!(message.contains("spare slot"), "{message}");
    assert!(message.contains(RENDERER_DIR_ENV), "{message}");
}

/// "There is no SONAME" and "this file was not read" have different answers, and a file
/// that is not a shared object at all has to give the second one. Reporting it as having
/// no SONAME would let a truncated download through to the linker.
#[test]
fn nfr11_a_library_that_cannot_be_read_is_not_reported_as_having_no_soname() {
    let temp = TempDir::new("not-elf");
    let library = temp.path().join("renderer.so");
    std::fs::write(&library, b"not a shared object").unwrap();

    let failure = elf::soname(&library).expect_err("this is not an ELF file");
    assert!(
        failure.contains("renderer.so"),
        "the failure has to name the file it read: {failure}"
    );
}

// -------------------------------------------------------------------------------------
// Instructions that rot
// -------------------------------------------------------------------------------------

/// No message may tell someone to run or read a file that is not in this repository.
///
/// This is the general form of a specific fault: the failure these messages replace said
/// to run `scripts/fetch-renderer.sh`, which has never existed here. The one automatic
/// route the crate offered was a dead end, and nothing noticed, because no test had ever
/// read the message. Any message added to the build script is walked by this test, so the
/// next dead path fails here instead of on someone's first build.
#[test]
fn nfr11_no_message_names_a_file_that_is_not_in_the_repository() {
    let repo_root = Path::new(env!("CARGO_MANIFEST_DIR"))
        .parent()
        .expect("the crate sits in the repository");
    let temp = TempDir::new("messages");

    let mut messages = every_failure_message(temp.path());
    // The run-time half of the same promise: what an application with no renderer prints.
    messages.push(compose_rust::boundary::no_renderer_message());

    let mut checked = 0;
    for message in &messages {
        for token in message.split_whitespace() {
            let Some(candidate) = repository_path(token) else {
                continue;
            };
            checked += 1;
            assert!(
                repo_root.join(candidate).exists(),
                "a message names {candidate}, which is not in the repository:\n\n{message}"
            );
        }
    }
    assert!(
        checked > 0,
        "the messages named no repository file at all, so this test proved nothing"
    );
}

/// A message may name one of this repository's build scripts only as something to run in a
/// checkout of the repository. The published crate carries none of
/// them, so "run renderer/desktop/scripts/build-windows.sh" alone is a dead end for an
/// application that depends on compose-rust; the message has to say where the script is
/// and what to do without one.
#[test]
fn nfr10_a_message_names_a_build_script_only_with_the_repository_it_is_in() {
    let temp = TempDir::new("script-messages");
    let mut messages = every_failure_message(temp.path());
    messages.push(compose_rust::boundary::no_renderer_message());

    let mut named = 0;
    for message in &messages {
        let names_script = message
            .split_whitespace()
            .filter_map(repository_path)
            .any(|path| {
                ["sh", "ps1", "py"]
                    .iter()
                    .any(|ext| Path::new(path).extension().is_some_and(|e| e == *ext))
            });
        if !names_script {
            continue;
        }
        named += 1;
        // Messages are wrapped at about 90 columns, so compare the words, not the lines.
        let words = message.split_whitespace().collect::<Vec<_>>().join(" ");
        assert!(
            words.contains("checkout of the compose-rust repository")
                && words.contains(renderer_dir::REPOSITORY_URL),
            "this message sends someone to a build script without saying it is only in a \
             checkout of the repository:\n\n{message}"
        );
    }
    assert!(
        named > 0,
        "no message named a build script, so this test proved nothing"
    );
}

/// A token out of a message that is meant to be a path in this repository.
///
/// Absolute paths are someone's cache or home directory, `http` is a link, and a
/// placeholder in angle brackets is a placeholder. What is left is a relative path with a
/// source or script extension, which is a claim about this tree.
fn repository_path(token: &str) -> Option<&str> {
    let trimmed = token.trim_matches(|c: char| "`'\"(),.;:".contains(c));
    if trimmed.is_empty()
        || trimmed.starts_with("http")
        || trimmed.starts_with('/')
        || trimmed.starts_with('~')
        || trimmed.starts_with('<')
        || trimmed.starts_with('$')
        || trimmed.starts_with('%')
        || trimmed.contains('\\')
        || trimmed.contains(':')
    {
        return None;
    }
    let extension = Path::new(trimmed).extension()?.to_str()?;
    matches!(
        extension,
        "sh" | "rs" | "toml" | "yml" | "yaml" | "kt" | "kts" | "md" | "ps1"
    )
    .then_some(trimmed)
}

// -------------------------------------------------------------------------------------
// The run-time half: a build with no renderer does not pretend to have worked
// -------------------------------------------------------------------------------------

/// Whatever this test run was built with, the message an application with no renderer
/// prints has to say what is missing and how a build gets one.
#[test]
fn nfr11_the_no_renderer_message_says_what_is_missing_and_how_builds_get_one() {
    let message = compose_rust::boundary::no_renderer_message();
    assert!(message.contains("without a renderer"), "{message}");
    assert!(
        message.contains("default-features = false"),
        "the message has to name what turns the renderer off: {message}"
    );
    assert_ne!(
        compose_rust::boundary::STATUS_NO_RENDERER,
        compose_rust::boundary::STATUS_OK,
        "a build with no renderer must not report success"
    );
}

/// Starting the application with no renderer and no mock does not return success.
///
/// Only a build that really has no renderer can answer this, so it compiles in exactly
/// that configuration. `scripts/check.sh` runs the suite a second time with
/// `--no-default-features`, which is where this actually executes.
#[cfg(not(any(renderer_linked, feature = "mock-renderer")))]
#[test]
fn nfr11_launching_without_a_renderer_does_not_return_success() {
    use compose_rust::boundary::{STATUS_NO_RENDERER, STATUS_OK};
    use compose_rust::protocol::{HostEvent, ProtocolError};
    use compose_rust::{Batch, LaunchBuilder, Runtime};

    /// A runtime with nothing in it. The launch fails before any Host is made, so what
    /// the runtime would have drawn never matters.
    struct Nothing(Batch);

    impl Runtime for Nothing {
        fn batch(&self) -> &Batch {
            &self.0
        }

        fn batch_mut(&mut self) -> &mut Batch {
            &mut self.0
        }

        fn rebuild(&mut self) {}

        fn render(&mut self, _frame_time_nanos: Option<u64>) {}

        fn handle_event(&mut self, _event: &HostEvent<'_>) -> Result<i64, ProtocolError> {
            Err(ProtocolError::InvalidValueKind(0))
        }
    }

    let status = LaunchBuilder::new()
        .try_launch_runtime(|| Box::new(Nothing(Batch::new())) as Box<dyn Runtime>);
    assert_ne!(
        status, STATUS_OK,
        "a binary with no renderer drew nothing, so it must not report success"
    );
    assert_eq!(status, STATUS_NO_RENDERER);
}

// -------------------------------------------------------------------------------------
// Fixtures
// -------------------------------------------------------------------------------------

/// Whether the build under test may use the network. Every test here says no, except the
/// one that stubs the transfer with a file copy.
enum Network<'a> {
    Forbidden,
    Allowed(Fetch<'a>),
}

fn acquire(temp: &TempDir, env_dir: Option<&Path>, fetch: Network) -> Result<Renderer, String> {
    let cache = temp.path().join("cache");
    acquire_for(
        SAMPLE_TARGET,
        SAMPLE_TARGET_OS,
        temp,
        env_dir,
        fetch,
        &cache,
    )
}

fn acquire_for(
    target: &str,
    target_os: &str,
    temp: &TempDir,
    env_dir: Option<&Path>,
    fetch: Network,
    cache: &Path,
) -> Result<Renderer, String> {
    // A directory that does not exist, which is what a consumer of the published crate
    // has instead of a workspace.
    let no_workspace = temp.path().join("no-workspace/lib");
    acquire_renderer(&Request {
        env_dir,
        workspace_dirs: &[no_workspace.as_path()],
        cache_root: Some(cache),
        crate_version: SAMPLE_VERSION,
        target,
        target_os,
        crate_schema_hash: None,
        crate_renderer_tree: None,
        release_base_url: None,
        frame_phases: false,
        fetch: match fetch {
            Network::Forbidden => None,
            Network::Allowed(fetch) => Some(fetch),
        },
    })
}

/// An unpacked renderer: the directory layout the artifact has inside it.
///
/// The library is a real ELF shared object rather than a few bytes of text, because
/// acquiring a Linux renderer rewrites its dynamic section to name it after where it sits.
/// A placeholder would exercise only the error path for a file that is not an ELF at all.
fn renderer_tree(root: &Path) -> PathBuf {
    renderer_tree_named(root, None)
}

/// The same tree, with a SONAME baked into the library.
fn renderer_tree_named(root: &Path, soname: Option<&str>) -> PathBuf {
    let lib_dir = root.join(renderer_lib_subdir(SAMPLE_TARGET_OS));
    std::fs::create_dir_all(&lib_dir).unwrap();
    std::fs::write(
        lib_dir.join(renderer_lib_file(SAMPLE_TARGET_OS)),
        elf::fixture::shared_object(elf::fixture::Shape {
            soname,
            ..elf::fixture::Shape::default()
        }),
    )
    .unwrap();
    root.to_path_buf()
}

#[derive(Clone, Copy)]
enum Checksum {
    Correct,
    /// All zeroes: a digest that is the right shape and the wrong value, which is what a
    /// truncated download looks like from here.
    Wrong,
}

/// A tarball in the download directory, where a build with no network looks.
fn stage_artifact(temp: &TempDir, checksum: Checksum) -> PathBuf {
    let staging = temp.path().join("staging");
    renderer_tree(&staging);
    pack(
        &staging,
        &download_dir(&temp.path().join("cache")),
        checksum,
        SAMPLE_TARGET,
    )
}

/// The same tarball somewhere the build script will not find on its own, for the test
/// that hands it over through a stubbed download.
fn build_artifact(dir: &Path, checksum: Checksum) -> PathBuf {
    let staging = dir.join("staging");
    renderer_tree(&staging);
    pack(&staging, dir, checksum, SAMPLE_TARGET)
}

fn pack(staging: &Path, into: &Path, checksum: Checksum, target: &str) -> PathBuf {
    std::fs::create_dir_all(into).unwrap();
    let tarball = into.join(artifact_file_name(SAMPLE_VERSION, target));
    let status = std::process::Command::new("tar")
        .arg("-czf")
        .arg(&tarball)
        .arg("-C")
        .arg(staging)
        .arg(".")
        .status()
        .expect("tar is on PATH: the build script needs it too");
    assert!(status.success(), "packing the fixture failed: {status}");

    let digest = match checksum {
        Checksum::Correct => sha256_file(&tarball).unwrap(),
        Checksum::Wrong => "0".repeat(64),
    };
    std::fs::write(
        sibling_checksum(&tarball),
        format!("{digest}  {}\n", artifact_file_name(SAMPLE_VERSION, target)),
    )
    .unwrap();
    tarball
}

/// A real Mach-O library carrying the install name it is given, which is the only kind of
/// file the naming step will accept.
#[cfg(target_os = "macos")]
fn macos_renderer(lib_dir: &Path, install_name: &str) -> PathBuf {
    std::fs::create_dir_all(lib_dir).unwrap();
    let source = lib_dir.join("renderer.c");
    std::fs::write(
        &source,
        "int compose_rust_renderer_run(void) { return 0; }\n",
    )
    .unwrap();
    let library = lib_dir.join(renderer_lib_file("macos"));
    let built = std::process::Command::new("cc")
        // The renderer's own image is linked with room to grow its load commands, which
        // is what lets its install name be replaced with a longer one. A fixture linked
        // without that padding is rejected, correctly, so it asks for the same padding.
        .args([
            "-dynamiclib",
            "-Wl,-headerpad_max_install_names",
            "-install_name",
            install_name,
        ])
        .arg("-o")
        .arg(&library)
        .arg(&source)
        .status()
        .expect("cc comes with the tools the Rust linker already needs");
    assert!(built.success(), "building the fixture library failed");
    std::fs::remove_file(&source).unwrap();
    library
}

/// The name a Mach-O library answers to.
#[cfg(target_os = "macos")]
fn install_name(library: &Path) -> String {
    let printed = std::process::Command::new("otool")
        .arg("-D")
        .arg(library)
        .output()
        .expect("otool comes with the same tools");
    String::from_utf8_lossy(&printed.stdout)
        .lines()
        .nth(1)
        .unwrap_or_default()
        .trim()
        .to_string()
}

/// Take the write bit off, so that a step which was supposed to do nothing fails loudly
/// if it writes after all.
#[cfg(unix)]
fn read_only(path: &Path) {
    use std::os::unix::fs::PermissionsExt;
    let mut permissions = std::fs::metadata(path).unwrap().permissions();
    permissions.set_mode(0o444);
    std::fs::set_permissions(path, permissions).unwrap();
}

/// A throwaway directory. Small enough not to be worth a dependency, and a dependency in
/// this crate's dev tree would be one more thing a consumer's `cargo test` has to build.
struct TempDir(PathBuf);

impl TempDir {
    fn new(label: &str) -> Self {
        use std::sync::atomic::{AtomicU32, Ordering};
        static COUNTER: AtomicU32 = AtomicU32::new(0);
        let path = std::env::temp_dir().join(format!(
            "compose-rust-{label}-{}-{}",
            std::process::id(),
            COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        let _ = std::fs::remove_dir_all(&path);
        std::fs::create_dir_all(&path).unwrap();
        Self(path)
    }

    fn path(&self) -> &Path {
        &self.0
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

/// Who resolves the renderer's symbols, per target.
///
/// The Android answer is the one this exists for. It used to fall in with iOS, because
/// the rule was written as "desktop or not", and the Host declared the desktop renderer's
/// C symbols for it. iOS really does have them by the time anything runs; Android's
/// renderer is Kotlin in ART and has no native symbol of that name, so the library could
/// not be opened at all and the application died in `onCreate` on every launch.
#[test]
fn pr5_android_does_not_declare_the_desktop_renderers_symbols() {
    use renderer_dir::{RendererLinkage, renderer_linkage};

    assert_eq!(
        renderer_linkage("android", "unix", false),
        RendererLinkage::Installed,
        "Android installs its entry points from JNI_OnLoad, so declaring them here \
         leaves a symbol the loader cannot find and the process dies before it starts"
    );
    assert_eq!(
        renderer_linkage("ios", "unix", false),
        RendererLinkage::Provided,
        "iOS links the XCFramework through Xcode, so the symbols are real by the time \
         anything runs"
    );
    for desktop in ["macos", "windows", "linux"] {
        assert_eq!(
            renderer_linkage(desktop, "unix", false),
            RendererLinkage::Linked,
            "{desktop} links the shared library through Cargo"
        );
    }
    assert_eq!(
        renderer_linkage("unknown", "wasm", false),
        RendererLinkage::Installed,
        "a browser resolves nothing at load time, so the generated web shims install the \
         entry points before anything can ask for a frame"
    );
    assert_eq!(
        renderer_linkage("macos", "unix", true),
        RendererLinkage::None,
        "a mock build draws nothing, so there is nothing to link"
    );
}

/// The Kotlin that travels is the renderer and nothing else.
///
/// No Activity and no manifest. Both are the application's, and its own tooling writes
/// them: the Activity is generated per application because the package and the library
/// name come from that application's build. A copy of this repository's own Activity
/// travelling with the renderer would put a second one into someone else's project and
/// declare a launcher twice, and holding one here is how this repository came to ship
/// sample APKs built by a route no user takes.
#[test]
fn pr5_no_application_of_ours_travels_with_the_renderer() {
    let staged = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("android-kotlin");
    assert!(
        staged.is_dir(),
        "the crate carries no Android Kotlin at {}, so an Android application has no \
         interpreter to compile",
        staged.display()
    );
    for unwanted in ["MainActivity.kt", "AndroidManifest.xml"] {
        assert!(
            !staged.join(unwanted).exists(),
            "{unwanted} is in the tree that travels to an application, and it belongs to \
             whichever application is being built rather than to the renderer"
        );
    }
    assert!(
        staged.join("shared").join("NodeTable.kt").is_file(),
        "the interpreter is missing from the staged tree, so what travels is not the \
         renderer"
    );
}

/// An APK comes out of the Dioxus CLI with nothing written about this crate.
///
/// The CLI exports where a generated Activity goes and which package it belongs to. Those
/// two values are all this crate needs to put its Kotlin into the application's own build,
/// and reading them is the difference between "add a dependency" and "add a dependency and
/// then export two variables nobody told you about".
#[test]
fn pr5_an_android_build_finds_the_gradle_source_root_from_the_cli() {
    let (root, package) = renderer_dir::android_gradle_kotlin(
        None,
        None,
        Some("/tmp/app/app/src/main/kotlin/dev/dioxus/main"),
        Some("dev.dioxus.main"),
    )
    .expect("the CLI said where its Kotlin goes");
    assert_eq!(
        root,
        std::path::Path::new("/tmp/app/app/src/main/kotlin"),
        "the CLI names the directory of one package and this crate fills a dozen, so the \
         source root is what it unpacks into"
    );
    assert_eq!(package.as_deref(), Some("dev.dioxus.main"));
}

/// Driving the build by hand wins over what the CLI said.
#[test]
fn pr5_an_android_build_prefers_the_directory_it_was_given() {
    let (root, package) = renderer_dir::android_gradle_kotlin(
        Some("/elsewhere/kotlin"),
        Some("com.example.app"),
        Some("/tmp/app/app/src/main/kotlin/dev/dioxus/main"),
        Some("dev.dioxus.main"),
    )
    .expect("a directory was named");
    assert_eq!(root, std::path::Path::new("/elsewhere/kotlin"));
    assert_eq!(package.as_deref(), Some("com.example.app"));
}

/// An ordinary `cargo build` of the crate on its own unpacks nothing.
#[test]
fn pr5_a_build_outside_an_android_project_unpacks_nothing() {
    assert!(
        renderer_dir::android_gradle_kotlin(None, None, None, None).is_none(),
        "there is no Gradle project here, and inventing a directory to write Kotlin into \
         would put it somewhere nobody asked for"
    );
}

/// Compose reaches the generated build file, both halves of it.
///
/// The staged Android Kotlin reads a trackpad's pan as `PointerEventType.PanStart` and
/// `PanMove`, which androidx Compose UI has only from 1.11. Pinned any lower, every
/// Android application fails to compile in the renderer's own files.
#[test]
fn fr46_android_compose_has_the_pan_events_the_renderer_reads() {
    let shared = Path::new(env!("CARGO_MANIFEST_DIR")).join("android-kotlin/shared");
    let reads_pan = std::fs::read_dir(&shared)
        .expect("the staged Android Kotlin is checked in")
        .filter_map(|entry| std::fs::read_to_string(entry.ok()?.path()).ok())
        .any(|text| text.contains("PointerEventType.PanMove"));
    assert!(
        reads_pan,
        "nothing in {} reads PanMove any more",
        shared.display()
    );
    for library in [
        "androidx.compose.ui:ui:",
        "androidx.compose.foundation:foundation:",
    ] {
        let coordinate = renderer_dir::ANDROID_COMPOSE_DEPENDENCIES
            .iter()
            .find(|c| c.starts_with(library))
            .unwrap_or_else(|| panic!("{library} is not pinned"));
        let mut parts = coordinate[library.len()..]
            .split('.')
            .map(|p| p.parse::<u32>());
        let (major, minor) = (parts.next(), parts.next());
        assert!(
            matches!((major, minor), (Some(Ok(m)), Some(Ok(n))) if (m, n) >= (1, 11)),
            "{coordinate} has no PointerEventType.PanMove; the renderer needs 1.11 or later"
        );
    }
}

/// The compiler plugin and the libraries are two separate edits to two different blocks,
/// and an application with only one of them fails to compile with an error that names
/// neither.
#[test]
fn pr5_compose_is_added_to_a_generated_gradle_project() {
    let module = "plugins {\n    id(\"com.android.application\")\n}\n\n\
                  android {\n    compileSdk = 34\n}\n\n\
                  dependencies {\n    implementation(\"androidx.webkit:webkit:1.13.0\")\n}\n";
    let root = "buildscript {\n    dependencies {\n        \
                classpath(\"com.android.tools.build:gradle:8.7.0\")\n        \
                classpath(\"org.jetbrains.kotlin:kotlin-gradle-plugin:2.0.20\")\n    }\n}\n";
    let (module_text, root_text) =
        renderer_dir::with_compose(module, root).expect("there was something to add");
    assert!(
        module_text.contains("id(\"org.jetbrains.kotlin.plugin.compose\")"),
        "Kotlin 2.0 compiles no @Composable without this plugin:\n{module_text}"
    );
    for coordinate in renderer_dir::ANDROID_COMPOSE_DEPENDENCIES {
        assert!(
            module_text.contains(coordinate),
            "{coordinate} is missing, so the renderer's own Kotlin has nothing to \
             compile against:\n{module_text}"
        );
    }
    assert!(
        module_text.contains("compileSdk = 35"),
        "Compose 1.11 refuses a module compiled against SDK 34:\n{module_text}"
    );
    let root_text = root_text.expect("the plugin's jar has to reach the build's classpath");
    assert!(
        root_text.contains("compose-compiler-gradle-plugin:2.0.20"),
        "the version has to follow the one the project already pinned for Kotlin, \
         because the two are released together:\n{root_text}"
    );
    // Running twice is one build, so a project that already has all of it is left alone.
    assert!(
        renderer_dir::with_compose(&module_text, &root_text).is_none(),
        "a second pass found something to change, so every build would rewrite the file \
         and Gradle would configure again for nothing"
    );
}

/// A sample that asked for the platform's design says so on the wire.
#[test]
fn fr14_an_adaptive_sample_sends_an_adaptive_theme() {
    let theme = compose_rust::demo_theme();
    assert!(
        theme.adaptive,
        "the theme a sample launches with is fixed to {:?}, so it draws the same design \
         on every platform",
        theme.design_system
    );
}

/// On Windows the renderer has to sit beside whatever is about to run.
///
/// A DLL is found on the loader's search path and nowhere else, and the directory the
/// executable is in is on it. Telling the person building to put a directory on PATH
/// instead made adding this crate two steps rather than one, and it broke something that
/// has nothing to do with drawing: the code generator in this package links the renderer
/// only because it shares a package with it, and it died on startup before generating a
/// line.
///
/// Cargo does not tell a build script where binaries land. OUT_DIR does, three levels up,
/// and this is the arithmetic that says so.
#[test]
fn nfr11_the_profile_directory_is_three_levels_above_out_dir() {
    let out_dir = std::path::Path::new("/w/target/release/build/compose-rust-1a2b3c/out");
    let profile = out_dir
        .parent()
        .and_then(std::path::Path::parent)
        .and_then(std::path::Path::parent)
        .expect("a build directory has three levels above its out directory");
    assert_eq!(
        profile,
        std::path::Path::new("/w/target/release"),
        "binaries land in the profile directory, and anything else puts the renderer \
         somewhere no loader looks"
    );
    // Examples and tests land beside it rather than in it, so both are written to as well.
    assert_eq!(
        profile.join("examples"),
        std::path::Path::new("/w/target/release/examples")
    );
    assert_eq!(
        profile.join("deps"),
        std::path::Path::new("/w/target/release/deps")
    );
}

/// A window wears the picture the application registered.
///
/// Every window this project opened wore the toolkit's own icon, which on Windows is a
/// Java coffee cup and is visible in the list Task Manager draws under a process. An id
/// rather than a path or a name: a path is a fact about the machine the application was
/// built on, and a name asks the toolkit to find something it may not have.
#[test]
fn fr19_3_a_window_carries_the_icon_it_was_given() {
    use compose_rust::protocol::{BatchEncoder, Mutation};
    let window = compose_rust::schema::Window::new().with_icon(7);
    assert_eq!(window.icon, 7);
    assert_eq!(
        compose_rust::schema::Window::new().icon,
        0,
        "an application that said nothing keeps the toolkit's icon, and zero is how it \
         says nothing"
    );

    let mut encoder = BatchEncoder::with_capacity(64, 64, 4);
    encoder
        .encode(&Mutation::SetWindow(window))
        .expect("the record encodes");
    let bytes = encoder.finish().expect("the batch finishes");
    let decoded = compose_rust::protocol::decode_batch(bytes).expect("the batch decodes");
    let Some(Mutation::SetWindow(round_tripped)) = decoded.first() else {
        panic!("the batch holds something other than the window: {decoded:?}");
    };
    assert_eq!(
        round_tripped.icon, 7,
        "the id did not survive the boundary, so the renderer has nothing to dress the \
         window with"
    );
}

/// A window says what the application called it.
///
/// Every window this ever opened was listed on the desktop as "ComposeRust", which is
/// the library's name and no application's. Windows Task Manager shows one row per
/// top-level window under the process, labelled with its title, so the row under
/// sample-todo.exe read the toolkit's default name.
#[test]
fn fr19_3_a_window_carries_the_title_it_was_given() {
    use compose_rust::protocol::{BatchEncoder, Mutation};
    let window = compose_rust::schema::Window::new().with_title("Todo");
    assert_eq!(window.title, "Todo");

    let mut encoder = BatchEncoder::with_capacity(64, 64, 4);
    encoder
        .encode(&Mutation::SetWindow(window))
        .expect("the record encodes");
    let bytes = encoder.finish().expect("the batch finishes");
    let decoded = compose_rust::protocol::decode_batch(bytes).expect("the batch decodes");
    let Some(Mutation::SetWindow(round_tripped)) = decoded.first() else {
        panic!("the batch holds something other than the window: {decoded:?}");
    };
    assert_eq!(
        round_tripped.title, "Todo",
        "the title did not survive the boundary, so the renderer has nothing to name the \
         window with"
    );
}

/// A renderer from another schema is caught while there is still a build to stop.
///
/// The handshake at the first boundary call catches it too, and too late to be read
/// correctly: the program builds, starts, opens a window and draws nothing, and the report
/// that comes back is a white window rather than two artifacts that do not match. That is
/// exactly how it was reported.
#[test]
fn nfr10_a_renderer_from_another_schema_is_caught_at_build_time() {
    use renderer_dir::{SchemaAgreement, schema_agreement};

    assert_eq!(
        schema_agreement(Some("0x14b870f8e4c8b976"), Some("0x14b870f8e4c8b976\n")),
        SchemaAgreement::Same,
        "trailing whitespace from a file is not a disagreement"
    );
    assert_eq!(
        schema_agreement(Some("0X14B870F8E4C8B976"), Some("0x14b870f8e4c8b976")),
        SchemaAgreement::Same,
        "the same number written in two cases is the same number"
    );
    assert!(matches!(
        schema_agreement(Some("0x6c56ae4445f42b7f"), Some("0x14b870f8e4c8b976")),
        SchemaAgreement::Different { .. }
    ));

    // A distribution built before the hash was written beside it, or a checkout that has
    // not run codegen. Refusing to build against a renderer that might be perfectly
    // compatible would be worse than the problem being solved.
    for pair in [
        (None, Some("0x14b870f8e4c8b976")),
        (Some("0x14b870f8e4c8b976"), None),
        (Some(""), Some("0x14b870f8e4c8b976")),
    ] {
        assert_eq!(
            schema_agreement(pair.0, pair.1),
            SchemaAgreement::Unknown,
            "a missing answer is not a wrong one"
        );
    }
}

/// The markdown convenience is a Host convenience, and leaves what it does not know.
#[test]
fn fr26_markdown_becomes_runs_and_never_crosses_the_boundary() {
    use compose_rust::spans::TextSpans;

    let (text, spans) = TextSpans::from_markdown("a **bold** and *slanted* word");
    assert_eq!(text, "a bold and slanted word");
    let runs: Vec<_> = spans.spans().collect();
    assert_eq!(runs.len(), 2);
    assert!(runs[0].bold);
    assert!(runs[1].italic);
    assert_eq!(
        &text[runs[0].start as usize..][..runs[0].length as usize],
        "bold"
    );
    assert_eq!(
        &text[runs[1].start as usize..][..runs[1].length as usize],
        "slanted"
    );

    // A marker with nothing closing it is a character the reader typed, not a marker.
    let (kept, none) = TextSpans::from_markdown("2 * 3 = 6");
    assert_eq!(kept, "2 * 3 = 6");
    assert!(none.is_empty());
}

/// A bold run and a link run inside one `Text` encode distinct style records on the wire,
/// and only the link run carries a click handler id.
#[test]
fn fr26_bold_and_link_runs_encode_distinct_styles_and_only_the_link_carries_a_handler() {
    use compose_rust::ComposeHost;
    use compose_rust::protocol::{Mutation, PropertyValue, decode_batch};
    use compose_rust::schema::{ColorRole, Paint, PropertyKind};
    use compose_rust::spans::{
        FLAG_BOLD, FLAG_UNDERLINE, SPAN_FLAGS_AT, SPAN_HANDLER_AT, SPAN_LEN, TextSpan, TextSpans,
    };

    let mut host = ComposeHost::with_content(|| {
        let mut link = TextSpan::new(5, 4)
            .underline()
            .with_color(Paint::Role(ColorRole::Primary));
        link.on_click = Some(7);
        let spans = TextSpans::new([TextSpan::new(0, 4).bold(), link]);
        use compose_rust::ui::Text;
        Text!("bold link", spans = spans);
    });
    let wire = host.rebuild().expect("the batch encodes").to_vec();
    let mutations = decode_batch(&wire).expect("the batch decodes");
    let raw = mutations
        .iter()
        .find_map(|mutation| match mutation {
            Mutation::SetProp {
                property: PropertyKind::Spans,
                value: PropertyValue::Bytes(bytes),
                ..
            } => Some(*bytes),
            _ => None,
        })
        .expect("a Text with spans emits a Spans property");
    assert_eq!(raw.len(), 2 * SPAN_LEN);

    let first = &raw[..SPAN_LEN];
    let second = &raw[SPAN_LEN..];
    assert_ne!(
        first[SPAN_FLAGS_AT..SPAN_HANDLER_AT],
        second[SPAN_FLAGS_AT..SPAN_HANDLER_AT],
        "the bold run and the link run carry different style bytes"
    );
    let first_flags = u16::from_le_bytes([first[SPAN_FLAGS_AT], first[SPAN_FLAGS_AT + 1]]);
    let second_flags = u16::from_le_bytes([second[SPAN_FLAGS_AT], second[SPAN_FLAGS_AT + 1]]);
    assert_eq!(first_flags, FLAG_BOLD);
    assert_eq!(second_flags, FLAG_UNDERLINE);

    let handler_at = |record: &[u8]| {
        u64::from_le_bytes([
            record[SPAN_HANDLER_AT],
            record[SPAN_HANDLER_AT + 1],
            record[SPAN_HANDLER_AT + 2],
            record[SPAN_HANDLER_AT + 3],
            record[SPAN_HANDLER_AT + 4],
            record[SPAN_HANDLER_AT + 5],
            record[SPAN_HANDLER_AT + 6],
            record[SPAN_HANDLER_AT + 7],
        ])
    };
    assert_eq!(handler_at(first), 0, "the bold run carries no handler");
    assert_eq!(handler_at(second), 7, "only the link run carries a handler");
}

/// A `Text` with no spans writes no `Spans` record on initial composition and keeps the
/// plain-text `AppendText` streaming path when its string grows at the end.
#[test]
fn fr26_a_text_with_no_spans_keeps_its_record_size_and_path() {
    use compose_rust::ComposeHost;
    use compose_rust::protocol::{Mutation, PropertyValue, decode_batch};
    use compose_rust::runtime::mutable_state_of;
    use compose_rust::schema::{PropertyKind, WidgetKind};
    use compose_rust::spans::{TextSpan, TextSpans};

    let records_of = |batch: &[u8], kind: PropertyKind| -> usize {
        decode_batch(batch)
            .expect("the batch decodes")
            .into_iter()
            .filter(|mutation| {
                matches!(
                    mutation,
                    Mutation::SetProp { property, .. } if *property == kind
                )
            })
            .count()
    };

    let content = mutable_state_of("hello".to_owned());
    let state = content;
    let mut host = ComposeHost::with_content(move || {
        use compose_rust::ui::Text;
        Text!(state.get());
    });
    let initial = host.rebuild().expect("the initial batch encodes").to_vec();
    let mutations = decode_batch(&initial).expect("the initial batch decodes");
    assert!(
        mutations.contains(&Mutation::Create {
            node_id: 1,
            widget: WidgetKind::Text,
        }),
        "the plain Text creates node 1"
    );
    assert!(
        mutations.contains(&Mutation::SetProp {
            node_id: 1,
            property: PropertyKind::Text,
            value: PropertyValue::String("hello"),
        }),
        "the plain Text sets its Text property"
    );
    assert_eq!(records_of(&initial, PropertyKind::Spans), 0);

    let mut empty_host = ComposeHost::with_content(|| {
        use compose_rust::ui::Text;
        Text!("hello", spans = TextSpans::new(Vec::<TextSpan>::new()));
    });
    let empty_initial = empty_host
        .rebuild()
        .expect("the empty-spans batch encodes")
        .to_vec();
    assert_eq!(records_of(&empty_initial, PropertyKind::Spans), 0);
    assert_eq!(
        empty_initial, initial,
        "an empty spans list adds neither a record nor a byte to the batch"
    );

    content.set("hello world".to_owned());
    let delta = host
        .render_frame(16_666_667)
        .expect("the frame batch encodes")
        .to_vec();
    // 12-byte envelope + 16-byte AppendText + 6-byte payload.
    assert_eq!(delta.len(), 12 + 16 + 6);
    assert_eq!(
        decode_batch(&delta).expect("the frame batch decodes"),
        vec![Mutation::AppendText {
            node_id: 1,
            text: " world",
        }]
    );
}

/// Paths arrive together and come apart again as they were.
#[test]
fn fr27_two_paths_arrive_as_one_event() {
    use compose_rust::FileDrop;

    let drop = FileDrop::new("/tmp/one.txt\0/tmp/two.txt");
    assert_eq!(drop.paths(), ["/tmp/one.txt", "/tmp/two.txt"]);
}

/// A path the platform could not give as text is dropped, and the rest are delivered.
///
/// The requirement asks for this by name. One unreadable file must not lose the other
/// nine and must not end the process.
#[test]
fn fr27_an_unreadable_path_is_dropped_and_the_rest_arrive() {
    use compose_rust::FileDrop;

    let drop = FileDrop::new("/tmp/kept.txt\0\0/tmp/also-kept.txt");
    assert_eq!(drop.paths(), ["/tmp/kept.txt", "/tmp/also-kept.txt"]);
}

/// The same gradient asked for twice is one registration.
#[test]
fn fr23_the_same_brush_is_registered_once() {
    use compose_rust::schema::Color;
    use compose_rust::{Brush, Stop, brush};

    let first = brush(Brush::horizontal(vec![
        Stop::new(0.0, Color::rgb(0x101010)),
        Stop::new(1.0, Color::rgb(0xf0f0f0)),
    ]));
    let again = brush(Brush::horizontal(vec![
        Stop::new(0.0, Color::rgb(0x101010)),
        Stop::new(1.0, Color::rgb(0xf0f0f0)),
    ]));
    assert_eq!(first, again);
}

/// A released brush is no longer a brush, and registering it again is a new one.
#[test]
fn fr23_a_released_brush_gets_a_new_id_when_registered_again() {
    use compose_rust::schema::Color;
    use compose_rust::{Brush, Stop, brush, release_brush};

    let make = || {
        Brush::vertical(vec![
            Stop::new(0.0, Color::rgb(0x202020)),
            Stop::new(1.0, Color::rgb(0xe0e0e0)),
        ])
    };
    let first = brush(make());
    assert!(release_brush(first));
    assert!(!release_brush(first), "already released");
    assert_ne!(brush(make()), first);
}

/// A brush travels as the two words a Paint has, whichever kind it is.
#[test]
fn fr23_a_brush_paint_survives_the_wire() {
    use compose_rust::schema::{ColorRole, Paint};

    for paint in [
        Paint::Asset(1),
        Paint::Asset(4_000_000),
        Paint::Role(ColorRole::Primary),
    ] {
        assert_eq!(Paint::from_bits(paint.to_bits()), Some(paint));
    }
}

/// Android 13 shows a notification only for an application that declares the permission,
/// and the renderer has no manifest of its own to merge, so the build declares it in the
/// application's, once.
#[test]
fn fr36_the_android_manifest_declares_the_notification_permission_once() {
    let manifest = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\">\n    <application />\n</manifest>\n";
    let declared = renderer_dir::with_notification_permission(manifest).unwrap();
    assert!(
        declared
            .contains("<uses-permission android:name=\"android.permission.POST_NOTIFICATIONS\" />")
    );
    let manifest_at = declared.find("<manifest").unwrap();
    let permission_at = declared.find("<uses-permission").unwrap();
    let application_at = declared.find("<application").unwrap();
    assert!(manifest_at < permission_at && permission_at < application_at);
    assert_eq!(renderer_dir::with_notification_permission(&declared), None);
    assert_eq!(
        renderer_dir::with_notification_permission("<application />"),
        None
    );
}

/// The generated Activity installs the notification centre before it asks for the Host and
/// hands it every intent, which is how a press that started the process becomes the Host's
/// first event.
#[test]
fn fr36_the_generated_activity_hands_notification_presses_to_the_renderer() {
    let build = include_str!("../build.rs");
    let install = build.find("AndroidNotifications.install(this)").unwrap();
    let handle = build.find("AndroidNotifications.handle(intent)").unwrap();
    let host = build.find("val host = ComposeRustRuntime.host()").unwrap();
    assert!(install < handle && handle < host);
    assert!(build.contains("override fun onNewIntent(intent: Intent)"));
    assert!(build.contains("RequestPermission()"));
}

/// The dx template's Activity, as it reaches this build: no keyboard setting at all.
const DX_MANIFEST: &str = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\">\n    <application android:label=\"@string/app_name\">\n        <activity\n            android:configChanges=\"orientation|keyboardHidden|screenSize\"\n            android:exported=\"true\"\n            android:name=\"dev.dioxus.main.MainActivity\">\n            <intent-filter>\n                <action android:name=\"android.intent.action.MAIN\" />\n            </intent-filter>\n        </activity>\n    </application>\n</manifest>\n";

/// The web screen's Activity goes into the application's manifest with the `webview` feature, in
/// a process of its own and closed to other applications.
#[test]
fn fr92_android_web_screen_activity_is_declared_in_its_own_process() {
    let declared = renderer_dir::with_web_screen_activity(DX_MANIFEST, true).unwrap();
    let name = "android:name=\"dev.darkpyonix.composerust.ui.platform.WebScreenActivity\"";
    let at = declared.find(name).expect("the Activity is declared");
    let open = declared[..at].rfind("<activity").unwrap();
    let tag = &declared[open..at + declared[at..].find("/>").unwrap()];
    assert!(tag.contains("android:process=\":web\""));
    assert!(tag.contains("android:exported=\"false\""));
    assert!(at < declared.find("</application>").unwrap());
    assert!(
        declared.find("MainActivity").unwrap() < open,
        "the application's own Activity stays the first"
    );
    assert_eq!(
        renderer_dir::with_web_screen_activity(&declared, true),
        None,
        "a second build changes nothing"
    );
    assert!(
        declared.contains(WEB_SCREEN_SERVICE),
        "the service the screen holds the application's process with"
    );
    assert_eq!(
        renderer_dir::with_web_screen_activity("<manifest />", true),
        None
    );
}

/// A checkout on Windows may end its lines with CR LF; what is compared here is the text.
fn lf(checked_in: &str) -> String {
    checked_in.replace("\r\n", "\n")
}

/// Without a process of its own, so it runs in the application's.
const WEB_SCREEN_SERVICE: &str = "<service
            android:name=\"dev.darkpyonix.composerust.ui.platform.WebScreenOpenerService\"
            android:exported=\"false\" />";

/// The device test declares the Activity itself, having no build script, so what it runs has to
/// be what an application gets.
#[test]
fn fr92_the_device_test_declares_the_web_screen_as_an_application_does() {
    let declared = renderer_dir::with_web_screen_activity(DX_MANIFEST, true).unwrap();
    let activity = |manifest: &str| {
        let at = manifest.find("platform.WebScreenActivity").unwrap();
        let open = manifest[..at].rfind("<activity").unwrap();
        let end = at + manifest[at..].find("/>").unwrap();
        manifest[open..end].to_owned()
    };
    let probe = lf(include_str!(
        "../../renderer/android/webview/probe/src/AndroidManifest.xml"
    ));
    assert_eq!(activity(&probe), activity(&declared));
    assert!(probe.contains(WEB_SCREEN_SERVICE));
}

/// Without the feature there is no way to ask for a web screen and no Activity to show one,
/// also in a project the build before had the feature on for.
#[test]
fn fr92_android_web_screen_absent_without_the_feature() {
    assert_eq!(
        renderer_dir::with_web_screen_activity(DX_MANIFEST, false),
        None
    );
    let declared = renderer_dir::with_web_screen_activity(DX_MANIFEST, true).unwrap();
    assert_eq!(
        renderer_dir::with_web_screen_activity(&declared, false).as_deref(),
        Some(DX_MANIFEST)
    );
    let library = lf(include_str!("../src/lib.rs"));
    assert!(library.contains(
        "#[cfg(all(target_os = \"android\", feature = \"webview\"))]\npub mod android {"
    ));
    assert!(
        !std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("android-kotlin/bridge/WebScreenActivity.kt")
            .exists(),
        "the Activity travels with the web content, not with every application"
    );
    let build = include_str!("../build.rs");
    assert!(build.contains("place_android_web_screen(&destination);"));
}

/// Android refuses plain HTTP unless the application's rules allow it, and a web screen takes
/// this device under each of its names.
#[test]
fn fr92_android_web_screen_reaches_this_device_over_plain_http() {
    let rules = "<network-security-config>\n    <domain-config cleartextTrafficPermitted=\"true\">\n        <domain includeSubdomains=\"true\">127.0.0.1</domain>\n    </domain-config>\n</network-security-config>\n";
    let open = renderer_dir::with_loopback_cleartext(rules, true).unwrap();
    for host in ["127.0.0.1", "localhost", "[::1]"] {
        assert!(open.contains(&format!(">{host}</domain>")), "{host}");
    }
    assert_eq!(open.matches("<domain-config").count(), 1);
    assert_eq!(renderer_dir::with_loopback_cleartext(&open, true), None);
    assert_eq!(
        renderer_dir::with_loopback_cleartext(&open, false).as_deref(),
        Some(rules)
    );
    let own = "<network-security-config><base-config cleartextTrafficPermitted=\"true\" /></network-security-config>";
    assert_eq!(
        renderer_dir::with_loopback_cleartext(own, true),
        None,
        "an application's own rules are its own"
    );
}

/// The window resizes for the keyboard instead of panning. A pan slides the whole window
/// up by the keyboard's height, which took the top bar off the screen and left whatever was
/// below the field under the keyboard; with `adjustResize` the renderer is told how much
/// the keyboard covers and stops the page above it.
#[test]
fn fr19_the_android_activity_resizes_for_the_keyboard() {
    let resized = renderer_dir::with_keyboard_resize(DX_MANIFEST).unwrap();
    let activity_at = resized.find("<activity").unwrap();
    let close_at = activity_at + resized[activity_at..].find('>').unwrap();
    let mode_at = resized
        .find("android:windowSoftInputMode=\"adjustResize\"")
        .expect("the Activity says nothing about the keyboard, so Android pans the window");
    assert!(
        activity_at < mode_at && mode_at < close_at,
        "the setting is on the Activity's own tag, not somewhere Android does not read it"
    );
    assert_eq!(
        resized.matches("windowSoftInputMode").count(),
        1,
        "said once"
    );
    // The rest of the manifest is untouched.
    assert_eq!(
        resized.replace(
            "\n            android:windowSoftInputMode=\"adjustResize\"",
            ""
        ),
        DX_MANIFEST
    );
    // A second build changes nothing.
    assert_eq!(renderer_dir::with_keyboard_resize(&resized), None);
}

/// A window torn off a multi-window application is launched by the system, and Android 16
/// launches it only for an Activity that declares it may run as several instances. The
/// declaration goes on the generated Activity, inside its tag, once.
#[test]
fn fr53_the_android_activity_declares_multi_instance_when_opted_in() {
    let property = "<property android:name=\"android.window.PROPERTY_SUPPORTS_MULTI_INSTANCE_SYSTEM_UI\" android:value=\"true\" />";
    let declared = renderer_dir::with_multi_instance(DX_MANIFEST).unwrap();
    let activity_at = declared.find("<activity").unwrap();
    let open_end = activity_at + declared[activity_at..].find('>').unwrap();
    let property_at = declared
        .find(property)
        .expect("the system refuses to start a torn-off window without the property");
    let close_at = declared.find("</activity>").unwrap();
    assert!(
        open_end < property_at && property_at < close_at,
        "the property is a child of the Activity, which is where the system UI reads it"
    );
    assert_eq!(declared.matches("MULTI_INSTANCE").count(), 1, "said once");
    // The rest of the manifest is untouched.
    assert_eq!(
        declared.replace(&format!("\n            {property}"), ""),
        DX_MANIFEST
    );
    // A second build changes nothing, and neither does a value the application wrote.
    assert_eq!(renderer_dir::with_multi_instance(&declared), None);
    assert_eq!(
        renderer_dir::with_multi_instance(&declared.replace("\"true\"", "\"false\"")),
        None
    );
    assert_eq!(
        renderer_dir::with_multi_instance("<manifest><application /></manifest>"),
        None,
        "a manifest with no Activity has nothing to declare it on"
    );
    // An Activity with no body gets one.
    let bare = "<manifest><application><activity android:name=\"b\" /></application></manifest>";
    let declared = renderer_dir::with_multi_instance(bare).unwrap();
    assert!(declared.contains(&format!(
        "<activity android:name=\"b\">\n            {property}\n        </activity></application>"
    )));
}

/// The declaration is an opt-in. A one-window application that declared it could be
/// started a second time by the system, as a second copy of the whole application, so the
/// build adds it only under the `android-multi-instance` feature.
#[test]
fn fr53_the_android_multi_instance_property_is_opt_in() {
    let build = include_str!("../build.rs");
    let feature = build
        .find("CARGO_FEATURE_ANDROID_MULTI_INSTANCE")
        .expect("the build reads the feature");
    let guarded = build[feature..]
        .find("if multi_instance {")
        .map(|at| feature + at)
        .unwrap();
    let call = build.find("renderer_dir::with_multi_instance(").unwrap();
    assert!(
        guarded < call,
        "the property is written only when the feature is on"
    );
    assert_eq!(
        build.matches("renderer_dir::with_multi_instance(").count(),
        1
    );
    let manifest = include_str!("../Cargo.toml");
    assert!(manifest.contains("\nandroid-multi-instance = []"));
    let default = manifest
        .lines()
        .find(|line| line.starts_with("default = "))
        .unwrap();
    assert!(
        !default.contains("android-multi-instance"),
        "a one-window application does not declare it"
    );
}

/// A pan that was asked for is replaced, because it is what moves the bars off the screen;
/// whether the keyboard opens on start is a separate part of the same value and is kept.
#[test]
fn fr19_an_existing_pan_becomes_a_resize_and_keeps_its_state() {
    let panned = DX_MANIFEST.replace(
        "android:exported=\"true\"",
        "android:exported=\"true\"\n            android:windowSoftInputMode=\"stateHidden|adjustPan\"",
    );
    let resized = renderer_dir::with_keyboard_resize(&panned).unwrap();
    assert!(resized.contains("android:windowSoftInputMode=\"stateHidden|adjustResize\""));
    assert!(!resized.contains("adjustPan"));
    assert_eq!(renderer_dir::with_keyboard_resize(&resized), None);

    let already = DX_MANIFEST.replace(
        "android:exported=\"true\"",
        "android:exported=\"true\"\n            android:windowSoftInputMode=\"adjustResize\"",
    );
    assert_eq!(renderer_dir::with_keyboard_resize(&already), None);
    assert_eq!(
        renderer_dir::with_keyboard_resize("<manifest><application /></manifest>"),
        None,
        "a manifest with no Activity has nothing to say it on"
    );
    // `<activity-alias` is not an Activity of its own.
    let alias_first = "<manifest><application><activity-alias android:name=\"a\" /><activity android:name=\"b\" /></application></manifest>";
    let resized = renderer_dir::with_keyboard_resize(alias_first).unwrap();
    assert!(resized.contains(
        "<activity\n            android:windowSoftInputMode=\"adjustResize\" android:name=\"b\""
    ));
}

/// The build applies it to the application's manifest along with the notification
/// permission, and the renderer's own window setting says the same for an application
/// that brings its own Activity.
#[test]
fn fr19_the_build_applies_the_keyboard_resize_to_the_manifest() {
    let build = include_str!("../build.rs");
    assert!(build.contains("renderer_dir::with_keyboard_resize("));
    let chrome = include_str!("../android-kotlin/bridge/AndroidSystemChrome.kt");
    assert!(
        chrome.contains("SOFT_INPUT_ADJUST_RESIZE"),
        "an application with its own Activity and manifest still gets a window that resizes"
    );
}

// -------------------------------------------------------------------------------------
// Finding the renderer by schema hash
// -------------------------------------------------------------------------------------

use renderer_dir::{
    RELEASE_BASE_URL, RENDERER_URL_ENV, SCHEMA_RELEASE_TAG, lookup_plan, release_base_url,
    schema_artifact_file_name, schema_artifact_url, schema_cached_renderer_dir,
    schema_hash_in_file_names, schema_hash_in_messages, version_artifact_url,
};
use std::cell::RefCell;

/// The schema the crate under test was generated from.
const CRATE_HASH: &str = "0x62b9a55ed371acad";
/// The schema the release for [`SAMPLE_VERSION`] was built from, when it is not the crate's.
const RELEASED_HASH: &str = "0x284215b3caced78f";
/// A third schema, for a renderer that matches neither.
const THIRD_HASH: &str = "0x2106ffd038ad189b";
/// The `renderer/` tree the crate under test was published with.
const CRATE_TREE: &str = "0123456789abcdef0123456789abcdef01234567";
/// Another tree with the same schema: the renderer before or after a fix that kept it.
const OTHER_TREE: &str = "fedcba9876543210fedcba9876543210fedcba98";

/// The name a renderer published for a schema and a `renderer/` tree carries, from any
/// spelling of the hash and the tree.
#[test]
fn nfr16_schema_artifact_name_from_hash() {
    let expected =
        "compose-rust-renderer-schema-62b9a55ed371acad-0123456789ab-macos-aarch64.tar.gz";
    for spelling in [
        "0x62b9a55ed371acad",
        "62b9a55ed371acad",
        "0X62B9A55ED371ACAD",
        "62B9A55ED371ACAD",
        "0x62b9a55ed371acad\n",
    ] {
        assert_eq!(
            schema_artifact_file_name(spelling, CRATE_TREE, "macos-aarch64"),
            expected,
            "{spelling:?} is the same hash and has to name the same file"
        );
    }
    assert_eq!(
        schema_artifact_file_name(
            CRATE_HASH,
            &CRATE_TREE.to_ascii_uppercase(),
            "macos-aarch64"
        ),
        expected,
        "any spelling of the tree is the same tree"
    );
    assert_ne!(
        schema_artifact_file_name(CRATE_HASH, OTHER_TREE, "macos-aarch64"),
        expected,
        "two renderers of one schema never share a name"
    );
    assert_eq!(SCHEMA_RELEASE_TAG, "renderer-dev");
    assert_eq!(
        schema_artifact_url(RELEASE_BASE_URL, expected),
        format!(
            "https://github.com/DarkPyonix/compose-rust/releases/download/renderer-dev/{expected}"
        )
    );
}

/// The release for the crate version is asked first, and the renderer published for the
/// crate's schema only when that release was built from another schema. A renderer
/// directory that is set means neither is asked for anything.
#[test]
fn nfr16_fallback_order() {
    let version_artifact = artifact_file_name(SAMPLE_VERSION, SAMPLE_TARGET);
    let schema_artifact = schema_artifact_file_name(CRATE_HASH, CRATE_TREE, SAMPLE_TARGET);
    let version_url = version_artifact_url(RELEASE_BASE_URL, SAMPLE_VERSION, &version_artifact);
    let schema_url = schema_artifact_url(RELEASE_BASE_URL, &schema_artifact);

    // The release for this version was built from this crate's schema: it is used, and the
    // schema release is not asked for anything.
    {
        let temp = TempDir::new("schema-order-version");
        let release = temp.path().join("release");
        let server = Server::new(vec![
            (
                version_url.clone(),
                schema_fixture(&release, &version_artifact, Some(CRATE_HASH)),
            ),
            (
                schema_url.clone(),
                schema_fixture(&release, &schema_artifact, Some(CRATE_HASH)),
            ),
        ]);
        let fetch = |url: &str, destination: &Path| server.fetch(url, destination);
        let renderer = acquire_with_schema(&temp, None, CRATE_HASH, None, Some(&fetch))
            .expect("the release for this version matches");
        assert_eq!(renderer.source, RendererSource::Download);
        assert!(!renderer.schema_release);
        assert_eq!(
            server.asked(),
            vec![version_url.clone(), format!("{version_url}.sha256")],
            "a matching version release costs no further request"
        );
        assert!(renderer.lib_dir.starts_with(schema_cached_renderer_dir(
            &temp.path().join("cache"),
            CRATE_HASH,
            CRATE_TREE,
            SAMPLE_TARGET
        )));
    }

    // The release was built from another schema: the renderer published for this one is
    // asked for next, and is the one linked.
    {
        let temp = TempDir::new("schema-order-schema");
        let release = temp.path().join("release");
        let server = Server::new(vec![
            (
                version_url.clone(),
                schema_fixture(&release, &version_artifact, Some(RELEASED_HASH)),
            ),
            (
                schema_url.clone(),
                schema_fixture(&release, &schema_artifact, Some(CRATE_HASH)),
            ),
        ]);
        let fetch = |url: &str, destination: &Path| server.fetch(url, destination);
        let renderer = acquire_with_schema(&temp, None, CRATE_HASH, None, Some(&fetch))
            .expect("the renderer published for this schema matches");
        assert_eq!(renderer.source, RendererSource::Download);
        assert!(renderer.schema_release);
        assert_eq!(
            server.asked(),
            vec![
                version_url.clone(),
                format!("{version_url}.sha256"),
                schema_url.clone(),
                format!("{schema_url}.sha256"),
            ]
        );
        let cache = temp.path().join("cache");
        assert!(renderer.lib_dir.starts_with(schema_cached_renderer_dir(
            &cache,
            CRATE_HASH,
            CRATE_TREE,
            SAMPLE_TARGET
        )));
        // The release's renderer is still right for its own schema, and kept under it.
        assert!(
            schema_cached_renderer_dir(&cache, RELEASED_HASH, CRATE_TREE, SAMPLE_TARGET).is_dir(),
            "the release's renderer was thrown away rather than kept under its schema"
        );

        // And the next build is a cache hit that asks for nothing.
        let again = acquire_with_schema(&temp, None, CRATE_HASH, None, None).expect("now cached");
        assert_eq!(again.source, RendererSource::Cache);
        assert_eq!(again.lib_dir, renderer.lib_dir);
    }

    // The variable is set: nothing is asked for at all.
    {
        let temp = TempDir::new("schema-order-env");
        let release = temp.path().join("release");
        let server = Server::new(vec![
            (
                version_url.clone(),
                schema_fixture(&release, &version_artifact, Some(RELEASED_HASH)),
            ),
            (
                schema_url.clone(),
                schema_fixture(&release, &schema_artifact, Some(CRATE_HASH)),
            ),
        ]);
        let fetch = |url: &str, destination: &Path| server.fetch(url, destination);
        let pointed_at = hashed_tree(&temp.path().join("vendored"), Some(CRATE_HASH));
        let renderer =
            acquire_with_schema(&temp, Some(&pointed_at), CRATE_HASH, None, Some(&fetch))
                .expect("the variable is set");
        assert_eq!(renderer.source, RendererSource::Environment);
        assert!(server.asked().is_empty(), "asked for {:?}", server.asked());
    }
}

/// Two builds of one crate version with different schemas, and two with one schema and
/// different `renderer/` trees, use different cache entries, and neither reads the other's
/// as a hit. One schema and tree shared by two versions is one entry.
#[test]
fn nfr16_cache_key_is_schema_hash_and_renderer_tree() {
    let root = Path::new("/cache");
    let for_crate = schema_cached_renderer_dir(root, CRATE_HASH, CRATE_TREE, SAMPLE_TARGET);
    assert_eq!(
        for_crate,
        Path::new("/cache/renderer/schema-62b9a55ed371acad-0123456789ab/linux-x64")
    );
    assert_ne!(
        for_crate,
        schema_cached_renderer_dir(root, CRATE_HASH, OTHER_TREE, SAMPLE_TARGET),
        "the renderer before a fix that kept the schema is not the one after it"
    );
    assert_ne!(
        for_crate,
        schema_cached_renderer_dir(root, RELEASED_HASH, CRATE_TREE, SAMPLE_TARGET)
    );
    assert_ne!(
        for_crate,
        schema_cached_renderer_dir(root, CRATE_HASH, CRATE_TREE, "linux-arm64")
    );
    assert_eq!(
        lookup_plan(
            RELEASE_BASE_URL,
            root,
            "0.1.0",
            CRATE_HASH,
            CRATE_TREE,
            SAMPLE_TARGET
        )
        .cache_dir,
        lookup_plan(
            RELEASE_BASE_URL,
            root,
            "0.2.0",
            CRATE_HASH,
            CRATE_TREE,
            SAMPLE_TARGET
        )
        .cache_dir,
        "the version is not part of the key"
    );

    // One version, two schemas, and the cache holds a renderer for the first.
    let temp = TempDir::new("schema-cache-key");
    let cache = temp.path().join("cache");
    let entry = hashed_tree(
        &schema_cached_renderer_dir(&cache, CRATE_HASH, CRATE_TREE, SAMPLE_TARGET),
        Some(CRATE_HASH),
    );
    let hit = acquire_with_schema(&temp, None, CRATE_HASH, None, None).expect("cached");
    assert_eq!(hit.source, RendererSource::Cache);
    assert!(hit.lib_dir.starts_with(&entry));
    let miss = acquire_with_schema(&temp, None, RELEASED_HASH, None, None)
        .expect_err("the other schema's entry is not this one's");
    assert!(
        miss.contains(&artifact_file_name(SAMPLE_VERSION, SAMPLE_TARGET)),
        "a miss goes on to the release for the version: {miss}"
    );

    // An entry filed under one schema whose renderer says it is from another is not a hit.
    hashed_tree(
        &schema_cached_renderer_dir(&cache, RELEASED_HASH, CRATE_TREE, SAMPLE_TARGET),
        Some(CRATE_HASH),
    );
    acquire_with_schema(&temp, None, RELEASED_HASH, None, None)
        .expect_err("the renderer in that entry was built from another schema");

    // An entry filed under this schema and tree whose renderer says another tree, or no
    // tree, is not a hit: it is the renderer from before a fix, left there by anything.
    let temp = TempDir::new("schema-cache-other-tree");
    let cache = temp.path().join("cache");
    let entry = schema_cached_renderer_dir(&cache, CRATE_HASH, CRATE_TREE, SAMPLE_TARGET);
    keyed_tree(&entry, Some(CRATE_HASH), Some(OTHER_TREE));
    acquire_with_schema(&temp, None, CRATE_HASH, None, None)
        .expect_err("the renderer in that entry was built from another tree");
    let _ = std::fs::remove_file(entry.join(renderer_dir::RENDERER_TREE_FILE));
    acquire_with_schema(&temp, None, CRATE_HASH, None, None)
        .expect_err("a renderer that does not say its tree is not this crate's");

    // What builds left when the cache was keyed by version says no tree and is not read by a
    // crate that knows its own. What they left keyed by schema alone is removed, any schema,
    // and an entry keyed by schema and tree is not.
    let temp = TempDir::new("schema-cache-by-version");
    let cache = temp.path().join("cache");
    keyed_tree(
        &cached_renderer_dir(&cache, SAMPLE_VERSION, SAMPLE_TARGET),
        Some(CRATE_HASH),
        None,
    );
    let schema_only = cache.join("renderer").join("schema-62b9a55ed371acad");
    let other_schema_only = cache.join("renderer").join("schema-284215b3caced78f");
    keyed_tree(&schema_only.join(SAMPLE_TARGET), Some(CRATE_HASH), None);
    keyed_tree(
        &other_schema_only.join("macos-aarch64"),
        Some(RELEASED_HASH),
        None,
    );
    let keyed = hashed_tree(
        &schema_cached_renderer_dir(&cache, RELEASED_HASH, CRATE_TREE, SAMPLE_TARGET),
        Some(RELEASED_HASH),
    );
    acquire_with_schema(&temp, None, CRATE_HASH, None, None)
        .expect_err("an entry that says no tree is not this crate's");
    assert!(
        !schema_only.exists(),
        "an entry keyed by schema alone was left in the cache"
    );
    assert!(
        !other_schema_only.exists(),
        "an entry keyed by another schema alone was left"
    );
    assert!(
        keyed.is_dir(),
        "an entry keyed by schema and tree was removed"
    );
}

/// A git revision after a release whose renderer changed and whose schema did not: the
/// release for its version says the same schema, but another `renderer/` tree or none, and
/// is not used. The renderer published for this crate's schema and tree is.
#[test]
fn nfr16_a_version_release_of_another_renderer_tree_is_not_used() {
    let version_artifact = artifact_file_name(SAMPLE_VERSION, SAMPLE_TARGET);
    let schema_artifact = schema_artifact_file_name(CRATE_HASH, CRATE_TREE, SAMPLE_TARGET);
    let version_url = version_artifact_url(RELEASE_BASE_URL, SAMPLE_VERSION, &version_artifact);
    let schema_url = schema_artifact_url(RELEASE_BASE_URL, &schema_artifact);
    for (label, released_tree) in [("another tree", Some(OTHER_TREE)), ("no tree", None)] {
        let temp = TempDir::new("schema-version-other-tree");
        let release = temp.path().join("release");
        let server = Server::new(vec![
            (
                version_url.clone(),
                keyed_fixture(&release, &version_artifact, Some(CRATE_HASH), released_tree),
            ),
            (
                schema_url.clone(),
                schema_fixture(&release, &schema_artifact, Some(CRATE_HASH)),
            ),
        ]);
        let fetch = |url: &str, destination: &Path| server.fetch(url, destination);
        let renderer = acquire_with_schema(&temp, None, CRATE_HASH, None, Some(&fetch))
            .unwrap_or_else(|message| panic!("{label}: {message}"));
        assert!(
            renderer.schema_release,
            "{label}: the release's renderer was used"
        );
        assert_eq!(
            server.asked(),
            vec![
                version_url.clone(),
                format!("{version_url}.sha256"),
                schema_url.clone(),
                format!("{schema_url}.sha256"),
            ],
            "{label}"
        );
        assert!(renderer.lib_dir.starts_with(schema_cached_renderer_dir(
            &temp.path().join("cache"),
            CRATE_HASH,
            CRATE_TREE,
            SAMPLE_TARGET
        )));
    }

    // And the renderer published under this crate's name, when it says another tree, is
    // refused with a message that names both trees.
    let temp = TempDir::new("schema-published-other-tree");
    let release = temp.path().join("release");
    let server = Server::new(vec![(
        schema_url.clone(),
        keyed_fixture(
            &release,
            &schema_artifact,
            Some(CRATE_HASH),
            Some(OTHER_TREE),
        ),
    )]);
    let fetch = |url: &str, destination: &Path| server.fetch(url, destination);
    let message = acquire_with_schema(&temp, None, CRATE_HASH, None, Some(&fetch))
        .expect_err("the published renderer says another tree");
    for needed in ["0123456789ab", "fedcba987654"] {
        assert!(
            message.contains(needed),
            "the message has to name {needed}: {message}"
        );
    }
}

/// When neither renderer matches, the failure names this crate's hash, each renderer's
/// hash, and both addresses that were tried.
#[test]
fn nfr16_mismatch_message_names_both_hashes_and_urls() {
    let version_artifact = artifact_file_name(SAMPLE_VERSION, SAMPLE_TARGET);
    let schema_artifact = schema_artifact_file_name(CRATE_HASH, CRATE_TREE, SAMPLE_TARGET);
    let version_url = version_artifact_url(RELEASE_BASE_URL, SAMPLE_VERSION, &version_artifact);
    let schema_url = schema_artifact_url(RELEASE_BASE_URL, &schema_artifact);

    let temp = TempDir::new("schema-mismatch");
    let release = temp.path().join("release");
    let server = Server::new(vec![
        (
            version_url.clone(),
            schema_fixture(&release, &version_artifact, Some(RELEASED_HASH)),
        ),
        (
            schema_url.clone(),
            schema_fixture(&release, &schema_artifact, Some(THIRD_HASH)),
        ),
    ]);
    let fetch = |url: &str, destination: &Path| server.fetch(url, destination);
    let message = acquire_with_schema(&temp, None, CRATE_HASH, None, Some(&fetch))
        .expect_err("neither renderer was built from this schema");
    for needed in [
        CRATE_HASH,
        RELEASED_HASH,
        THIRD_HASH,
        version_url.as_str(),
        schema_url.as_str(),
    ] {
        assert!(
            message.contains(needed),
            "the message has to name {needed}: {message}"
        );
    }
    assert!(
        !schema_cached_renderer_dir(
            &temp.path().join("cache"),
            CRATE_HASH,
            CRATE_TREE,
            SAMPLE_TARGET
        )
        .exists(),
        "a renderer of another schema was filed under this crate's"
    );

    // And when nothing is published for this schema at all, the message says that.
    let temp = TempDir::new("schema-unpublished");
    let release = temp.path().join("release");
    let server = Server::new(vec![(
        version_url.clone(),
        schema_fixture(&release, &version_artifact, Some(RELEASED_HASH)),
    )]);
    let fetch = |url: &str, destination: &Path| server.fetch(url, destination);
    let message = acquire_with_schema(&temp, None, CRATE_HASH, None, Some(&fetch))
        .expect_err("nothing is published for this schema");
    for needed in [
        CRATE_HASH,
        RELEASED_HASH,
        "not published",
        version_url.as_str(),
        schema_url.as_str(),
    ] {
        assert!(
            message.contains(needed),
            "the message has to name {needed}: {message}"
        );
    }
}

/// `COMPOSE_RUST_RENDERER_URL` moves both addresses to another base. Unset, the default
/// is used.
#[test]
fn nfr16_renderer_url_override() {
    assert_eq!(RENDERER_URL_ENV, "COMPOSE_RUST_RENDERER_URL");
    assert_eq!(release_base_url(None), RELEASE_BASE_URL);
    assert_eq!(release_base_url(Some("  ")), RELEASE_BASE_URL);

    let mirror = "https://mirror.example/compose-rust";
    assert_eq!(
        release_base_url(Some("https://mirror.example/compose-rust/")),
        mirror
    );

    let version_artifact = artifact_file_name(SAMPLE_VERSION, SAMPLE_TARGET);
    let schema_artifact = schema_artifact_file_name(CRATE_HASH, CRATE_TREE, SAMPLE_TARGET);
    let plan = lookup_plan(
        mirror,
        Path::new("/cache"),
        SAMPLE_VERSION,
        CRATE_HASH,
        CRATE_TREE,
        SAMPLE_TARGET,
    );
    assert_eq!(
        plan.version_url,
        format!("{mirror}/download/v{SAMPLE_VERSION}/{version_artifact}")
    );
    assert_eq!(
        plan.schema_url,
        format!("{mirror}/download/renderer-dev/{schema_artifact}")
    );
    let default = lookup_plan(
        &release_base_url(None),
        Path::new("/cache"),
        SAMPLE_VERSION,
        CRATE_HASH,
        CRATE_TREE,
        SAMPLE_TARGET,
    );
    assert_eq!(
        default.version_url,
        artifact_url(SAMPLE_VERSION, &version_artifact)
    );
    assert!(default.schema_url.starts_with(RELEASE_BASE_URL));

    // A build given the mirror asks the mirror, and nothing else.
    let temp = TempDir::new("schema-mirror");
    let release = temp.path().join("release");
    let server = Server::new(vec![
        (
            plan.version_url.clone(),
            schema_fixture(&release, &version_artifact, Some(RELEASED_HASH)),
        ),
        (
            plan.schema_url.clone(),
            schema_fixture(&release, &schema_artifact, Some(CRATE_HASH)),
        ),
    ]);
    let fetch = |url: &str, destination: &Path| server.fetch(url, destination);
    let renderer = acquire_with_schema(
        &temp,
        None,
        CRATE_HASH,
        Some("https://mirror.example/compose-rust/"),
        Some(&fetch),
    )
    .expect("the mirror serves both");
    assert!(renderer.schema_release);
    let asked = server.asked();
    assert_eq!(asked.len(), 4, "{asked:?}");
    for url in &asked {
        assert!(url.starts_with(mirror), "{url} is not on the mirror");
    }
}

/// File names spell a hash with no `0x`, in lowercase. Logs and messages spell it the way
/// `schema-hash.txt` does, with `0x`.
#[test]
fn nfr16_hash_spelling() {
    assert_eq!(
        schema_hash_in_file_names("0x62B9A55ED371ACAD").as_deref(),
        Some("62b9a55ed371acad")
    );
    assert_eq!(
        schema_hash_in_file_names("0x2a").as_deref(),
        Some("000000000000002a"),
        "a short hash is the same number, written in sixteen digits"
    );
    assert_eq!(schema_hash_in_file_names("not a hash"), None);
    assert_eq!(
        schema_hash_in_messages("62B9A55ED371ACAD"),
        "0x62b9a55ed371acad"
    );
    assert_eq!(schema_hash_in_messages(CRATE_HASH), CRATE_HASH);

    let name = schema_artifact_file_name("0X62B9A55ED371ACAD", CRATE_TREE, SAMPLE_TARGET);
    assert!(!name.contains("0x") && !name.contains("0X"), "{name}");
    assert_eq!(name, name.to_ascii_lowercase());
    assert!(
        schema_cached_renderer_dir(
            Path::new("/cache"),
            "0X62B9A55ED371ACAD",
            CRATE_TREE,
            SAMPLE_TARGET
        )
        .ends_with("schema-62b9a55ed371acad-0123456789ab/linux-x64")
    );

    // Every message that names a hash outside an address gives it its `0x`.
    let messages = every_failure_message(Path::new("/sample"));
    let named: Vec<&String> = messages
        .iter()
        .filter(|message| message.contains("no published renderer was built from"))
        .collect();
    assert!(
        !named.is_empty(),
        "the mismatch message is not in the list the tests walk"
    );
    for message in named {
        for line in message.lines().filter(|line| !line.contains("://")) {
            for hash in ["62b9a55ed371acad", "284215b3caced78f"] {
                for (at, _) in line.match_indices(hash) {
                    assert!(
                        line[..at].ends_with("0x"),
                        "a hash in a message has to read as schema-hash.txt writes it: {line}"
                    );
                }
            }
        }
    }

    // The build script's line about a renderer published for a schema does the same.
    let build = include_str!("../build.rs");
    assert!(build.contains("unpacked the renderer published for schema {}"));
    assert!(build.contains("schema_hash_in_messages(hash)"));
}

/// With none of the variables set, which is the build every consumer runs, the search by
/// schema keeps every promise the search by version made: a cached renderer needs no
/// network, an artifact whose checksum does not match is not unpacked, a target nothing is
/// published for is told what is, and an artifact already in the download directory is
/// unpacked with no network. Nothing here sets or reads a variable: the request carries no
/// renderer directory and no base address, which is what a build without them passes.
/// What a binary built with no renderer does, and what the messages tell people to run,
/// do not depend on any variable and are checked by the nfr11 tests above.
#[test]
fn nfr16_no_env_var_needed() {
    // A cached renderer, and no network.
    let temp = TempDir::new("schema-no-env-cache");
    hashed_tree(
        &schema_cached_renderer_dir(
            &temp.path().join("cache"),
            CRATE_HASH,
            CRATE_TREE,
            SAMPLE_TARGET,
        ),
        Some(CRATE_HASH),
    );
    let renderer = acquire_with_schema(&temp, None, CRATE_HASH, None, None).expect("cached");
    assert_eq!(renderer.source, RendererSource::Cache);

    // A checksum that does not match.
    let temp = TempDir::new("schema-no-env-checksum");
    let downloads = download_dir(&temp.path().join("cache"));
    let version_artifact = artifact_file_name(SAMPLE_VERSION, SAMPLE_TARGET);
    let tarball = schema_fixture(&downloads, &version_artifact, Some(CRATE_HASH));
    std::fs::write(
        sibling_checksum(&tarball),
        format!("{}  {version_artifact}\n", "0".repeat(64)),
    )
    .unwrap();
    let message =
        acquire_with_schema(&temp, None, CRATE_HASH, None, None).expect_err("the digest is wrong");
    assert!(
        message.contains(&sha256_file(&tarball).unwrap()),
        "{message}"
    );
    assert!(
        !schema_cached_renderer_dir(
            &temp.path().join("cache"),
            CRATE_HASH,
            CRATE_TREE,
            SAMPLE_TARGET
        )
        .exists(),
        "nothing may be unpacked"
    );

    // A target with nothing published.
    let temp = TempDir::new("schema-no-env-unpublished");
    let message = acquire_schema_for(
        "freebsd-x86_64",
        "freebsd",
        &temp,
        None,
        CRATE_HASH,
        None,
        None,
    )
    .expect_err("freebsd is not published");
    for published in PUBLISHED_TARGETS {
        assert!(message.contains(published), "{message}");
    }

    // The artifact already downloaded, unpacked with no network, from the default address.
    let temp = TempDir::new("schema-no-env-local");
    schema_fixture(
        &download_dir(&temp.path().join("cache")),
        &version_artifact,
        Some(CRATE_HASH),
    );
    let renderer =
        acquire_with_schema(&temp, None, CRATE_HASH, None, None).expect("the tarball is here");
    assert_eq!(renderer.source, RendererSource::LocalArtifact);
    assert_eq!(release_base_url(None), RELEASE_BASE_URL);
}

/// A renderer built from this crate's schema is not refused for the version it was
/// packaged with. The schema is what has to match, and one schema's renderer serves every
/// version that shares it. A crate that does not know its schema still checks the version.
#[test]
fn nfr16_a_renderer_of_this_schema_is_not_refused_for_its_version() {
    let temp = TempDir::new("schema-not-version");
    let root = hashed_tree(&temp.path().join("vendored"), Some(CRATE_HASH));
    std::fs::write(root.join("renderer.version"), "9.9.9\n").unwrap();

    let renderer = acquire_with_schema(&temp, Some(&root), CRATE_HASH, None, None)
        .expect("the schema matches");
    assert_eq!(renderer.artifact_version.as_deref(), Some("9.9.9"));

    acquire_with_schema(&temp, Some(&root), RELEASED_HASH, None, None)
        .expect_err("another schema says nothing for it, so the version still has to match");
    acquire(&temp, Some(&root), Network::Forbidden)
        .expect_err("without a schema hash the version still has to match");
}

/// A version that has no release yet, which a git dependency on a revision after a version
/// bump is, still finds the renderer published for its schema: the 404 on the version's
/// release is not the end of the lookup.
#[test]
fn nfr16_a_version_release_that_is_not_published_falls_through_to_the_schema_renderer() {
    let version_artifact = artifact_file_name(SAMPLE_VERSION, SAMPLE_TARGET);
    let schema_artifact = schema_artifact_file_name(CRATE_HASH, CRATE_TREE, SAMPLE_TARGET);
    let version_url = version_artifact_url(RELEASE_BASE_URL, SAMPLE_VERSION, &version_artifact);
    let schema_url = schema_artifact_url(RELEASE_BASE_URL, &schema_artifact);

    let temp = TempDir::new("schema-version-404");
    let release = temp.path().join("release");
    let server = Server::new(vec![(
        schema_url.clone(),
        schema_fixture(&release, &schema_artifact, Some(CRATE_HASH)),
    )]);
    let fetch = |url: &str, destination: &Path| server.fetch(url, destination);
    let renderer = acquire_with_schema(&temp, None, CRATE_HASH, None, Some(&fetch))
        .expect("the renderer published for this schema is there");
    assert_eq!(renderer.source, RendererSource::Download);
    assert!(renderer.schema_release);
    assert_eq!(
        server.asked(),
        vec![
            version_url.clone(),
            schema_url.clone(),
            format!("{schema_url}.sha256"),
        ]
    );
}

/// A renderer tree with `schema-hash.txt` and `renderer-tree.txt` in its root, as every
/// artifact carries them, built from `hash` and the crate's own `renderer/` tree.
fn hashed_tree(root: &Path, hash: Option<&str>) -> PathBuf {
    keyed_tree(root, hash, Some(CRATE_TREE))
}

/// A renderer tree that says `hash` and `tree`, either of them left out when `None`.
fn keyed_tree(root: &Path, hash: Option<&str>, tree: Option<&str>) -> PathBuf {
    renderer_tree(root);
    if let Some(hash) = hash {
        std::fs::write(root.join("schema-hash.txt"), format!("{hash}\n")).unwrap();
    }
    if let Some(tree) = tree {
        std::fs::write(
            root.join(renderer_dir::RENDERER_TREE_FILE),
            format!("{tree}\n"),
        )
        .unwrap();
    }
    root.to_path_buf()
}

/// A renderer artifact called `file_name` in `into`, with its `.sha256`, built from `hash`
/// and the crate's own `renderer/` tree.
fn schema_fixture(into: &Path, file_name: &str, hash: Option<&str>) -> PathBuf {
    keyed_fixture(into, file_name, hash, Some(CRATE_TREE))
}

/// A renderer artifact that says `hash` and `tree`, either of them left out when `None`.
fn keyed_fixture(into: &Path, file_name: &str, hash: Option<&str>, tree: Option<&str>) -> PathBuf {
    let staging = into.join(format!("{file_name}.staging"));
    keyed_tree(&staging, hash, tree);
    let tarball = into.join(file_name);
    let status = std::process::Command::new("tar")
        .arg("-czf")
        .arg(&tarball)
        .arg("-C")
        .arg(&staging)
        .arg(".")
        .status()
        .expect("tar is on PATH: the build script needs it too");
    assert!(status.success(), "packing the fixture failed: {status}");
    let digest = sha256_file(&tarball).unwrap();
    std::fs::write(
        sibling_checksum(&tarball),
        format!("{digest}  {file_name}\n"),
    )
    .unwrap();
    std::fs::remove_dir_all(&staging).unwrap();
    tarball
}

/// A release server that knows its files by address, answers 404 for anything else, and
/// remembers every address it was asked for.
struct Server {
    files: Vec<(String, PathBuf)>,
    asked: RefCell<Vec<String>>,
}

impl Server {
    fn new(files: Vec<(String, PathBuf)>) -> Self {
        Self {
            files,
            asked: RefCell::new(Vec::new()),
        }
    }

    fn fetch(&self, url: &str, destination: &Path) -> Result<(), FetchError> {
        self.asked.borrow_mut().push(url.to_owned());
        for (address, file) in &self.files {
            let source = if url == address {
                file.clone()
            } else if url == format!("{address}.sha256") {
                sibling_checksum(file)
            } else {
                continue;
            };
            return std::fs::copy(&source, destination)
                .map(|_| ())
                .map_err(|error| FetchError::Failed(error.to_string()));
        }
        Err(FetchError::NotFound)
    }

    fn asked(&self) -> Vec<String> {
        self.asked.borrow().clone()
    }
}

fn acquire_with_schema(
    temp: &TempDir,
    env_dir: Option<&Path>,
    crate_hash: &str,
    base: Option<&str>,
    fetch: Option<Fetch>,
) -> Result<Renderer, String> {
    acquire_schema_for(
        SAMPLE_TARGET,
        SAMPLE_TARGET_OS,
        temp,
        env_dir,
        crate_hash,
        base,
        fetch,
    )
}

fn acquire_schema_for(
    target: &str,
    target_os: &str,
    temp: &TempDir,
    env_dir: Option<&Path>,
    crate_hash: &str,
    base: Option<&str>,
    fetch: Option<Fetch>,
) -> Result<Renderer, String> {
    let no_workspace = temp.path().join("no-workspace/lib");
    let cache = temp.path().join("cache");
    acquire_renderer(&Request {
        env_dir,
        workspace_dirs: &[no_workspace.as_path()],
        cache_root: Some(cache.as_path()),
        crate_version: SAMPLE_VERSION,
        target,
        target_os,
        crate_schema_hash: Some(crate_hash),
        crate_renderer_tree: Some(CRATE_TREE),
        release_base_url: base,
        frame_phases: false,
        fetch,
    })
}

#[test]
fn nfr2_the_webview_renderer_is_published_and_cached_under_its_own_name() {
    let plain = renderer_dir::variant_target("macos-aarch64", false);
    let webview = renderer_dir::variant_target("macos-aarch64", true);
    assert_eq!(plain, "macos-aarch64");
    assert_eq!(webview, "macos-aarch64-webview");
    assert_ne!(
        artifact_file_name(SAMPLE_VERSION, &plain),
        artifact_file_name(SAMPLE_VERSION, &webview),
        "the two renderers never share a download"
    );
}

#[test]
fn nfr2_a_renderer_says_whether_it_carries_web_content() {
    let temp = TempDir::new("webview-features");
    let lib_dir = static_tree(temp.path(), false);
    assert!(
        !renderer_dir::renderer_has_webview(&lib_dir),
        "a renderer from before the features file has no web content"
    );
    std::fs::write(temp.path().join(renderer_dir::RENDERER_FEATURES_FILE), "").unwrap();
    assert!(!renderer_dir::renderer_has_webview(&lib_dir));
    assert!(renderer_dir::webview_mismatch_message(&lib_dir, false).is_none());
    let message = renderer_dir::webview_mismatch_message(&lib_dir, true)
        .expect("the feature wants web content");
    assert!(message.contains("COMPOSE_RUST_WEBVIEW=1"), "{message}");

    std::fs::write(
        temp.path().join(renderer_dir::RENDERER_FEATURES_FILE),
        "webview\n",
    )
    .unwrap();
    assert!(renderer_dir::renderer_has_webview(&lib_dir));
    assert!(renderer_dir::webview_mismatch_message(&lib_dir, true).is_none());
    let message = renderer_dir::webview_mismatch_message(&lib_dir, false)
        .expect("an application without the feature must not link a webview");
    assert!(
        message.contains("does not turn on the `webview` feature"),
        "{message}"
    );
}

#[test]
fn nfr2_android_gradle_build_names_the_webview_only_with_the_feature() {
    let module = "plugins {\n}\ndependencies {\n    implementation(\"a:b:1\")\n}\n";
    let deps = &renderer_dir::ANDROID_WEBVIEW_DEPENDENCIES;
    let with = renderer_dir::with_android_dependencies(module, deps).expect("added");
    assert!(with.contains(&format!("implementation(\"{}\")", deps[0])));
    assert!(
        renderer_dir::with_android_dependencies(&with, deps).is_none(),
        "added once"
    );
    let without = renderer_dir::without_android_dependencies(&with, deps).expect("removed");
    assert_eq!(without, module);
    assert!(renderer_dir::without_android_dependencies(module, deps).is_none());
}

/// Every desktop system's renderer with web content is a release asset, so an application with
/// the `webview` feature downloads it like any other: the build script asks for the
/// `-webview` name and unpacks what comes back, and never takes the renderer without it.
#[test]
fn fr92_the_webview_feature_downloads_the_webview_asset() {
    for platform in PUBLISHED_TARGETS {
        let target = renderer_dir::variant_target(platform, true);
        assert!(
            renderer_dir::is_published_target(&target),
            "{target} is released, so the build script may download it"
        );
    }
    assert!(!renderer_dir::is_published_target("ios-webview"));

    let temp = TempDir::new("webview-download");
    let release = temp.path().join("release");
    let target = renderer_dir::variant_target(SAMPLE_TARGET, true);
    let staging = release.join("staging");
    static_tree(&staging, false);
    std::fs::write(staging.join("renderer.features"), "webview\n").unwrap();
    let prepared = pack(&staging, &release, Checksum::Correct, &target);

    let asked = std::cell::RefCell::new(Vec::<String>::new());
    let served = prepared.clone();
    let fetch = |url: &str, destination: &Path| -> Result<(), FetchError> {
        asked.borrow_mut().push(url.to_owned());
        let source = if url.ends_with(".sha256") {
            sibling_checksum(&served)
        } else {
            served.clone()
        };
        std::fs::copy(source, destination)
            .map(|_| ())
            .map_err(|error| FetchError::Failed(error.to_string()))
    };
    let no_workspace = temp.path().join("no-workspace/lib");
    let cache = temp.path().join("cache");
    let renderer = acquire_renderer(&Request {
        env_dir: None,
        workspace_dirs: &[no_workspace.as_path()],
        cache_root: Some(cache.as_path()),
        crate_version: SAMPLE_VERSION,
        target: &target,
        target_os: SAMPLE_TARGET_OS,
        crate_schema_hash: None,
        crate_renderer_tree: None,
        release_base_url: None,
        frame_phases: false,
        fetch: Some(&fetch),
    })
    .expect("the release serves the webview renderer");
    assert_eq!(renderer.source, RendererSource::Download);
    assert!(renderer_dir::renderer_has_webview(&renderer.lib_dir));
    let asked = asked.borrow();
    assert!(
        asked
            .iter()
            .any(|url| url.ends_with(&format!("-{SAMPLE_TARGET}-webview.tar.gz"))),
        "asked for {asked:?}"
    );
    assert!(
        !asked
            .iter()
            .any(|url| url.ends_with(&format!("-{SAMPLE_TARGET}.tar.gz"))),
        "the renderer without web content was asked for: {asked:?}"
    );
}

/// The names the packaging script accepts are the names the build script asks for, both
/// variants of every desktop system, so a release cannot carry an asset nobody downloads or
/// lack one somebody does.
#[test]
fn fr92_the_packaging_script_packages_both_variants_the_build_script_asks_for() {
    let script = std::fs::read_to_string(
        Path::new(env!("CARGO_MANIFEST_DIR")).join("../.github/scripts/package-static-renderer.sh"),
    )
    .expect("the packaging script is in this checkout");
    for platform in STATIC_TARGETS {
        for webview in [false, true] {
            let target = renderer_dir::variant_target(platform, webview);
            assert!(
                script.contains(&format!("{target}|")) || script.contains(&format!("{target})")),
                "package-static-renderer.sh does not package {target}"
            );
        }
    }
}
