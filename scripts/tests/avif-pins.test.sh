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
# clang-cl calls itself Clang, so libavif's install merges its archive with `ar -M`, which the
# MSVC-style archiver does not have: the Windows renderer stopped there.
has "Windows builds libavif's library and not its install" 'ninja -C "\$build/libavif" avif >' "$build"
has "the Windows compile keeps Git Bash from rewriting MSVC options" 'MSYS_NO_PATHCONV=1 clang-cl .*"/I\$\(w "\$prefix/include"\)"' "$build"
# An application that links the C runtime statically has no import pointers for it, so nothing
# of the decoder may be compiled for the DLL runtime.
# cmake looks for libraries only inside the SDK when it builds for iOS, so libavif's own search
# for dav1d fails there; the script names the one it just built.
has "libavif is given dav1d's library by path" '-DDAV1D_LIBRARY="\$prefix/lib/libdav1d\.a"' "$build"
has "libavif is given dav1d's headers by path" '-DDAV1D_INCLUDE_DIR="\$prefix/include"' "$build"
has "dav1d is built for the static C runtime on Windows" 'runtime_dav1d=\(-Db_vscrt=mt\)' "$build"
has "libavif is built for the static C runtime on Windows" 'CMAKE_POLICY_DEFAULT_CMP0091=NEW -DCMAKE_MSVC_RUNTIME_LIBRARY=MultiThreaded' "$build"
has "the renderer's half is built for the static C runtime on Windows" 'clang-cl /nologo /c /O2 /MT /Zl' "$build"
if grep -q -- ' /MD ' "$build"; then fail "nothing in the script compiles for the DLL runtime"
else pass "nothing in the script compiles for the DLL runtime"; fi
has "the Windows archive step does too" 'MSYS_NO_PATHCONV=1 llvm-lib ' "$build"
has "CI fetches and checks the sources up front" 'build-avif\.sh" --fetch-only' "$install"

# The build tools are pinned the same way, for every OS CI runs on.
has "meson is pinned to a release" '^MESON_VERSION="[0-9]+\.[0-9]+\.[0-9]+"$' "$install"
has "ninja is pinned to a release tag" '^NINJA_VERSION="v[0-9]+\.[0-9]+\.[0-9]+"$' "$install"
has "cmake is pinned to a release" '^CMAKE_VERSION="[0-9]+\.[0-9]+\.[0-9]+"$' "$install"
has "nasm is pinned to a release" '^NASM_VERSION="[0-9]+\.[0-9]+\.[0-9]+"$' "$install"
for pin in MESON NINJA_LINUX_X64 NINJA_LINUX_ARM64 NINJA_MACOS NINJA_WINDOWS_X64 \
    CMAKE_LINUX_X64 CMAKE_LINUX_ARM64 CMAKE_MACOS CMAKE_WINDOWS_X64 \
    NASM_SOURCE NASM_MACOS NASM_WINDOWS_X64; do
    has "$pin has a sha256" "^${pin}_SHA256=\"[0-9a-f]{64}\"$" "$install"
done
lacks "no tool comes from a package manager" '(apt-get|brew|choco|uv tool) install' "$install"
has "a tool with the wrong sha256 is refused" 'does not have the pinned sha256' "$install"
has "build-avif.sh puts the pinned tools first on PATH" 'tools/bin:\$PATH' "$build"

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

# --fetch-only names no target, so it has to finish before the script asks which target it is
# building for. CI's install step runs it that way on every runner. Stub tools stand in for
# meson, ninja and cmake, and the two source folders are already there, so nothing downloads.
dav1d="$(sed -n 's/^DAV1D_VERSION="\(.*\)"$/\1/p' "$build")"
libavif="$(sed -n 's/^LIBAVIF_VERSION="v\(.*\)"$/\1/p' "$build")"
work="$repo/.scratch/avif-fetch-only-test"
rm -rf "$work"; mkdir -p "$work/renderer/scripts" "$work/stubs" \
    "$work/.scratch/avif/src/dav1d-$dav1d" "$work/.scratch/avif/src/libavif-$libavif"
cp "$build" "$work/renderer/scripts/build-avif.sh"
for tool in meson ninja cmake; do
    printf '#!/bin/sh\nexit 0\n' >"$work/stubs/$tool"
    chmod +x "$work/stubs/$tool"
done
if out="$(PATH="$work/stubs:$PATH" bash "$work/renderer/scripts/build-avif.sh" --fetch-only 2>&1)"; then
    pass "--fetch-only needs no target"
else
    fail "--fetch-only needs no target (it said: $out)"
fi
if PATH="$work/stubs:$PATH" bash "$work/renderer/scripts/build-avif.sh" --target nowhere --out "$work/out" >/dev/null 2>&1; then
    fail "a target nobody knows is refused"
else
    pass "a target nobody knows is refused"
fi
rm -rf "$work"

[[ $failures -eq 0 ]] || { echo "$failures failed"; exit 1; }
