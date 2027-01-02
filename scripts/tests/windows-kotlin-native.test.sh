#!/usr/bin/env bash
# The Kotlin/Native Windows renderer: the module, what it reaches by name, and the kit an
# MSVC link is handed.
#
# None of it can be compiled from here. The module needs Compose and skiko built for
# mingwX64 and published locally first, and what it produces is linked by an MSVC linker on
# Windows; both are the CI job's to do (.github/workflows/windows-static.yml). What is left is
# the wiring, and the wiring is where this renderer fails without saying so: a Compose module
# the build does not publish is an unresolvable coordinate an hour into a build, and a C name
# the Kotlin calls that no linked object defines is an undefined symbol at the very end of it.
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
renderer="$repo_root/renderer"
project="$renderer/project.yaml"
module="$renderer/windows/module.yaml"
staticlib="$renderer/staticlib-windows/module.yaml"
compose_script="$renderer/scripts/build-compose.sh"
# The window's C is the Compose fork's windows-shared module, at the commit build-compose.sh pins.
source "$repo_root/scripts/tests/fork-window.sh"
fork_window_or_skip "$repo_root"
window_c_dir="$fork_window/windows-shared/c"

red=0
fail() {
    echo "fail: $1"
    red=1
}

for file in "$project" "$module" "$staticlib" "$compose_script"; do
    [[ -f "$file" ]] || fail "missing $file"
done
(( red == 0 )) || exit 1

# ---------------------------------------------------------------------------
# The module, and the one platform it is for.
# ---------------------------------------------------------------------------

grep -Eq '^ +- windows$' "$project" ||
    fail "project.yaml does not list the windows module, so nothing builds it"
grep -Eq '^ +- staticlib-windows$' "$project" ||
    fail "project.yaml does not list staticlib-windows, so the Host has no symbols to link"
grep -Fq 'platforms: [ mingwX64 ]' "$module" ||
    fail "the windows module does not declare mingwX64"
grep -Fq 'mavenLocal' "$module" ||
    fail "the windows module does not read the local Maven repository, which is the only place Compose for this target is"
[[ "$(readlink "$renderer/staticlib-windows/src/WindowsEntryPoints.kt")" == "../../staticlib/src/IosEntryPoints.kt" ]] ||
    fail "staticlib-windows does not share the entry points every other Kotlin/Native renderer uses"

for source in "$renderer"/windows/src/*.kt; do
    if grep -q 'org\.graalvm' "$source"; then
        fail "$(basename "$source") names GraalVM, which a Kotlin/Native module has not got"
    fi
done

# ---------------------------------------------------------------------------
# One copy of the interpreter, reached the way the other platforms reach it.
# ---------------------------------------------------------------------------

while IFS= read -r shared; do
    name="$(basename "$shared")"
    [[ -L "$renderer/windows/src/shared/$name" ]] ||
        fail "windows/src/shared/$name is not a symlink, so the module holds a second copy of the interpreter or does not compile"
done < <(find "$renderer/macos/src/shared" -maxdepth 1 -name '*.kt')
while IFS= read -r source; do
    [[ -L "$source" ]] || fail "windows/src/shared/$(basename "$source") is a copy rather than a symlink"
    [[ -e "$source" ]] || fail "windows/src/shared/$(basename "$source") points at nothing"
done < <(find "$renderer/windows/src/shared" -maxdepth 1 -name '*.kt')

# The Host is found through the executable's export table here, not dlsym.
grep -q 'GetProcAddress' "$renderer/windows/src/HostSymbolLookup.kt" ||
    fail "the windows module does not look the Host up with GetProcAddress"
[[ -L "$renderer/windows/src/HostSymbolLookup.kt" ]] &&
    fail "windows/src/HostSymbolLookup.kt is a link to the dlsym one, which Windows has not got"

# ---------------------------------------------------------------------------
# Every Compose module this target is given is one the build script publishes.
# ---------------------------------------------------------------------------

asked="$(grep -oE 'org\.thisisthepy\.compose\.[a-z0-9]+:[a-z0-9-]+-mingwx64:[^ ]+' "$module" | sort -u)"
[[ -n "$asked" ]] || fail "the windows module asks for no Compose module by its mingwx64 coordinate"
# The fork publishes mingwX64 through its own publish-local.sh like every other target, so what
# this module may name is every module of the fork's list, all at the version the pin publishes.
compose_as="$(sed -n 's/^COMPOSE_AS="\(.*\)"$/\1/p' "$compose_script")"
while IFS= read -r coordinate; do
    version="${coordinate##*:}"
    [[ "$version" == "$compose_as" ]] ||
        fail "the windows module asks for ${coordinate%:*} at $version, and the pin publishes $compose_as"
done <<< "$asked"
grep -q 'org\.jetbrains\.compose\.' "$module" &&
    fail "the windows module still names a JetBrains Compose coordinate, which the fork no longer publishes for mingwX64"
awk '/^    mingwX64\)/ { inside = 1; next } inside && /;;/ { exit } inside' "$compose_script" |
    grep >/dev/null -c 'publish_targets=(mingwX64)' || fail "build-compose.sh does not publish mingwX64 through the fork's publish-local.sh"

# The Windows pin has to be one with the skiko build in it, and the script has to run that
# build before Compose, which resolves skiko from the local repository.
grep -Eq '^MINGW_REVISION="[0-9a-f]{40}"$' "$compose_script" ||
    fail "build-compose.sh pins no commit for the Windows build"
grep -q 'extended/skiko/build-skiko-mingw.sh' "$compose_script" ||
    fail "build-compose.sh does not build skiko for mingwX64 before Compose"

# ---------------------------------------------------------------------------
# A machine with no graphics card draws only when asked to.
# ---------------------------------------------------------------------------

# A hosted runner has no card, only Windows' software adapter. The window takes a hardware
# adapter where one makes a device and the software one otherwise, without being asked, so
# nothing has to opt in and no variable chooses.
window_c="$window_c_dir/win32_window.c"
grep -q 'dxc_adapter_choice(hardware_devices) == DXC_ADAPTER_WARP' "$window_c" ||
    fail "win32_window.c does not fall back to the software adapter when no hardware one makes a device"
grep -q 'EnumWarpAdapter' "$window_c" ||
    fail "win32_window.c never takes the software adapter"
! grep -q 'DXC_D3D12_WARP' "$window_c" ||
    fail "win32_window.c still reads DXC_D3D12_WARP, the switch the one adapter choice replaced"

# ---------------------------------------------------------------------------
# Every C name the Kotlin calls is defined by a C file the build links.
# ---------------------------------------------------------------------------

# Called by symbol name, so nothing checks them until the MSVC link at the very end, and
# there a missing one is an unresolved external naming a Kotlin mangling nobody wrote.
build_script="$renderer/desktop/scripts/build-windows.sh"
if [[ ! -f "$build_script" ]]; then
    fail "missing $build_script"
else
    c_files=()
    while IFS= read -r path; do
        c_files+=("$path")
    done < <(grep -oE '^compile "\$(c_dir|PROJECT_DIR)/[^"]+\.c"' "$build_script" |
        sed -E "s#^compile \"\\\$c_dir/#$window_c_dir/#; s#^compile \"\\\$PROJECT_DIR/#$renderer/#; s#\"\$##")
    if [[ "${#c_files[@]}" -eq 0 ]]; then
        fail "build-windows.sh compiles no C file of ours"
    fi
    for file in "${c_files[@]}"; do
        [[ -f "$file" ]] || fail "build-windows.sh compiles $file, which is not there"
    done
    called="$(grep -rhoE '@SymbolName\("[a-z0-9_]+"\)' "$renderer/windows/src" |
        sed -E 's/@SymbolName\("(.*)"\)/\1/' | sort -u)"
    for symbol in $called; do
        defined="$(cat "${c_files[@]}" 2>/dev/null | grep -cE "^[a-zA-Z_][a-zA-Z0-9_ *]*[ *]$symbol\(" || true)"
        [[ "$defined" -eq 1 ]] ||
            fail "$symbol is called from windows/src and defined $defined times in what build-windows.sh compiles"
    done
fi

# ---------------------------------------------------------------------------
# The native image's objects are compiled for the C runtime the image links.
# ---------------------------------------------------------------------------

# native-image links the DLL runtime, and the JDK's static libraries say so. Run 49114498739
# stopped at LNK2038: win32_direct_manipulation.obj, compiled with cl.exe's default, recorded
# the static one.
compiles="$(grep -c -- '& cl\.exe /nologo /c ' "$renderer/desktop/scripts/build-native-windows.ps1" || true)"
with_md="$(grep -c -- '& cl\.exe /nologo /c /O2 /MD ' "$renderer/desktop/scripts/build-native-windows.ps1" || true)"
[[ "$compiles" -gt 0 && "$compiles" == "$with_md" ]] ||
    fail "build-native-windows.ps1 compiles $compiles objects and $with_md of them for the DLL runtime (/MD)"

# ---------------------------------------------------------------------------
# Every source of the window's own that win32_window.c calls into is compiled and linked.
# ---------------------------------------------------------------------------

# win32_window.c reaches the window's other C and C++ files through their headers. One that
# no build compiles links nothing until the very end: run 48726437673 stopped at the MSVC link
# on six unresolved dxc_dm_* functions, because win32_direct_manipulation.cpp, new in the
# pinned fork, was compiled by neither the static kit nor the native image.
native_image_script="$renderer/desktop/scripts/build-native-windows.ps1"
while IFS= read -r header; do
    stem="${header%.h}"
    for ext in c cpp; do
        source_file="$window_c_dir/$stem.$ext"
        [[ -f "$source_file" ]] || continue
        grep -Eq "^compile \"\\\$c_dir/$stem\.$ext\"" "$build_script" ||
            fail "win32_window.c includes $header and build-windows.sh does not compile $stem.$ext"
        # The archive is written by an llvm-ar script: from its "create" line to the "-M" that runs it.
        grep -q "$stem.obj" <(sed -n '/echo "create dxc-windows-native.lib"/,/"\$llvm_ar" -M/p' "$build_script") ||
            fail "build-windows.sh compiles $stem.$ext and leaves it out of dxc-windows-native.lib"
        grep -q "\"$stem.$ext\"" "$native_image_script" ||
            fail "win32_window.c includes $header and build-native-windows.ps1 does not compile $stem.$ext"
    done
done < <(grep -oE '^#include "win32_[a-z_]+\.h"' "$window_c_dir/win32_window.c" | sed -E 's/^#include "(.*)"$/\1/' | sort -u)

# ---------------------------------------------------------------------------
# The Host links what the script leaves, by the names the script gives it.
# ---------------------------------------------------------------------------

host_build="$repo_root/compose-rust/build.rs"
grep -q 'DXC_WINDOWS_NATIVE_LIB' "$host_build" ||
    fail "the Host's build script never reads DXC_WINDOWS_NATIVE_LIB, so nothing links the Windows renderer"
grep -q 'static:+verbatim=libcompose_rust_renderer.a' "$host_build" ||
    fail "the Host does not link libcompose_rust_renderer.a by its exact name; MSVC would look for a .lib"
# Whole, or the ICU loader and the bridge's initialiser, which nothing calls by name, are
# left out and the application dies in Skia's paragraph builder.
grep -q 'static:+whole-archive,+verbatim=dxc-windows-native.lib' "$host_build" ||
    fail "the Host does not link dxc-windows-native.lib whole"
grep -q 'dxc-windows-native.lib' "$build_script" ||
    fail "build-windows.sh does not write the dxc-windows-native.lib the Host links"
# The Skia the fork's skiko build takes for Windows (extended/skiko/build-skiko-mingw.sh) keeps
# Ganesh, which skiko's bridges make every GPU context and render target with, in a library of
# its own, and its skia.lib calls Chromium's partition_alloc for raw_ptr. Each is copied into
# the kit with the rest and is an unresolved external in every application the Host does not
# name it for (run 48726437673: 21 of them). partition_alloc's clock reads timeGetTime.
for library in skia_ganesh_ext raw_ptr allocator_core allocator_base; do
    grep -Eq "^ +\"$library\",$" "$host_build" ||
        fail "the Host does not link $library.lib, which the pinned fork's Skia keeps out of skia.lib"
done
grep -Eq '^ +"winmm",$' "$host_build" ||
    fail "the Host does not link winmm, whose timeGetTime partition_alloc calls"
# The application is not asked for any build setting: the Host decides the C runtime, from
# its build script and from directives in its own object, and an application that set
# +crt-static itself still links (with the bridge's import pointers).
grep -q 'include!("build/windows_crt.rs")' "$host_build" ||
    fail "the Host's build script does not decide the Windows C runtime"
grep -q 'windows_crt_linked_in' "$repo_root/compose-rust/src/boundary.rs" ||
    fail "the Host's object carries no C runtime directives, so an application would have to set them"
grep -q 'dxc-windows-static-ucrt.lib' "$build_script" ||
    fail "build-windows.sh does not write the bridge a statically linked UCRT needs"
grep -q '^unset RUSTFLAGS' "$repo_root/scripts/check-windows-consumer.sh" ||
    fail "check-windows-consumer.sh does not clear RUSTFLAGS, so it cannot show an application needs none"
grep -Eq '^build "\$fixture/Cargo.toml" shared$' "$repo_root/scripts/check-windows-consumer.sh" ||
    fail "check-windows-consumer.sh does not build the consumer with nothing set first"

# build-windows.sh compiles the entry points with konanc itself, outside Amper, so the opt-ins
# the module declares for them reach that call only if the script repeats each one. One left
# out is a compile error in the entry points, and the kit job publishes nothing.
entry_module="$repo_root/renderer/staticlib-windows/module.yaml"
while IFS= read -r marker; do
    grep -q -- "-opt-in $marker" "$build_script" ||
        fail "build-windows.sh's konanc call lacks -opt-in $marker, which staticlib-windows/module.yaml declares"
done < <(sed -n '/^    optIns:/,/^[^ #]/p' "$entry_module" | sed -n 's/^      - \([A-Za-z0-9_.]*\)$/\1/p')
[[ -n "$(sed -n '/^    optIns:/,/^[^ #]/p' "$entry_module" | sed -n 's/^      - \([A-Za-z0-9_.]*\)$/\1/p')" ]] ||
    fail "no opt-in was read from staticlib-windows/module.yaml, so the check above checks nothing"

# The job that runs build-windows.sh names its image. windows-latest moves to a newer Visual
# Studio by itself, and that one's C++ library refused the clang Kotlin/Native brings, so the
# kit stopped building with no change here.
static_workflow="$repo_root/.github/workflows/windows-static.yml"
renderer_job="$(sed -n '/^  renderer:$/,/^  consumer:$/p' "$static_workflow")"
grep -q 'build-windows.sh' <<< "$renderer_job" ||
    fail "the renderer job of windows-static.yml no longer runs build-windows.sh, so the image check reads the wrong job"
grep -Eq '^    runs-on: windows-20[0-9]{2}$' <<< "$renderer_job" ||
    fail "the job that runs build-windows.sh does not name a Windows image by its year"

# The CI job is the only place this renderer runs on Windows; a hosted runner has no graphics
# card, and the window takes the software adapter there by itself. The gate has to run it.
consumer_check="$repo_root/scripts/check-windows-consumer.sh"
grep -q 'dumpbin' "$consumer_check" ||
    fail "check-windows-consumer.sh does not read which DLLs the executable needs"
grep -q 'windows-static.yml' "$repo_root/.github/workflows/test-native-renderer.yml" ||
    fail "the native renderer workflow does not run the Windows static renderer job"

if (( red == 0 )); then
    echo "ok    the windows module is declared, shares the interpreter and asks for what is published"
fi
exit $red
