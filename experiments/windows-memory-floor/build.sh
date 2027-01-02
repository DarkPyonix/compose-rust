#!/usr/bin/env bash
# Builds the steps of README.md: floor-c, floor-runtime, floor-skia and floor-compose.
#
# Usage: build.sh <output directory>
#
# Windows, Git Bash, after renderer/desktop/scripts/build-windows.sh --release in the same
# checkout: the Kotlin/Native compiler, the list of Compose klibs and the kit are the ones it
# left, so each step is linked from the same pieces an application is. cl.exe on PATH.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "$here/../../renderer" && pwd)"
source "$PROJECT_DIR/desktop/scripts/windows-konan.sh"
[[ "$host" == windows ]] || die "the steps are linked with MSVC, on Windows"
[[ $# -eq 1 ]] || die "usage: build.sh <output directory>"
mkdir -p "$1"
out="$(cd "$1" && pwd)"
kit="$PROJECT_DIR/build/windows"
libraries="$PROJECT_DIR/build/windows-logs/mingwX64-libraries.txt"
log="$PROJECT_DIR/build/windows-logs/mingwX64-build.log"
[[ -f "$kit/libcompose_rust_renderer.a" && -f "$libraries" ]] ||
    die "no renderer kit in $kit" "Run renderer/desktop/scripts/build-windows.sh --release first."
konanc="$(find_konanc)"
python="$(find_python)"
win() { cygpath -w "$1"; }

# The Compose compiler plugin the renderer was compiled with.
plugin="$(tr -d '\r' <"$log" | grep -oE -- '-Xplugin=[^ ]*compose-compiler-plugin[^ ]*\.jar' | head -1 || true)"
[[ -n "$plugin" ]] || die "no Compose compiler plugin in $log"

system_libraries=(kernel32 user32 gdi32 ole32 oleaut32 imm32 uiautomationcore d3d12 dxgi d3dcompiler
    dxguid dwrite usp10 fontsub windowscodecs opengl32 advapi32 shell32 bcrypt runtimeobject winmm
    ws2_32 dbghelp oldnames legacy_stdio_definitions)

# step <name> <Kotlin source> <with Skia: 0 or 1>
step() {
    local name="$1" source="$2" skia="$3" work="$out/$1.build"
    rm -rf "$work"
    mkdir -p "$work"
    {
        printf '%s\n' -produce static -target mingw_x64 -opt -opt-in kotlin.experimental.ExperimentalNativeApi
        if [[ "$skia" == 1 ]]; then
            echo "\"-Xplugin=$(cygpath -m "${plugin#-Xplugin=}")\""
            library_arguments "$libraries"
        fi
        echo "\"$(cygpath -m "$here/$source")\""
        echo "-o"
        echo "\"$(cygpath -m "$work/part")\""
    } > "$work/konanc.args"
    echo "== $name: konanc"
    "$konanc" "@$(cygpath -m "$work/konanc.args")" >"$work/konanc.log" 2>&1 ||
        { tail -40 "$work/konanc.log" >&2; die "konanc did not build $source"; }
    "$python" "$PROJECT_DIR/scripts/fix-mingw-objects.py" "$(cygpath -m "$work/libpart.a")"

    local link=("$(win "$work/libpart.a")")
    local piece
    for piece in gcc/libstdc++.a gcc/libgcc.a gcc/libgcc_eh.a gcc/libwinpthread.a native/mingw_bridge.obj; do
        link+=("$(win "$kit/$piece")")
    done
    if [[ "$skia" == 1 ]]; then
        link+=("$(win "$kit/native/embedded_icu.obj")")
        for piece in "$kit"/skiko/*.lib; do link+=("$(win "$piece")"); done
    fi
    for piece in "${system_libraries[@]}"; do link+=("$piece.lib"); done
    echo "== $name: link"
    (
        cd "$work"
        MSYS_NO_PATHCONV=1 cl /nologo /O2 /MT /DFLOOR_KOTLIN "/Fe$(win "$out/$name.exe")" "$(win "$here/floor.c")" \
            "${link[@]}" /link /NOLOGO "/WHOLEARCHIVE:$(win "$kit/native/dxc-windows-static-ucrt.lib")"
    ) >"$work/link.log" 2>&1 || { grep -E 'error|LNK' "$work/link.log" | head -40 >&2; die "$name did not link"; }
    rm -rf "$work"
}

echo "== floor-c: link"
mkdir -p "$out/c.build"
(cd "$out/c.build" && MSYS_NO_PATHCONV=1 cl /nologo /O2 /MT "/Fe$(win "$out/floor-c.exe")" "$(win "$here/floor.c")" \
    user32.lib gdi32.lib) || die "floor-c did not link"
rm -rf "$out/c.build"
step floor-runtime Runtime.kt 0
step floor-skia Skia.kt 1
step floor-compose Compose.kt 1
ls -la "$out"
