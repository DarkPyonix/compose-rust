#!/usr/bin/env bash
# Static checks on how the renderer's AVIF decoder gets its sources.
#
# renderer/scripts/build-avif.sh links dav1d and libavif into every renderer. They must come
# from a fixed tag and a fixed tarball, checked against a sha256 written in the script, and a
# mismatch must stop the build. Nothing here downloads; CI's install step does that for real.

set -uo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$script_dir/../.." && pwd)"
build="$repo/renderer/scripts/build-avif.sh"
install="$repo/.github/scripts/install-avif-tools.sh"

failures=0
pass() { echo "ok   - $1"; }
fail() { echo "FAIL - $1"; failures=$((failures + 1)); }
has() { if grep -Eq -- "$2" "$3"; then pass "$1"; else fail "$1"; fi; }
lacks() { if grep -Eq -- "$2" "$3"; then fail "$1"; else pass "$1"; fi; }

has "dav1d is pinned to a release version" '^DAV1D_VERSION="[0-9]+\.[0-9]+\.[0-9]+"$' "$build"
has "libavif is pinned to a release tag" '^LIBAVIF_VERSION="v[0-9]+\.[0-9]+\.[0-9]+"$' "$build"
has "dav1d has a sha256" '^DAV1D_SHA256="[0-9a-f]{64}"$' "$build"
has "libavif has a sha256" '^LIBAVIF_SHA256="[0-9a-f]{64}"$' "$build"
has "dav1d comes from its release tarball" '^DAV1D_URL="https://downloads\.videolan\.org/pub/videolan/dav1d/\$DAV1D_VERSION/' "$build"
has "libavif comes from its tag's tarball" '^LIBAVIF_URL="https://github\.com/AOMediaCodec/libavif/archive/refs/tags/\$LIBAVIF_VERSION\.tar\.gz"$' "$build"
has "dav1d is fetched through the checksum" 'fetch_pinned "\$DAV1D_URL" "\$DAV1D_SHA256"' "$build"
has "libavif is fetched through the checksum" 'fetch_pinned "\$LIBAVIF_URL" "\$LIBAVIF_SHA256"' "$build"
has "a checksum mismatch stops the build" 'does not have the pinned sha256' "$build"
lacks "no source is cloned, which would follow a moved tag" 'git clone' "$build"
has "CI fetches and checks the sources up front" 'build-avif\.sh" --fetch-only' "$install"

# The check itself: run fetch_pinned against a local file with the wrong checksum.
work="$repo/.scratch/avif-pins-test"
rm -rf "$work"; mkdir -p "$work/src/pkg"
tar -cf "$work/pkg.tar" -C "$work/src" pkg
rm -rf "$work/src/pkg"
fn="$(sed -n '/^die() {/,/^}/p; /^sha256_of() {/,/^}/p; /^fetch_pinned() {/,/^}/p' "$build")"
if (eval "$fn"; fetch_pinned "file:///nonexistent" "$(printf '0%.0s' {1..64})" "$work/pkg.tar" "$work/src/pkg") 2>/dev/null; then
    fail "a tarball with the wrong sha256 is refused"
else
    if [[ ! -e "$work/pkg.tar" && ! -d "$work/src/pkg" ]]; then
        pass "a tarball with the wrong sha256 is refused and removed"
    else
        fail "a refused tarball is left behind"
    fi
fi
rm -rf "$work"

[[ $failures -eq 0 ]] || { echo "$failures failed"; exit 1; }
