#!/usr/bin/env bash
# A crate whose Cargo.toml names only compose-rust builds, links, and starts, with
# compose-rust's build script finding the renderer for it.
#
# This is the case the rest of the test suite could not reach. Every sample in this
# repository used to carry a build script of its own, so the samples passed while an
# application that merely depends on the crate linked cleanly and then died at start up,
# because Cargo does not pass a dependency's link arguments on to the binary that uses it.
# compose-rust/tests/fixtures/consumer/ is that application, and it has no build script.
#
# Why this is a shell script and not a cargo test. It has to run cargo, and a cargo test
# that runs cargo either shares the outer target directory, where it blocks on the build
# lock the test run itself is holding, or uses its own and rebuilds the whole dependency
# tree inside a test. What it then asserts on is read out of a linked executable with the
# host's own tools (otool, readelf, nm), which is a shell job either way. CI runs
# every scripts/tests/*.test.sh, so this runs with the rest of them.

set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
fixture="$repo_root/compose-rust/tests/fixtures/consumer"

fail() {
    echo "fail  $1" >&2
    shift
    for line in "$@"; do echo "      $line" >&2; done
    exit 1
}

case "$(uname -s)" in
    Darwin|Linux) ;;
    *)
        # The tools this reads the executable with are not there.
        # scripts/check-windows-consumer.sh checks the same crate on Windows.
        echo "skip  $(uname -s) has no otool or readelf"
        exit 0
        ;;
esac

command -v cargo >/dev/null || fail "cargo is not on PATH" \
    "This builds a crate that depends on compose-rust, so it needs the toolchain."

[[ -f "$fixture/Cargo.toml" ]] || fail "no consumer fixture at $fixture" \
    "The regression this defends is a crate with no build.rs of its own, so the fixture" \
    "has to be a crate rather than a test in this one."

[[ ! -e "$fixture/build.rs" ]] || fail "the consumer fixture has grown a build.rs" \
    "It stands in for an application that has none. With one it proves nothing."

# Its own target directory: the fixture is a separate workspace, and pointing it at the
# repository's target directory would make this wait on any build already running there.
# A directory of its own inside target/ keeps it apart from that build and still inside
# this checkout, which is where everything the project makes belongs.
target="$repo_root/target/consumer-crate"
export CARGO_TARGET_DIR="$target"

echo "== building a crate that depends on compose-rust and nothing else"
# The real renderer, found the way a consumer's build finds it: the published one for this
# version unless the environment or the workspace has another.
#
# A branch can have no published renderer that fits it, for reasons this test is not
# about: the schema moved since the release, so the build script refuses the release's
# renderer, or the version moved ahead of a release that does not exist yet. Either stays
# true on every branch until the next release, and no branch can fix it. What this test
# checks is that the binary has its renderer, and an archive with the renderer's name and
# this checkout's schema answers that just as well. So in those two cases, and only those,
# stand-in-renderer.sh builds one and the test links it and says so. Every other failure
# to find a renderer is a failure.
stand_in="$("$repo_root/scripts/stand-in-renderer.sh" --if-refused "$target/stand-in-renderer")" ||
    fail "the crate did not build"
if [[ -n "$stand_in" ]]; then
    echo "note  no published renderer fits this checkout, so it links a stand-in with this"
    echo "      checkout's schema instead. Everything below holds for the stand-in exactly as"
    echo "      for the real one."
    export "${stand_in?}"
fi
cargo build --manifest-path "$fixture/Cargo.toml" --quiet
# The fixture's own tests: what its self-check counts as a drawn frame, which the
# single-executable check relies on and can only show with a real window.
cargo test --manifest-path "$fixture/Cargo.toml" --quiet ||
    fail "the consumer fixture's own tests failed"

binary="$target/debug/consumer"
[[ -x "$binary" ]] || fail "the build produced no $binary"

# The renderer is inside the executable: its entry point is defined there, or nothing would
# draw.
symbols="$(nm "$binary" 2>/dev/null || true)"
grep -qE ' T _?compose_rust_renderer_run$' <<< "$symbols" ||
    fail "the binary has no renderer inside it" "Without one nothing would draw."

# So it names no renderer library to load, and carries no search path to find one on.
if [[ "$(uname -s)" == "Darwin" ]]; then
    loaded="$(otool -L "$binary")"
    rpaths="$(otool -l "$binary" | grep -c LC_RPATH || true)"
else
    loaded="$(readelf -d "$binary")"
    rpaths="$(grep -cE '\((RPATH|RUNPATH)\)' <<< "$loaded" || true)"
fi
! grep -q libcompose_rust_renderer <<< "$loaded" ||
    fail "the binary loads a renderer library" \
        "An application is one executable, and a library beside the build is not on anyone" \
        "else's machine."
[[ "$rpaths" == "0" ]] || fail "the binary carries $rpaths rpath entries" \
    "It has the renderer inside it, so a search path can only point at something it does not need."

echo "== starting it"
# Not --launch: this opens no window.
"$binary" >/dev/null
echo "ok    a crate depending only on compose-rust builds, has the renderer inside it, and starts"
echo "      .github/scripts/check-single-executable.sh checks such an executable runs alone"
