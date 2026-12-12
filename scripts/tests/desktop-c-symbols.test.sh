#!/usr/bin/env bash
# Every C symbol a desktop's renderer image names, answered by that desktop's C.
#
# The image is told which window it opens while it is built (Platform.includedIn in
# RendererEntryPoints.kt), so each desktop's image reaches its own window's Kotlin and the
# shared Kotlin, and never another desktop's. Each desktop's C therefore has to answer the
# shared names and its own window's names, and nothing else. A desktop that answers another
# desktop's name with a function that does nothing hides a real gap, so renderer_entry.c holds
# none (renderer-entry-standins.test.sh).
#
# This is checked here rather than left to the build because of how it fails. On macOS the
# linker is told to look names up at load time, so a missing one links and the image runs;
# on Linux a shared object does the same. On Windows it is not a warning, it is a DLL that
# does not link, and nobody sees that until a Windows machine tries. Three branches landed
# with the same hole for exactly that reason.
set -euo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
# The AppKit and X11 windows, their C and the @CFunction declarations that reach it, are the
# Compose fork's graalvm modules at the pinned commit. The Windows window's C is the fork's
# windows-shared module; its @CFunction declarations are still this renderer's.
source "$repo/scripts/tests/fork-window.sh"
fork_window_or_skip "$repo"
src="$repo/renderer/desktop/src"
fork_src="$fork_window/graalvm"
scripts="$repo/renderer/desktop/scripts"
failures=0

echo "desktop C symbols"

# The Host's own exports are left out. Those are the application's, resolved when it
# loads the renderer, and no C file here defines them or should.
names_in() {
    grep -ho '@CFunction("[a-z0-9_]*")' "$@" |
        sed 's/@CFunction("\(.*\)")/\1/' | grep -v '^compose_rust_host_' | sort -u || true
}
# One window file per desktop; every other file is reached by all three images.
macos_window="$src/AppKitWindow.kt"
windows_window="$src/Win32Window.kt"
linux_window="$src/X11Window.kt"
for window in "$macos_window" "$windows_window" "$linux_window"; do
    [ -f "$window" ] || { echo "  FAIL: $window is gone; this test reads each desktop's window from it" >&2; exit 1; }
done
shared_files="$(grep -rl '@CFunction("' "$src" --include='*.kt' |
    grep -vxF -e "$macos_window" -e "$windows_window" -e "$linux_window" || true)"
declared="$(names_in $shared_files)"
[ -n "$declared" ] || { echo "  FAIL: no shared @CFunction declarations found at all" >&2; exit 1; }
macos_own="$(names_in "$macos_window")"
windows_own="$(names_in "$windows_window")"
linux_own="$(names_in "$linux_window")"

# What the fork's wrappers declare, which only their own desktop's C has to answer in full.
fork_names() {
    grep -rho '@CFunction("[a-z0-9_]*")' "$fork_src/$1" --include='*.kt' |
        sed 's/@CFunction("\(.*\)")/\1/' | sort -u
}
macos_fork_names="$(fork_names graalvm-macos)"
linux_fork_names="$(fork_names graalvm-linux)"
# The Windows wrapper's media controls are left out: nothing in the renderer reaches them, and the
# Windows build does not compile their C (win32_media_controls.c).
windows_fork_names="$(grep -ho '@CFunction("[a-z0-9_]*")' "$fork_src/graalvm-windows" -r --include='*.kt' \
    --exclude='Win32MediaControls.kt' | sed 's/@CFunction("\(.*\)")/\1/' | sort -u)"
# The loop every desktop's window runs, which each desktop's C answers for its own window.
loop_names="dxc_native_window_open dxc_native_window_size dxc_native_frame_begin
dxc_native_frame_end dxc_native_poll_event dxc_native_pump dxc_native_window_closed
dxc_native_set_cursor dxc_native_set_accessibility dxc_native_install_menu
dxc_native_set_frame_callback"
declared="$(printf '%s\n' $declared $loop_names | sort -u)"

# Which C files each desktop compiles, read from its own build script rather than listed
# again here, so that adding a file to a build is not a way of quietly failing this.
macos_files="$(grep -ho 'c/[a-z0-9_]*\.[mc]' "$scripts/build-native.sh" | sort -u)
$fork_window/graalvm/graalvm-macos/native/appkit_window.m
$fork_window/graalvm/graalvm-macos/native/appkit_accessibility.h
$fork_window/graalvm/graalvm-macos/native/appkit_native_views.h"
linux_files="$(grep -ho 'c/[a-z0-9_]*\.[mc]' "$scripts/build-native-linux.sh" | sort -u)
$fork_window/graalvm/graalvm-linux/c/x11_window.c
$fork_window/linux-shared/c/x11_native_views.c"
windows_files="$(grep -ho 'c[/\\][a-z0-9_]*\.[mc]' "$scripts/build-native-windows.ps1" |
    tr '\\' '/' | sort -u)
$fork_window/windows-shared/c/win32_window.c
$fork_window/windows-shared/c/win32_notifications.c"

# What one desktop's compiler sees of a file: the lines inside conditionals that hold on
# that desktop. Only the platform macros are known (`_WIN32`, `__APPLE__`, `__linux__`);
# a condition on anything else keeps both of its branches, which can only make this test
# report a duplicate it should not, never hide a missing definition. Without this a
# function written once per platform under `#ifdef _WIN32` / `#else` counted twice.
for_desktop() {
    local macro="$1" file="$2"
    awk -v want="$macro" '
        function known(name) { return name == "_WIN32" || name == "__APPLE__" || name == "__linux__" }
        # Each open conditional: 1 = its live branch is this one, 0 = not, 2 = unknown.
        function live(   i) { for (i = 1; i <= depth; i++) if (state[i] == 0) return 0; return 1 }
        function cond(text,   name, neg) {
            neg = 0
            if (text ~ /^!/) { neg = 1; sub(/^![ \t]*/, "", text) }
            if (text ~ /^defined[ \t]*\(/) { sub(/^defined[ \t]*\([ \t]*/, "", text); sub(/[ \t]*\).*$/, "", text) }
            else if (text ~ /^defined[ \t]+/) { sub(/^defined[ \t]+/, "", text); sub(/[ \t].*$/, "", text) }
            else return 2
            if (!known(text)) return 2
            return neg ? (text != want) : (text == want)
        }
        /^[ \t]*#[ \t]*ifdef[ \t]/  { n = $0; sub(/^[ \t]*#[ \t]*ifdef[ \t]+/, "", n); sub(/[ \t].*$/, "", n)
                                       depth++; state[depth] = known(n) ? (n == want) : 2; taken[depth] = state[depth]; next }
        /^[ \t]*#[ \t]*ifndef[ \t]/ { n = $0; sub(/^[ \t]*#[ \t]*ifndef[ \t]+/, "", n); sub(/[ \t].*$/, "", n)
                                       depth++; state[depth] = known(n) ? (n != want) : 2; taken[depth] = state[depth]; next }
        /^[ \t]*#[ \t]*if[ \t]/     { c = $0; sub(/^[ \t]*#[ \t]*if[ \t]+/, "", c)
                                       depth++; state[depth] = cond(c); taken[depth] = state[depth]; next }
        /^[ \t]*#[ \t]*elif[ \t]/   { c = $0; sub(/^[ \t]*#[ \t]*elif[ \t]+/, "", c)
                                       if (taken[depth] == 1) state[depth] = 0
                                       else { state[depth] = (taken[depth] == 2) ? 2 : cond(c); if (state[depth] != 0) taken[depth] = state[depth] }
                                       next }
        /^[ \t]*#[ \t]*else/         { state[depth] = (taken[depth] == 2) ? 2 : (taken[depth] == 1 ? 0 : 1); next }
        /^[ \t]*#[ \t]*endif/        { depth--; next }
        live() { print }
    ' "$file"
}

check() {
    local desktop="$1" macro="$2" own="$3"
    shift 3
    local files=""
    for relative in "$@"; do
        case "$relative" in
            /*) files="$files $relative" ;;
            *) files="$files $repo/renderer/desktop/$relative" ;;
        esac
    done
    [ -n "$files" ] || { echo "  FAIL: no C files read for $desktop" >&2; failures=$((failures + 1)); return; }
    local missing="" duplicated=""
    for symbol in $declared $own; do
        # A definition, not a mention: the name after a return type at the start of a
        # line, which is how every one of these files writes them. A prototype, which ends
        # in a semicolon, is a mention.
        local defined
        # Ending in `|| true`, because a symbol nothing defines is what this is looking
        # for and grep answers that with a failure the shell would otherwise exit on.
        defined=0
        for file in $files; do
            [ -f "$file" ] || continue
            local count
            count="$(for_desktop "$macro" "$file" |
                grep -E "^[a-zA-Z_][a-zA-Z0-9_ *]*[ *]$symbol\(" | grep -Evc '\)[ \t]*;[ \t]*$' || true)"
            defined=$((defined + count))
        done
        [ -n "$defined" ] || defined=0
        if [ "$defined" -eq 0 ]; then
            missing="$missing $symbol"
        elif [ "$defined" -gt 1 ]; then
            duplicated="$duplicated $symbol"
        fi
    done
    if [ -n "$missing" ] || [ -n "$duplicated" ]; then
        [ -n "$missing" ] && echo "  FAIL: $desktop defines nothing for:$missing" >&2
        [ -n "$duplicated" ] && echo "  FAIL: $desktop defines twice:$duplicated" >&2
        failures=$((failures + 1))
    else
        echo "  ok: $desktop answers every name once"
    fi
}

check macOS __APPLE__ "$macos_fork_names $macos_own" $macos_files
check Linux __linux__ "$linux_fork_names $linux_own" $linux_files
check Windows _WIN32 "$windows_fork_names $windows_own" $windows_files

# Names only one other desktop's window has. The Windows image must name none of them: each is
# a function the Win32 window's C does not define, reached only if another window's Kotlin
# came into the image.
appkit_only="$(printf '%s\n' $macos_own | grep '^dxc_appkit_' || true)"
x11_only="dxc_native_pump_fds dxc_native_set_focus dxc_native_take_focus_dirty
dxc_native_set_text_factor_for dxc_native_window_begin_drag_at"
windows_reached="$(printf '%s\n' $declared $windows_fork_names $windows_own | sort -u)"
leaked=""
for name in $appkit_only $x11_only; do
    printf '%s\n' $windows_reached | grep -qx "$name" && leaked="$leaked $name"
done
if [ -n "$leaked" ]; then
    echo "  FAIL: the Windows image reaches names only another window has:$leaked" >&2
    failures=$((failures + 1))
else
    echo "  ok: the Windows image reaches no AppKit or X11 name"
fi

if [ "$failures" -ne 0 ]; then
    echo "  $failures of 3 desktops would not link" >&2
    exit 1
fi
echo "  ok: $(echo "$declared" | wc -l | tr -d ' ') symbols across 3 desktops"
