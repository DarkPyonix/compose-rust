#!/usr/bin/env bash
# Usage: ./scripts/check.sh [--full] [--no-kotlin]
#
# Runs the repository's quality gates: the Rust workspace, then the Kotlin renderer
# project. The default uses Criterion's quick mode for local and CI presubmit checks;
# --full runs the full benchmark sample.
#
# The Kotlin gate runs by default. Skip it with --no-kotlin or DXC_SKIP_KOTLIN=1 when
# the Kotlin Toolchain has not been downloaded yet (the wrapper fetches it on first use).

set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$repo_root"

full=0
skip_kotlin="${DXC_SKIP_KOTLIN:-0}"

for arg in "$@"; do
    case "$arg" in
        --full) full=1 ;;
        --no-kotlin) skip_kotlin=1 ;;
        *) echo "usage: $0 [--full] [--no-kotlin]" >&2; exit 2 ;;
    esac
done

if [[ $full -eq 1 ]]; then
    bench_args=(--noplot)
    unset DXC_BENCH_QUICK
else
    bench_args=(--quick --noplot)
    export DXC_BENCH_QUICK=1
fi

cargo fmt --all -- --check
# Test targets too, so a lint in a test cannot sit unnoticed until someone runs
# --all-targets by hand (#572).
cargo clippy --workspace --all-targets -- -D warnings
# The token tables are compared with the design systems in the Compose fork, at the commit
# the renderer is built from. The test reads them from .scratch and fails if they are absent.
./scripts/fetch-design-systems.sh > /dev/null
# Built first and apart from the run, so cargo's own warnings can be read. Two builds of one
# library that write the same file make the tests fail on some runs and pass on others,
# depending on which finished last; cargo names the pair, and that is refused here.
mkdir -p target
cargo test --workspace --no-run 2> target/check-test-build.log || { cat target/check-test-build.log >&2; exit 1; }
if grep -q 'output filename collision' target/check-test-build.log; then
    grep -A4 'output filename collision' target/check-test-build.log >&2
    echo "check: two builds in this workspace write the same file (see above)." >&2
    echo "Give the library one feature set across the workspace members." >&2
    exit 1
fi
cargo test --workspace
# The renderer is a default feature, so the run above never builds the crate the way a
# headless or documentation build gets it. That build has to compile, and the tests that
# assert it does not quietly pretend to have a renderer only exist in it.
cargo test -p compose-rust --no-default-features
# The generated JNI shims are behind cfg(target_os = "android"), so nothing above compiles
# them. The staleness test proves the checked-in file is what the generator writes; this
# proves the generator writes something that builds. Skipped where the target is missing,
# because adding it is a download and this gate is meant to run anywhere.
if rustup target list --installed | grep -qx aarch64-linux-android; then
    cargo clippy -p compose-rust --target aarch64-linux-android -- -D warnings
else
    echo "skipping the Android target (rustup target add aarch64-linux-android)"
fi
# The same for the browser's shims, which are behind cfg(target_family = "wasm"). The
# renderer feature is off because a browser links no renderer: the generated web shims
# install the renderer API from the entry point the page calls.
if rustup target list --installed | grep -qx wasm32-unknown-unknown; then
    cargo clippy -p compose-rust --no-default-features \
        --target wasm32-unknown-unknown -- -D warnings
    # The page's entry point is exported by the application, and web_host is the one this
    # repository builds, so it has to build for the browser too.
    cargo clippy -p compose-rust --no-default-features --example web_host \
        --target wasm32-unknown-unknown -- -D warnings
else
    echo "skipping the wasm target (rustup target add wasm32-unknown-unknown)"
fi
# What docs.rs does: the feature is on and there is no network to fetch a renderer with.
# The documentation still has to build.
DOCS_RS=1 cargo check -p compose-rust --all-features
# --benches restricts the run to Criterion bench targets. Without it cargo also runs the
# lib's default test harness in bench mode, and that harness rejects Criterion's flags.
# The workspace has no bench target right now: the Host budget benchmarks drove the Dioxus
# adapter and moved to dioxus-compose with it. compose-rust's own come with its authoring
# API (#64), and this line runs them when they land.
cargo bench --workspace --benches -- "${bench_args[@]}"

if [[ "$skip_kotlin" != "0" ]]; then
    echo "skipping the Kotlin gate (--no-kotlin or DXC_SKIP_KOTLIN)"
    exit 0
fi

renderer_gate="$repo_root/renderer/scripts/gate-platforms.sh"

# The modules built below ask for the Compose fork's artifacts by versions only the fork
# publishes, to ~/.m2. Resolved before they are there, the toolchain records the failed
# download in its own cache and keeps failing after they are published, so they are checked
# before anything runs it: desktop always, macOS and Linux when this machine builds them.
fork_modules=(desktop)
gate_builds="$("$renderer_gate" build "$repo_root/renderer")"
grep -qx macosArm64 <<< "$gate_builds" && fork_modules+=(macos)
grep -qE '^linux(X64|Arm64)$' <<< "$gate_builds" && fork_modules+=(linux)
"$repo_root/renderer/scripts/require-fork-artifacts.sh" "${fork_modules[@]}"

# The renderer depends on the Compose fork's window modules as Maven artifacts. Published first,
# from the commit renderer/scripts/build-compose.sh pins.
"$repo_root/renderer/scripts/publish-window.sh"

cd "$repo_root/renderer"
# Which platforms this machine can build, and which it can run tests for. Named rather than
# left to the default, because three of them need something the machine may not have: the
# X11 development headers that the Linux window's cinterop compiles against, a device or an
# emulator for Android's instrumented tests, and a test task that an iOS device target does
# not have at all. The same reasoning as the Android and wasm targets above: a gate that
# demands an install nobody needs is a gate that stops being run.
build_platforms=()
while read -r platform; do
    build_platforms+=(--platform "$platform")
done < <("$renderer_gate" build)
test_platforms=()
while read -r platform; do
    test_platforms+=(--platform "$platform")
done < <("$renderer_gate" test)

echo "building for: ${build_platforms[*]//--platform /}"
echo "testing on:   ${test_platforms[*]//--platform /}"
# Through retry-resolution.sh: both resolve dependencies, and a download Maven Central
# refused (429) or dropped is run again, while a compile error or a failing test is not.
export DXC_RETRY_LOG="${DXC_RETRY_LOG:-$repo_root/renderer/build/check-retry.log}"
./scripts/retry-resolution.sh ./kotlin build "${build_platforms[@]}"
./scripts/retry-resolution.sh ./kotlin test "${test_platforms[@]}"

