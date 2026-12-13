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
# Source tarballs are fetched once into .scratch/avif/src, checked against their pinned
# sha256 and unpacked there; builds go to .scratch/avif/build.
# Both are inside the repository, as everything this project makes is.
#
# Needs: curl, tar, a C compiler for the target, meson and ninja (dav1d), cmake (libavif), and
# nasm for an x86-64 target (dav1d's x86 assembly). Without nasm an x86-64 build stops and
# says so, rather than carrying a decoder several times slower than it should be.
#
# Usage: build-avif.sh --target <target> --out <dir>
#        build-avif.sh --fetch-only     fetch and check the pinned sources, build nothing
#   targets: macos-arm64, macos-x64, ios-arm64, ios-simulator-arm64, linux-x64, linux-arm64, windows-x64
set -euo pipefail

# Pinned by tag and by the sha256 of the release tarball. A tarball that does not match is
# refused: what the renderer links is exactly what was reviewed. Moving a version means
# moving its checksum in the same change (scripts/tests/avif-pins.test.sh reads both).
DAV1D_VERSION="1.5.1"
DAV1D_URL="https://downloads.videolan.org/pub/videolan/dav1d/$DAV1D_VERSION/dav1d-$DAV1D_VERSION.tar.xz"
DAV1D_SHA256="401813f1f89fa8fd4295805aa5284d9aed9bc7fc1fdbe554af4292f64cbabe21"
LIBAVIF_VERSION="v1.3.0"
LIBAVIF_URL="https://github.com/AOMediaCodec/libavif/archive/refs/tags/$LIBAVIF_VERSION.tar.gz"
LIBAVIF_SHA256="0a545e953cc049bf5bcf4ee467306a2f113a75110edf59e61248873101cd26c1"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RENDERER_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_DIR="$(cd "$RENDERER_DIR/.." && pwd)"
WORK_DIR="$REPO_DIR/.scratch/avif"

# The pinned meson, ninja, cmake and nasm that .github/scripts/install-avif-tools.sh fetched,
# ahead of whatever the machine has, so a local build uses the same tools CI does.
if [[ -d "$WORK_DIR/tools/bin" ]]; then
    PATH="$WORK_DIR/tools/bin:$PATH"
    [[ -f "$WORK_DIR/tools/cmake-bin-path" ]] && PATH="$(cat "$WORK_DIR/tools/cmake-bin-path"):$PATH"
    export PATH
fi

die() {
    echo "error: $1" >&2
    shift
    local line
    for line in "$@"; do echo "       $line" >&2; done
    exit 1
}

# A step writes to a log of its own; when it fails, the end of that log is the reason, and
# it is shown here because nothing else says it.
step_failed() {
    tail -40 "$2" >&2 || true
    die "$1" "Full log: $2"
}

target=""
out=""
fetch_only=0
while [[ $# -gt 0 ]]; do
    case "$1" in
        --target) target="${2:-}"; shift 2 ;;
        --out) out="${2:-}"; shift 2 ;;
        --fetch-only) fetch_only=1; shift ;;
        -h|--help) sed -n '2,23p' "$0"; exit 0 ;;
        *) die "unknown argument '$1'" "usage: build-avif.sh --target <target> --out <dir>" ;;
    esac
done
[[ $fetch_only -eq 1 || ( -n "$target" && -n "$out" ) ]] || die "both --target and --out are needed" \
    "usage: build-avif.sh --target <target> --out <dir>"

for tool in curl tar meson ninja cmake; do
    command -v "$tool" >/dev/null || die "$tool is not installed" \
        "The AVIF decoder is built from source with meson, ninja and cmake;" \
        "CI installs them with .github/scripts/install-avif-tools.sh."
done

sha256_of() {
    if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi
}

# Fetches a tarball once, refuses it unless its sha256 is the pinned one, and unpacks it
# into <dir>, whose name the tarball's own top folder has.
fetch_pinned() {
    local url="$1" sha="$2" tarball="$3" dir="$4"
    [[ -d "$dir" ]] && return 0
    [[ -f "$tarball" ]] || curl -fsSL --retry 3 -o "$tarball" "$url" || die "could not download $url"
    local actual
    actual="$(sha256_of "$tarball")"
    if [[ "$actual" != "$sha" ]]; then
        rm -f "$tarball"
        die "$url does not have the pinned sha256" "expected $sha" "got      $actual"
    fi
    tar -xf "$tarball" -C "$(dirname "$dir")"
    [[ -d "$dir" ]] || die "$tarball did not unpack into $dir"
}

# Sources, at the pinned versions, fetched once. This comes before anything that needs a
# target: --fetch-only names none, because the sources are the same for all of them.
src="$WORK_DIR/src"
mkdir -p "$src"
fetch_pinned "$DAV1D_URL" "$DAV1D_SHA256" "$src/dav1d-$DAV1D_VERSION.tar.xz" "$src/dav1d-$DAV1D_VERSION"
fetch_pinned "$LIBAVIF_URL" "$LIBAVIF_SHA256" "$src/libavif-$LIBAVIF_VERSION.tar.gz" "$src/libavif-${LIBAVIF_VERSION#v}"
[[ $fetch_only -eq 1 ]] && exit 0

# What each target is compiled with. A cross file tells meson, a toolchain file tells cmake.
cc="cc"
ar="ar"
cpu=""
system=""
cflags=""
case "$target" in
    macos-arm64)
        cpu="aarch64"; system="darwin"; cflags="-arch arm64 -mmacosx-version-min=11.0" ;;
    macos-x64)
        # The GraalVM image on an Intel Mac (desktop/scripts/build-native.sh).
        cpu="x86_64"; system="darwin"; cflags="-arch x86_64 -mmacosx-version-min=11.0" ;;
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
        "known: macos-arm64, macos-x64, ios-arm64, ios-simulator-arm64, linux-x64, linux-arm64, windows-x64" ;;
esac
command -v "${cc%% *}" >/dev/null || die "${cc%% *} is not installed" \
    "It is the C compiler the AVIF decoder is built with for $target." \
    "Debian and Ubuntu, for linux-arm64 on another machine: apt-get install gcc-aarch64-linux-gnu"
if [[ "$cpu" == "x86_64" ]]; then
    command -v nasm >/dev/null || die "nasm is not installed" \
        "dav1d's x86-64 assembly needs it; without it the decoder is several times slower."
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
# On Windows every C object of the renderer is compiled for the static C runtime (/MT, as in
# build-windows.sh), and so are these two libraries and the renderer's half below. Code compiled
# for the DLL runtime (/MD, both build systems' default) calls the C library through import
# pointers, which an application that links the runtime statically does not have: its link
# stopped on libavif's lround and _time64. Code compiled for the static runtime links with
# either, so the application's build decides, as it does for the rest.
runtime_dav1d=()
runtime_avif=()
if [[ "$system" == "windows" ]]; then
    runtime_dav1d=(-Db_vscrt=mt)
    runtime_avif=(-DCMAKE_POLICY_DEFAULT_CMP0091=NEW -DCMAKE_MSVC_RUNTIME_LIBRARY=MultiThreaded)
fi
meson setup "$build/dav1d" "$src/dav1d-$DAV1D_VERSION" \
    --cross-file "$cross" \
    ${runtime_dav1d[@]+"${runtime_dav1d[@]}"} \
    --prefix "$prefix" --libdir lib \
    --buildtype release --default-library static \
    -Denable_tools=false -Denable_tests=false -Denable_examples=false \
    -Dlogging=false >"$build/dav1d-setup.log" 2>&1 || step_failed "dav1d did not configure" "$build/dav1d-setup.log"
ninja -C "$build/dav1d" install >"$build/dav1d-build.log" 2>&1 || step_failed "dav1d did not build" "$build/dav1d-build.log"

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
# dav1d is named by path, not searched for. For iOS cmake looks for libraries only inside the
# SDK, so libavif's search finds the pkg-config entry and then no library, and fails with
# "Cannot find dav1d". The one step 1 just installed is the only one this may link anyway.
PKG_CONFIG_PATH="$prefix/lib/pkgconfig" cmake -S "$src/libavif-${LIBAVIF_VERSION#v}" -B "$build/libavif" \
    -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$toolchain" \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_INSTALL_PREFIX="$prefix" \
    -DCMAKE_PREFIX_PATH="$prefix" \
    -DDAV1D_LIBRARY="$prefix/lib/libdav1d.a" \
    -DDAV1D_INCLUDE_DIR="$prefix/include" \
    ${runtime_avif[@]+"${runtime_avif[@]}"} \
    -DBUILD_SHARED_LIBS=OFF \
    -DAVIF_CODEC_DAV1D=SYSTEM \
    -DAVIF_LIBYUV=OFF \
    -DAVIF_LIBSHARPYUV=OFF \
    -DAVIF_LIBXML2=OFF \
    -DAVIF_BUILD_APPS=OFF \
    -DAVIF_BUILD_TESTS=OFF >"$build/libavif-setup.log" 2>&1 || step_failed "libavif did not configure" "$build/libavif-setup.log"
if [[ "$system" == "windows" ]]; then
    # Only the library, put in place by hand. libavif's install also builds one archive of
    # itself and its codecs, with `ar -M` whenever the compiler calls itself Clang; clang-cl
    # does, and its archiver is llvm-lib, which has no -M and writes nothing. Step 3 makes the
    # one archive the renderer links anyway, from this library and dav1d's.
    ninja -C "$build/libavif" avif >"$build/libavif-build.log" 2>&1 || step_failed "libavif did not build" "$build/libavif-build.log"
    mkdir -p "$prefix/lib" "$prefix/include"
    cp "$build/libavif/avif_internal.lib" "$prefix/lib/avif.lib"
    cp -R "$src/libavif-${LIBAVIF_VERSION#v}/include/avif" "$prefix/include/"
else
    ninja -C "$build/libavif" install >"$build/libavif-build.log" 2>&1 || step_failed "libavif did not build" "$build/libavif-build.log"
fi

# 3. The renderer's half, and one library of all three.
if [[ "$system" == "windows" ]]; then
    # MSYS_NO_PATHCONV, because Git Bash otherwise takes every MSVC option for a path (as in
    # build-windows.sh), "/I<dir>" among them, and the headers are not found. With it off
    # nothing is rewritten, so every path is given in the form the tools read.
    w() { cygpath -m "$1"; }
    MSYS_NO_PATHCONV=1 clang-cl /nologo /c /O2 /MT /Zl "/I$(w "$prefix/include")" \
        "$(w "$RENDERER_DIR/desktop/c/dxc_avif.c")" "/Fo$(w "$build/dxc_avif.obj")"
    MSYS_NO_PATHCONV=1 llvm-lib /nologo "/out:$(w "$out/dxc_avif.lib")" "$(w "$build/dxc_avif.obj")" \
        "$(w "$prefix/lib/avif.lib")" "$(w "$prefix/lib/libdav1d.a")"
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
