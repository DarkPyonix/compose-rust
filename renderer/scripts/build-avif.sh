#!/usr/bin/env bash
# Builds the AVIF decoder the renderer carries: dav1d and libavif at pinned versions, and the
# renderer's own `desktop/c/dxc_avif.c` against them, as static libraries for one target.
#
#   <out>/libdxc_avif.a   (dxc_avif.lib on Windows)   dxc_avif, libavif and dav1d in one
#   <out>/avif-sizes.txt                              what each part weighs, for the record
#
# The renderer's build scripts call this and put the library into the renderer's archive, so
# an application that links the renderer reads AVIF on a system that cannot: Linux, Windows
# without the AV1 extension, macOS before 13 and iOS before 16. Where the system can, the
# renderer asks it first and this is not used.
#
# Sources are cloned once into .scratch/avif/src and kept; builds go to .scratch/avif/build.
# Both are inside the repository, as everything this project makes is.
#
# Needs: git, a C compiler for the target, meson and ninja (dav1d), cmake (libavif), and
# nasm for an x86-64 target (dav1d's x86 assembly). Without nasm an x86-64 build stops and
# says so, rather than carrying a decoder several times slower than it should be.
#
# Usage: build-avif.sh --target <target> --out <dir>
#   targets: macos-arm64, ios-arm64, ios-simulator-arm64, linux-x64, linux-arm64, windows-x64
set -euo pipefail

DAV1D_VERSION="1.5.1"
LIBAVIF_VERSION="v1.3.0"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RENDERER_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_DIR="$(cd "$RENDERER_DIR/.." && pwd)"
WORK_DIR="$REPO_DIR/.scratch/avif"

die() {
    echo "error: $1" >&2
    shift
    local line
    for line in "$@"; do echo "       $line" >&2; done
    exit 1
}

target=""
out=""
while [[ $# -gt 0 ]]; do
    case "$1" in
        --target) target="${2:-}"; shift 2 ;;
        --out) out="${2:-}"; shift 2 ;;
        -h|--help) sed -n '2,22p' "$0"; exit 0 ;;
        *) die "unknown argument '$1'" "usage: build-avif.sh --target <target> --out <dir>" ;;
    esac
done
[[ -n "$target" && -n "$out" ]] || die "both --target and --out are needed" \
    "usage: build-avif.sh --target <target> --out <dir>"

for tool in git meson ninja cmake; do
    command -v "$tool" >/dev/null || die "$tool is not installed" \
        "The AVIF decoder is built from source with git, meson, ninja and cmake."
done

# What each target is compiled with. A cross file tells meson, a toolchain file tells cmake.
cc="cc"
ar="ar"
cpu=""
system=""
cflags=""
case "$target" in
    macos-arm64)
        cpu="aarch64"; system="darwin"; cflags="-arch arm64 -mmacosx-version-min=11.0" ;;
    ios-arm64)
        cpu="aarch64"; system="darwin"
        cc="xcrun --sdk iphoneos clang"
        cflags="-arch arm64 -miphoneos-version-min=15.0 -isysroot $(xcrun --sdk iphoneos --show-sdk-path)" ;;
    ios-simulator-arm64)
        cpu="aarch64"; system="darwin"
        cc="xcrun --sdk iphonesimulator clang"
        cflags="-arch arm64 -mios-simulator-version-min=15.0 -isysroot $(xcrun --sdk iphonesimulator --show-sdk-path)" ;;
    linux-x64)
        cpu="x86_64"; system="linux"; cflags="-fPIC" ;;
    linux-arm64)
        cpu="aarch64"; system="linux"; cflags="-fPIC"
        [[ "$(uname -m)" == "aarch64" ]] || { cc="aarch64-linux-gnu-gcc"; ar="aarch64-linux-gnu-ar"; } ;;
    windows-x64)
        # The renderer's Windows C is MSVC-mode clang (build-windows.sh), and so is this,
        # so the libraries link into the same MSVC executable.
        cpu="x86_64"; system="windows"; cc="clang-cl"; ar="llvm-lib" ;;
    *) die "unknown target '$target'" \
        "known: macos-arm64, ios-arm64, ios-simulator-arm64, linux-x64, linux-arm64, windows-x64" ;;
esac
if [[ "$cpu" == "x86_64" ]]; then
    command -v nasm >/dev/null || die "nasm is not installed" \
        "dav1d's x86-64 assembly needs it; without it the decoder is several times slower."
fi

# Sources, at the pinned versions, fetched once.
src="$WORK_DIR/src"
mkdir -p "$src"
if [[ ! -d "$src/dav1d-$DAV1D_VERSION" ]]; then
    git clone --quiet --depth 1 --branch "$DAV1D_VERSION" \
        https://code.videolan.org/videolan/dav1d.git "$src/dav1d-$DAV1D_VERSION"
fi
if [[ ! -d "$src/libavif-$LIBAVIF_VERSION" ]]; then
    git clone --quiet --depth 1 --branch "$LIBAVIF_VERSION" \
        https://github.com/AOMediaCodec/libavif.git "$src/libavif-$LIBAVIF_VERSION"
fi

build="$WORK_DIR/build/$target"
prefix="$build/prefix"
rm -rf "$build"
mkdir -p "$build" "$prefix" "$out"

# 1. dav1d, static, both bit depths: a 10-bit AVIF (HDR, and what many cameras write) is a
# picture like any other and is not refused.
cross="$build/meson-cross.txt"
{
    echo "[binaries]"
    printf "c = [%s]\n" "$(printf "'%s', " $cc | sed 's/, $//')"
    echo "ar = '$ar'"
    [[ "$cpu" == "x86_64" ]] && echo "nasm = 'nasm'"
    echo "[built-in options]"
    printf "c_args = [%s]\n" "$(printf "'%s', " $cflags | sed 's/, $//')"
    printf "c_link_args = [%s]\n" "$(printf "'%s', " $cflags | sed 's/, $//')"
    echo "[host_machine]"
    echo "system = '$system'"
    echo "cpu_family = '$cpu'"
    echo "cpu = '$cpu'"
    echo "endian = 'little'"
} >"$cross"
meson setup "$build/dav1d" "$src/dav1d-$DAV1D_VERSION" \
    --cross-file "$cross" \
    --prefix "$prefix" --libdir lib \
    --buildtype release --default-library static \
    -Denable_tools=false -Denable_tests=false -Denable_examples=false \
    -Dlogging=false >"$build/dav1d-setup.log"
ninja -C "$build/dav1d" install >"$build/dav1d-build.log"

# 2. libavif, static, reading only (no encoder), with dav1d as its decoder.
toolchain="$build/toolchain.cmake"
{
    case "$system" in
        darwin) echo "set(CMAKE_SYSTEM_NAME $([[ "$target" == ios-* ]] && echo iOS || echo Darwin))"
                echo "set(CMAKE_OSX_ARCHITECTURES arm64)" ;;
        linux) echo "set(CMAKE_SYSTEM_NAME Linux)"
               echo "set(CMAKE_SYSTEM_PROCESSOR $cpu)" ;;
        windows) echo "set(CMAKE_SYSTEM_NAME Windows)"
                 echo "set(CMAKE_SYSTEM_PROCESSOR AMD64)" ;;
    esac
    echo "set(CMAKE_C_COMPILER ${cc##* })"
    echo "set(CMAKE_C_FLAGS \"$cflags\")"
} >"$toolchain"
PKG_CONFIG_PATH="$prefix/lib/pkgconfig" cmake -S "$src/libavif-$LIBAVIF_VERSION" -B "$build/libavif" \
    -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$toolchain" \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_INSTALL_PREFIX="$prefix" \
    -DCMAKE_PREFIX_PATH="$prefix" \
    -DBUILD_SHARED_LIBS=OFF \
    -DAVIF_CODEC_DAV1D=SYSTEM \
    -DAVIF_LIBYUV=OFF \
    -DAVIF_LIBSHARPYUV=OFF \
    -DAVIF_LIBXML2=OFF \
    -DAVIF_BUILD_APPS=OFF \
    -DAVIF_BUILD_TESTS=OFF >"$build/libavif-setup.log"
ninja -C "$build/libavif" install >"$build/libavif-build.log"

# 3. The renderer's half, and one library of all three.
if [[ "$system" == "windows" ]]; then
    clang-cl /nologo /c /O2 /MD /Zl "/I$prefix/include" \
        "$RENDERER_DIR/desktop/c/dxc_avif.c" "/Fo$build/dxc_avif.obj"
    llvm-lib /nologo "/out:$out/dxc_avif.lib" "$build/dxc_avif.obj" \
        "$prefix/lib/avif.lib" "$prefix/lib/libdav1d.a"
    library="$out/dxc_avif.lib"
else
    # shellcheck disable=SC2086
    $cc $cflags -O2 -c -I"$prefix/include" \
        "$RENDERER_DIR/desktop/c/dxc_avif.c" -o "$build/dxc_avif.o"
    library="$out/libdxc_avif.a"
    rm -f "$library"
    if [[ "$system" == "darwin" ]]; then
        libtool -static -o "$library" "$build/dxc_avif.o" "$prefix/lib/libavif.a" "$prefix/lib/libdav1d.a"
    else
        {
            echo "create $library"
            echo "addmod $build/dxc_avif.o"
            echo "addlib $prefix/lib/libavif.a"
            echo "addlib $prefix/lib/libdav1d.a"
            echo "save"
            echo "end"
        } | "$ar" -M
    fi
fi

# What it weighs, before the application's linker drops what nothing reaches.
{
    echo "dav1d $DAV1D_VERSION, libavif $LIBAVIF_VERSION, $target"
    wc -c "$prefix"/lib/*dav1d* "$prefix"/lib/*avif* "$library" 2>/dev/null
} >"$out/avif-sizes.txt"
cat "$out/avif-sizes.txt"
echo "$library"
