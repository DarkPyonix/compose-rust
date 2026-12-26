#!/usr/bin/env bash
# Links the Windows renderer's tests (renderer/windows/test) the way an application links the
# renderer, runs them, and fails when one fails or when any of them did not run.
#
# `kotlin test -m windows` cannot do this. It links a MinGW executable, and Skia and skiko's
# C++ half are MSVC libraries, so that link ends in undefined org_jetbrains_skia_* symbols. The
# tests take the road of the renderer itself instead (build-windows.sh):
#
#   1. The toolchain compiles the module and its tests, to two klibs.
#   2. konanc makes one static library of both. It has the compiler's test suites in it, and one
#      C function, compose_rust_renderer_tests_run, that runs them
#      (windows/test/WindowsTestEntryPoint.kt).
#   3. fix-mingw-objects.py rewrites that library for an MSVC link.
#   4. cl links it with a C main (windows/native/windows_test_main.c) and with everything else
#      the kit holds: the GCC runtime, the window's C, skiko's C++ half and Skia. The kit's own
#      renderer library stays out, because the tests' library already carries the renderer.
#   5. The executable runs, and the number of tests that passed has to be the number of @Test
#      functions in the sources. A suite the compiler left out would otherwise pass in silence.
#
# Runs on Windows from Git Bash, in a Visual Studio developer environment (cl.exe on PATH, with
# INCLUDE and LIB set).
#
# Needs: the kit build-windows.sh writes, without web content; Compose and skiko for mingwX64 in
# the local Maven repository (build-compose.sh --target mingwX64); python3.
#
# Usage: test-windows.sh [--release] [<kit>]
#   --release  compile the tests' library optimised (-opt); the default is a debug build with
#              assertions, as the toolchain tests every other renderer
#   <kit>      the kit to link beside; renderer/build/windows when not given
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
bash "$PROJECT_DIR/scripts/require-symlinks.sh"
source "$SCRIPT_DIR/windows-konan.sh"

compile_flags=(-g -ea)
kit="$PROJECT_DIR/build/windows"
while [[ $# -gt 0 ]]; do
    case "$1" in
        --release) compile_flags=(-opt) ;;
        -h|--help) sed -n '2,31p' "$0"; exit 0 ;;
        -*) die "unknown argument '$1'" "usage: test-windows.sh [--release] [<kit>]" ;;
        *) kit="$1" ;;
    esac
    shift
done

[[ "$host" == windows ]] || die "this links and runs a Windows executable and runs on Windows only"
command -v cl >/dev/null || die "cl.exe is not on PATH" "Run this from a Visual Studio developer environment."
PYTHON="$(find_python)"
[[ -d "$kit" ]] || die "no renderer kit at $kit" "Run renderer/desktop/scripts/build-windows.sh first."
kit="$(cd "$kit" && pwd)"
[[ ! -s "$kit/renderer.features" ]] || die "the kit at $kit was built with web content" \
    "Its window library needs the WebView2 loader, which these tests do not link." \
    "Build it without COMPOSE_RUST_WEBVIEW."

# Every library the Skia distribution carries, and the parts of Windows that Skia, the window
# and the Kotlin runtime call into: the lists compose-rust/build.rs links an application with,
# which scripts/tests/windows-renderer-tests-link.test.sh holds these two to. The last line of
# the second is what Rust's own standard library brings to an application's link.
skia_libraries=(
    skiko-bridges skresources skparagraph skia skia_ganesh_ext raw_ptr allocator_core
    allocator_base icu jsonreader skottie svg sksg skshaper skunicode_core skunicode_icu
    harfbuzz skcms libpng zlib libjpeg libwebp libwebp_sse41 wuffs expat d3d12allocator
    spirv_cross bentleyottmann
)
system_libraries=(
    user32 gdi32 ole32 oleaut32 imm32 uiautomationcore d3d12 dxgi d3dcompiler dxguid dwrite
    usp10 fontsub windowscodecs opengl32 advapi32 shell32 bcrypt runtimeobject winmm
    oldnames legacy_stdio_definitions
    kernel32 ntdll userenv ws2_32 dbghelp
)

link_arguments=()
for library in native/dxc-windows-native.lib native/dxc-windows-static-ucrt.lib; do
    [[ -f "$kit/$library" ]] || die "no $library in $kit" "Run renderer/desktop/scripts/build-windows.sh again."
    # Whole: nothing calls the ICU loader, the AVIF decoders' registration or the bridge's
    # initialiser by name, and a member nothing calls is one the linker leaves out.
    link_arguments+=("/WHOLEARCHIVE:$(cygpath -w "$kit/$library")")
done
for library in gcc/libstdc++.a gcc/libgcc.a gcc/libgcc_eh.a gcc/libwinpthread.a "${skia_libraries[@]/%/.lib}"; do
    [[ "$library" == gcc/* ]] || library="skiko/$library"
    [[ -f "$kit/$library" ]] || die "no $library in $kit" "Run renderer/desktop/scripts/build-windows.sh again."
    link_arguments+=("$(cygpath -w "$kit/$library")")
done
link_arguments+=("${system_libraries[@]/%/.lib}")

OUT_DIR="$PROJECT_DIR/build/windows-test"
LOG_DIR="$PROJECT_DIR/build/windows-test-logs"
rm -rf "$OUT_DIR" "$LOG_DIR"
mkdir -p "$OUT_DIR" "$LOG_DIR"

echo "==> publishing the fork's window modules"
"$PROJECT_DIR/scripts/publish-window.sh" > "$LOG_DIR/publish-window.log" 2>&1 ||
    { tail -60 "$LOG_DIR/publish-window.log" >&2; die "could not publish the fork's window modules" "Full log: $LOG_DIR/publish-window.log"; }

# 1. The two klibs. The tests' compile runs the module's own first, and stops short of the
# toolchain's link.
build_log="$LOG_DIR/build.log"
module_task="_windows_compileMingwX64Debug"
tests_task="_windows_compileMingwX64TestDebug"
forget_task "$module_task"
forget_task "$tests_task"
echo "==> kotlin task :windows:compileMingwX64TestDebug"
(cd "$PROJECT_DIR" && DXC_RETRY_LOG="$build_log" ./scripts/retry-resolution.sh \
    ./kotlin --log-level=debug task :windows:compileMingwX64TestDebug) >/dev/null ||
    { tail -80 "$build_log" >&2; die "the windows module's tests did not compile" "Full log: $build_log"; }
module_klib="$(task_klib "$module_task" windows.klib "$build_log")"
tests_klib="$(task_klib "$tests_task" windows_test.klib "$build_log")"
libraries_file="$LOG_DIR/libraries.txt"
resolved_klibs "$build_log" mingw_x64 "$libraries_file"
konanc="$(find_konanc)"

# 2. The static library. -Xinclude and not -library for the tests' klib: the compiler turns the
# @Test functions into suites only in the module it is compiling and in an included one, and
# the suites register themselves when the Kotlin runtime starts. There is no -generate-test-runner,
# which only chooses the `main` of a Kotlin program; this library has a C function for that.
# Including a klib also writes a C declaration for each public class in it, which is why the
# renderer itself is a plain library here.
output="$OUT_DIR/libcompose_rust_renderer_tests"
arguments="$LOG_DIR/konanc.args"
{
    printf '%s\n' -produce static -target mingw_x64 "${compile_flags[@]}" \
        -module-name compose_rust_renderer_tests
    echo "\"-Xinclude=$(tool_path "$tests_klib")\""
    echo "\"-library=$(tool_path "$module_klib")\""
    library_arguments "$libraries_file"
    echo "-o"
    echo "\"$(tool_path "$output")\""
} > "$arguments"
echo "==> konanc -produce static (mingw_x64, ${compile_flags[*]})"
"$konanc" "@$(tool_path "$arguments")" >"$LOG_DIR/konanc.log" 2>&1 ||
    { tail -60 "$LOG_DIR/konanc.log" >&2; die "konanc did not produce the tests' static library" "Full log: $LOG_DIR/konanc.log"; }
archive="$output.a"
[[ -f "$archive" ]] || die "konanc produced no $archive" "Full log: $LOG_DIR/konanc.log"

# 3. The rewrite. The kit's GCC runtime has had its own already.
"$PYTHON" "$PROJECT_DIR/scripts/fix-mingw-objects.py" "$(tool_path "$archive")"

# 4. The link. /MT, the static C runtime, because Skia, skiko's C++ half and the C++ standard
# library they name are built for it, so they link as they are; this is what an application built
# with +crt-static gets, and the kit's static-ucrt library is the part of the bridge that goes
# with it. The stack is the size the Host gives the thread it runs the renderer on: the 1 MB a
# Windows main thread has does not hold Compose's recursion.
echo "==> cl, beside $kit"
executable="$OUT_DIR/windows-renderer-tests.exe"
MSYS_NO_PATHCONV=1 cl /nologo /MT "/Fo$(cygpath -w "$OUT_DIR/windows_test_main.obj")" \
    "/Fe$(cygpath -w "$executable")" "$(cygpath -w "$PROJECT_DIR/windows/native/windows_test_main.c")" \
    /link /NOLOGO /INCREMENTAL:NO /SUBSYSTEM:CONSOLE /STACK:67108864 \
    "$(cygpath -w "$archive")" "${link_arguments[@]}" >"$LOG_DIR/link.log" 2>&1 ||
    { grep -E 'error|LNK[12][0-9]+' "$LOG_DIR/link.log" | head -60 >&2 || true
      die "the MSVC link of the tests failed" "Full log: $LOG_DIR/link.log"; }

# 5. The run. From its own directory, so nothing beside the sources is picked up by accident.
echo "==> $executable"
run_log="$LOG_DIR/run.log"
status=0
(cd "$OUT_DIR" && timeout 1200 "$executable") 2>&1 | tee "$run_log" || status=$?
[[ "$status" -ne 124 ]] || die "the tests did not end within 20 minutes" "The last [ RUN ] line above names the one that hung."
[[ "$status" -eq 0 ]] || die "the renderer's tests failed (exit $status)" \
    "With no [  FAILED  ] line above, the program died in the last test it started."

written="$(cat "$PROJECT_DIR"/windows/test/*.kt | grep -cE '^[[:space:]]*@Test([[:space:]]|$)' || true)"
passed="$(tr -d '\r' <"$run_log" | sed -n 's/^\[  PASSED  \] \([0-9][0-9]*\) tests\.$/\1/p' | tail -1)"
[[ "$written" -gt 0 ]] || die "no @Test function was found in $PROJECT_DIR/windows/test"
[[ "$passed" == "$written" ]] || die \
    "$written tests are written in windows/test and ${passed:-none} passed" \
    "The ones missing were ignored, or the compiler left their suites out of the library."
echo "ok    $passed Windows renderer tests passed in an MSVC executable"
