#!/usr/bin/env bash
# Static checks that every renderer build links an AVIF decoder.
#
# AVIF reads on every target: the Kotlin/Native renderers (macOS, iOS, Linux, Windows) carry
# libavif and dav1d in their archive, the GraalVM native images (macOS, Linux, Windows) link
# them beside `c/dxc_avif_graal.c`, and Windows adds WIC's decoder. A build script that drops
# one of these still builds, and the picture then fails only at run time, so this reads the
# scripts instead. Nothing here builds.

set -uo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$script_dir/../.." && pwd)"
scripts="$repo/renderer/desktop/scripts"

failures=0
pass() { echo "ok   - $1"; }
fail() { echo "FAIL - $1"; failures=$((failures + 1)); }
has() { if grep -Eq -- "$2" "$3"; then pass "$1"; else fail "$1"; fi; }

for script in build-macos.sh build-ios.sh build-linux.sh build-windows.sh; do
    has "$script builds the bundled decoder" 'scripts/build-avif\.sh" --target' "$scripts/$script"
    has "$script puts it into the renderer's archive" 'avif/(lib)?dxc_avif\.(a|lib)' "$scripts/$script"
done
has "build-windows.sh carries WIC's decoder" 'dxc_wic_avif\.obj' "$scripts/build-windows.sh"

for script in build-native.sh build-native-linux.sh; do
    has "$script (GraalVM) builds the bundled decoder" 'scripts/build-avif\.sh" --target' "$scripts/$script"
    has "$script (GraalVM) links the slots" 'NativeLinkerOption=\$obj/dxc_avif_graal\.o' "$scripts/$script"
    has "$script (GraalVM) links libavif and dav1d" 'NativeLinkerOption=\$obj/avif/libdxc_avif\.a' "$scripts/$script"
done
ps1="$scripts/build-native-windows.ps1"
has "build-native-windows.ps1 (GraalVM) builds the bundled decoder" 'build-avif\.sh.*--target windows-x64' "$ps1"
has "build-native-windows.ps1 (GraalVM) compiles the slots" 'dxc_avif_graal' "$ps1"
has "build-native-windows.ps1 (GraalVM) carries WIC's decoder" 'dxc_wic_avif' "$ps1"
has "build-native-windows.ps1 (GraalVM) links libavif and dav1d" '\$AvifLibrary' "$ps1"

# Nothing refers to an entry of the C runtime's initialiser table, and clang leaves a static
# nobody refers to out of the object, so the decoder would never be registered.
for source in desktop/c/dxc_avif.c windows/native/dxc_wic_avif.c windows/native/mingw_bridge.c; do
    has "$source puts an entry in the initialiser table" '^__declspec\(allocate\("\.CRT\$XCU"\)\) ' "$repo/renderer/$source"
    if grep -Eq 'allocate\("\.CRT\$XCU"\)\) static' "$repo/renderer/$source"; then
        fail "$source keeps its entry when nothing refers to it"
    else
        pass "$source keeps its entry when nothing refers to it"
    fi
done
has "build-windows.sh checks the entries are in the library" 'dxc_avif_install_entry' "$scripts/build-windows.sh"

has "the slots keep their names through the Kotlin/Native link" 'DXC_AVIF_SLOT dxc_image_decode_fn dxc_avif_bundled_decode' "$repo/renderer/desktop/c/avif.def"
has "build-macos.sh checks the archive exports the slots" 'does not export the AVIF slot' "$scripts/build-macos.sh"
has "the GraalVM image installs its decoders" 'installGraalAvif\(\)' "$repo/renderer/desktop/src/RendererEntryPoints.kt"
has "the static renderers name the anchor, so the decoder is kept" 'dxc_avif_anchor' "$repo/renderer/staticlib/src/IosEntryPoints.kt"
has "the anchor is called from the entry point" 'keepBundledAvif\(\)' "$repo/renderer/staticlib/src/IosEntryPoints.kt"
has "the JVM dev shell reports why it cannot read AVIF" 'JVM development shell has none' "$repo/renderer/desktop/src/renderer/AnimatedImage.kt"

[[ $failures -eq 0 ]] || { echo "$failures failed"; exit 1; }
