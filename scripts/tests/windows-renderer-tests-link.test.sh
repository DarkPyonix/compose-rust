#!/usr/bin/env bash
# The Windows renderer's tests are linked by renderer/desktop/scripts/test-windows.sh the way an
# application links the renderer. The link and the run need Windows; what can go wrong without
# either is here: the two lists of libraries drifting apart from the ones the Host's build
# script links, the C function the tests are started by, the job losing the kit or the compiler,
# and the reading of the toolchain's log both Windows scripts share.
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
scripts="$repo_root/renderer/desktop/scripts"
script="$scripts/test-windows.sh"
shared="$scripts/windows-konan.sh"
workflow="$repo_root/.github/workflows/test-windows-renderer.yml"
entry="$repo_root/renderer/windows/test/WindowsTestEntryPoint.kt"
main="$repo_root/renderer/windows/native/windows_test_main.c"
red=0
fail() {
    echo "fail: $1"
    red=1
}

for file in "$script" "$shared" "$workflow" "$entry" "$main"; do
    [[ -f "$file" ]] || fail "missing ${file#"$repo_root"/}"
done
(( red == 0 )) || exit 1

# ---------------------------------------------------------------------------
# The libraries are the ones an application links.
# ---------------------------------------------------------------------------

list() { sed -n "/^$1=(\$/,/^)\$/p" "$script" | sed '1d;$d' | tr -s ' ' '\n' | grep . | sort; }
# The names link_windows_native lists one a line, and the two MSVC spellings it names apart.
host_libraries="$({
    sed -n '/^fn link_windows_native/,/^}/p' "$repo_root/compose-rust/build.rs" |
        sed -nE 's/^ +"([a-z0-9_-]+)",$/\1/p'
    sed -n '/^fn link_windows_native/,/^}/p' "$repo_root/compose-rust/build.rs" |
        sed -nE 's/.*rustc-link-lib=([a-z_]+)"\);$/\1/p'
} | sort)"
# What Rust's standard library brings to an application's link, and a C program names itself.
rust_libraries="$(printf '%s\n' kernel32 ntdll userenv ws2_32 dbghelp)"
ours="$({ list skia_libraries; list system_libraries; } | sort)"
expected="$(printf '%s\n%s\n' "$host_libraries" "$rust_libraries" | sort)"
[[ "$(grep -c . <<< "$host_libraries")" -gt 40 ]] ||
    fail "few libraries were read out of build.rs, so the comparison below compares nothing"
if [[ "$ours" != "$expected" ]]; then
    fail "test-windows.sh and compose-rust/build.rs link different libraries (< the tests, > the Host):"
    diff <(echo "$ours") <(echo "$expected") | grep '^[<>]'
fi
# The kit carries those libraries and no others. skiko's own half is copied apart from Skia's.
built="$({ echo skiko-bridges; sed -n '/^skia_libraries=($/,/^)$/p' "$scripts/build-windows.sh" |
    sed '1d;$d' | tr -s ' ' '\n' | grep .; } | sort)"
[[ "$built" == "$(list skia_libraries)" ]] || {
    fail "build-windows.sh puts other Skia libraries in the kit (<) than an application links (>):"
    diff <(echo "$built") <(list skia_libraries) | grep '^[<>]'
}
# What no renderer reaches stays out: Skia's Lottie player and the backends it is not drawn with.
for unused in skottie sksg jsonreader dawn graphite; do
    if grep -q "$unused" <<< "$built"; then fail "the Windows kit carries $unused, which nothing uses"; fi
done
for library in native/dxc-windows-native.lib native/dxc-windows-static-ucrt.lib \
    gcc/libstdc++.a gcc/libgcc.a gcc/libgcc_eh.a gcc/libwinpthread.a; do
    grep -Fq "$library" "$script" || fail "test-windows.sh does not link the kit's $library"
done
stack="$(sed -n 's/^const UI_THREAD_STACK_BYTES: usize = \([0-9]*\) \* 1024 \* 1024;$/\1/p' "$repo_root/compose-rust/src/boundary.rs")"
[[ -n "$stack" ]] && grep -Fq "/STACK:$((stack * 1024 * 1024)) " "$script" ||
    fail "the tests' stack is not the size the Host gives the renderer's thread"

# ---------------------------------------------------------------------------
# The tests are in the library, and something in C starts them.
# ---------------------------------------------------------------------------

grep -Fq -- '-Xinclude=$(tool_path "$tests_klib")' "$script" ||
    fail "test-windows.sh does not include the tests' klib; as a plain library its suites are left out"
grep -Fq 'fix-mingw-objects.py' "$script" || fail "test-windows.sh does not rewrite the tests' library for an MSVC link"
symbol="$(sed -n 's/^@CName("\(.*\)")$/\1/p' "$entry")"
[[ -n "$symbol" ]] || fail "WindowsTestEntryPoint.kt exports no C function"
grep -Eq "^int $symbol\(int argc, void \*argv\);$" "$main" ||
    fail "windows_test_main.c does not declare ${symbol:-the exported function} as WindowsTestEntryPoint.kt has it"
grep -Fq 'return testLauncherEntryPoint(' "$entry" || fail "the exported function does not return what the test runner returns"
grep -Fq '[[ "$passed" == "$written" ]]' "$script" ||
    fail "test-windows.sh does not compare the tests that passed with the tests that are written"

# ---------------------------------------------------------------------------
# The job runs it, with the kit and the MSVC tools.
# ---------------------------------------------------------------------------

grep -Fq 'renderer/desktop/scripts/test-windows.sh --release renderer/build/windows' "$workflow" ||
    fail "test-windows-renderer.yml does not run test-windows.sh on the kit, compiled as the kit is"
for artifact in compose-mingwx64 windows-static-renderer-kit; do
    grep -Fq "name: $artifact" "$workflow" || fail "test-windows-renderer.yml does not download $artifact"
done
grep -Fq 'vcvars64.bat' "$workflow" || fail "test-windows-renderer.yml does not enter the Visual Studio environment"

# ---------------------------------------------------------------------------
# The shared part reads a log the toolchain writes, as Windows writes it.
# ---------------------------------------------------------------------------

mkdir -p "$repo_root/.scratch"
work="$(mktemp -d "$repo_root/.scratch/windows-konan.XXXXXX")"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/build/tasks/_windows_compilemingwX64TestDebug"
touch "$work/build/tasks/_windows_compilemingwX64TestDebug/windows_test.klib"
printf '%s\r\n' \
    'DEBUG Native metadata compilation args: ' '-target=linux_x64' '-library=/m2/other.klib' \
    'DEBUG Native metadata compilation args: ' '-target=mingw_x64' '-library=/m2/b.klib' '-library=/m2/a.klib' \
    'DEBUG Native metadata compilation args: ' '-target=mingw_x64' '-library=/m2/b.klib' \
    '-library=D:\w\build\tasks\_windows_compileMingwX64Debug\windows.klib' \
    '-library=D:\w\build\generated\windows\avif.klib' 'INFO done' '-library=/m2/after.klib' > "$work/build.log"
(
    set -euo pipefail
    PROJECT_DIR="$work"
    source "$shared"
    resolved_klibs "$work/build.log" mingw_x64 "$work/libraries.txt"
    # Any case: the toolchain chooses how it capitalises a platform.
    task_klib _windows_compileMingwX64TestDebug windows_test.klib "$work/build.log" > "$work/klib.txt"
    forget_task _windows_compileMingwX64TestDebug
) || fail "windows-konan.sh stopped on a log it should read"
[[ "$(LC_ALL=C sort "$work/libraries.txt" 2>/dev/null)" == "$(printf '%s\n' /m2/a.klib /m2/b.klib 'D:\w\build\generated\windows\avif.klib')" ]] ||
    fail "the klibs read from the log are not the target's own, each once, without the project's task outputs: $(cat "$work/libraries.txt" 2>/dev/null)"
[[ "$(cat "$work/klib.txt" 2>/dev/null)" == */windows_test.klib ]] || fail "the klib of a task was not found"
[[ ! -e "$work/build/tasks/_windows_compilemingwX64TestDebug" ]] || fail "a task's old output was not removed"
if (PROJECT_DIR="$work"; source "$shared"; task_klib _none none.klib "$work/build.log") >/dev/null 2>&1; then
    fail "a klib that is not there was reported as found"
fi

(( red == 0 )) && echo "ok    the Windows renderer's tests link what an application links, and are started and counted"
exit $red
