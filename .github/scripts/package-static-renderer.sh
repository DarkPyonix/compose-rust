#!/usr/bin/env bash
# Usage: .github/scripts/package-static-renderer.sh <renderer build directory> <target> <version> <output directory>
#
# Packages a static renderer build as the release artifact the crate's build script
# downloads:
#
#   <output>/compose-rust-renderer-v<version>-<target>.tar.gz
#   <output>/compose-rust-renderer-v<version>-<target>.tar.gz.sha256
#
# and inside the tarball:
#
#   lib/libcompose_rust_renderer.a        what an application links
#   include/libcompose_rust_renderer_api.h
#   schema-hash.txt                         the schema the renderer was generated from
#   renderer-tree.txt                       the git tree of renderer/ it was built from
#   renderer.version         the crate version it is for
#
# windows-x64 is the kit root as build-windows.sh writes renderer/build/windows, which the
# Host's build script reads (compose-rust/build.rs), so nothing is under lib/ or include/:
#
#   libcompose_rust_renderer.a, libcompose_rust_renderer_api.h, schema-hash.txt,
#   renderer-tree.txt, renderer.version, and
#   gcc/*.a                                 the GCC runtime the renderer object carries
#   native/*.lib                            the Win32 window, the MinGW bridge, the embedded
#                                           ICU loader, and the bridge for a static UCRT
#   skiko/*.lib                             skiko's C++ half and Skia, MSVC
#
#   <renderer build directory>  what build-macos.sh or build-linux.sh wrote
#                               (renderer/build/macos, build/linux, ...)
#   <target>                    macos-aarch64, linux-x64, linux-arm64 or windows-x64, and
#                               each of them with -webview for the renderer built with web
#                               content (COMPOSE_RUST_WEBVIEW=1), which is what the Host's
#                               build script asks for under its `webview` feature
#   <version>                   the crate version, without a leading v
#
# The name, the checksum file and the version file are the ones build/renderer_dir.rs reads,
# so this is the one place they are written for a static renderer.
#
# Every asset is checked against the variant its name says before it is packaged. The build
# directory's renderer.features has to agree with the name, and the archive's symbols, read
# with nm, have to agree too: one without web content names no webview code and refers to no
# webview library, and one with web content carries the toolkit's webview host. A renderer
# that fails either is not released.
set -euo pipefail

if [[ $# -ne 4 ]]; then
    echo "usage: $0 <renderer build directory> <target> <version> <output directory>" >&2
    exit 2
fi

fail() {
    echo "error: $1" >&2
    shift
    for line in "$@"; do echo "       $line" >&2; done
    exit 1
}

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
build_dir="$1"
target="$2"
version="${3#v}"
out="$4"

case "$target" in
    macos-aarch64|linux-x64|linux-arm64|windows-x64) webview=off ;;
    macos-aarch64-webview|linux-x64-webview|linux-arm64-webview|windows-x64-webview) webview=on ;;
    *) fail "no static renderer is packaged for '$target'" \
        "known: macos-aarch64, linux-x64, linux-arm64, windows-x64, each also with -webview" ;;
esac
# The system the asset is for, without the variant.
platform="${target%-webview}"
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+([-+].*)?$ ]] || fail "'$3' is not a crate version"

archive="$build_dir/libcompose_rust_renderer.a"
header="$build_dir/libcompose_rust_renderer_api.h"
hash="$build_dir/schema-hash.txt"
for file in "$archive" "$header" "$hash"; do
    [[ -f "$file" ]] || fail "no $(basename "$file") in $build_dir" \
        "Build the renderer first: renderer/desktop/scripts/build-macos.sh or build-linux.sh."
done

# The pieces of the Windows kit beyond the archive, header and schema hash. Listed by
# name, so a kit that lost one fails here and not in an application's link.
windows_kit=(
    gcc/libstdc++.a gcc/libgcc.a gcc/libgcc_eh.a gcc/libwinpthread.a
    native/dxc-windows-native.lib native/dxc-windows-static-ucrt.lib
    skiko/skiko-bridges.lib skiko/skia.lib
)
if [[ "$platform" == windows-x64 ]]; then
    for file in "${windows_kit[@]}"; do
        [[ -f "$build_dir/$file" ]] || fail "no $file in $build_dir" \
            "Build the renderer first: renderer/desktop/scripts/build-windows.sh writes the whole kit."
    done
fi

# Which variant the build directory holds, as the renderer build wrote it.
features="$build_dir/renderer.features"
[[ -f "$features" ]] || fail "no renderer.features in $build_dir" \
    "Every renderer build script writes it; rebuild with this checkout's scripts."
if grep -qx webview "$features"; then built=on; else built=off; fi
if [[ "$built" != "$webview" ]]; then
    if [[ "$webview" == on ]]; then
        fail "$target asks for the renderer with web content, but $build_dir was built without it" \
            "Build it again with COMPOSE_RUST_WEBVIEW=1."
    else
        fail "$target asks for the renderer without web content, but $build_dir was built with it" \
            "Build it again without COMPOSE_RUST_WEBVIEW."
    fi
fi
# The WebView2 loader is part of a Windows kit with web content and of no other.
if [[ "$platform" == windows-x64 ]]; then
    loader="$build_dir/native/WebView2LoaderStatic.lib"
    if [[ "$webview" == on && ! -f "$loader" ]]; then
        fail "no native/WebView2LoaderStatic.lib in $build_dir" \
            "A Windows renderer with web content links WebView2 through it."
    fi
    if [[ "$webview" == off && -f "$loader" ]]; then
        fail "$build_dir is a Windows kit without web content but holds native/WebView2LoaderStatic.lib" \
            "An application linking it would carry the WebView2 loader it never asked for."
    fi
fi
# shellcheck source=../../renderer/scripts/webview-variant.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)/renderer/scripts/webview-variant.sh"
webview_variant_check_archive "$archive" "$webview" || fail "$target does not hold the renderer its name says"

name="compose-rust-renderer-v$version-$target"
mkdir -p "$out"
out="$(cd "$out" && pwd)"
staging="$out/$name.staging"
rm -rf "$staging"
if [[ "$platform" == windows-x64 ]]; then
    mkdir -p "$staging"
    cp "$archive" "$header" "$staging/"
else
    mkdir -p "$staging/lib" "$staging/include"
    cp "$archive" "$staging/lib/"
    cp "$header" "$staging/include/"
fi
cp "$hash" "$staging/schema-hash.txt"
# The renderer/ tree, from the checkout the renderer was built in. One schema can carry several
# renderers, and the crate's build script takes a renderer only when it says the tree the crate
# was published with. CI's generated-files check keeps the file equal to renderer/'s tree.
cp "$repo_root/compose-rust/renderer-tree.txt" "$staging/renderer-tree.txt"
# What the renderer was built with (a line `webview` for web content), which the Host's build
# script compares with its own `webview` feature.
cp "$features" "$staging/renderer.features"
# The WebView2 SDK's static loader, which only a renderer with web content carries.
if [[ "$platform" == windows-x64 && "$webview" == on ]]; then
    mkdir -p "$staging/native"
    cp "$build_dir/native/WebView2LoaderStatic.lib" "$staging/native/"
fi
echo "$version" > "$staging/renderer.version"
if [[ "$platform" == windows-x64 ]]; then
    for file in "${windows_kit[@]}"; do
        mkdir -p "$staging/$(dirname "$file")"
        cp "$build_dir/$file" "$staging/$file"
    done
    # Any further library the kit holds in those directories (skia ships several .lib files).
    for dir in gcc native skiko; do
        for file in "$build_dir/$dir"/*.a "$build_dir/$dir"/*.lib; do
            [[ -f "$file" && ! -e "$staging/$dir/$(basename "$file")" ]] || continue
            cp "$file" "$staging/$dir/"
        done
    done
fi

# COPYFILE_DISABLE keeps macOS tar from adding ._ resource fork entries to the archive.
COPYFILE_DISABLE=1 tar -czf "$out/$name.tar.gz" -C "$staging" .
rm -rf "$staging"

# From inside the output directory, so the checksum file names the artifact without a
# path, which is how the release's checksums read and how the build script reads them.
(
    cd "$out"
    if command -v shasum >/dev/null; then
        shasum -a 256 "$name.tar.gz" > "$name.tar.gz.sha256"
    else
        sha256sum "$name.tar.gz" > "$name.tar.gz.sha256"
    fi
    cat "$name.tar.gz.sha256"
)
ls -la "$out/$name.tar.gz"
