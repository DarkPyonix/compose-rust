#!/usr/bin/env bash
# renderer_entry.c defines no window function for a desktop that lacks the real one, and the
# GraalVM image chooses its window while it is built.
#
# A function that does nothing on the desktops without the real one lets an image link while
# it names another desktop's window, and turns a missing function into one that quietly does
# nothing. The image only names another desktop's window when the window is chosen at run
# time (a check on os.name), so both halves are checked here.
set -euo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
# Overridable so the test can be pointed at a broken copy to see it fail.
entry_c="${ENTRY_C:-$repo/renderer/desktop/c/renderer_entry.c}"
entry_kt="${ENTRY_KT:-$repo/renderer/desktop/src/RendererEntryPoints.kt}"
src="$repo/renderer/desktop/src"
failures=0
fail() { echo "  FAIL: $*" >&2; failures=$((failures + 1)); }

echo "renderer entry stand-ins"

# The window functions renderer_entry.c may define, and the one desktop each is defined on.
# dxc_set_window_material is not a window's: it records the application's answer on every
# desktop, and the macOS window reads it.
allowed="dxc_set_window_material:all dxc_win32_window_zoomed:_WIN32"

# Which platform guard is open at each window function definition: the innermost #ifdef or
# #ifndef on a platform macro, with #else flipping it.
definitions="$(awk '
    function platform(name) { return name == "_WIN32" || name == "__APPLE__" || name == "__linux__" }
    /^[ \t]*#[ \t]*ifdef[ \t]/  { n = $2; depth++; guard[depth] = platform(n) ? n : ""; next }
    /^[ \t]*#[ \t]*ifndef[ \t]/ { n = $2; depth++; guard[depth] = platform(n) ? "!" n : ""; next }
    /^[ \t]*#[ \t]*if[ \t]/     { depth++; guard[depth] = ""; next }
    /^[ \t]*#[ \t]*else/        { g = guard[depth]; if (g ~ /^!/) guard[depth] = substr(g, 2); else if (g != "") guard[depth] = "!" g; next }
    /^[ \t]*#[ \t]*endif/       { depth--; next }
    /^static[ \t]/ { next }
    /^[a-zA-Z_][a-zA-Z0-9_ *]*[ *]dxc_[a-z0-9_]*\(/ && !/;[ \t]*$/ {
        name = $0; sub(/\(.*/, "", name); sub(/.*[ *]/, "", name)
        g = "all"; for (i = depth; i >= 1; i--) if (guard[i] != "") { g = guard[i]; break }
        print name ":" g
    }
' "$entry_c")"

for definition in $definitions; do
    case " $allowed " in
        *" $definition "* | *" ${definition%%:*}:all "*) ;;
        *) fail "renderer_entry.c defines ${definition%%:*} under '${definition#*:}'; a window function belongs to its own desktop's C, and a desktop without it must not reach it" ;;
    esac
done

# A body that only discards its arguments and answers a constant is a stand-in, whatever its name.
standins="$(awk '
    /^static[ \t]/ { next }
    /^[a-zA-Z_][a-zA-Z0-9_ *]*[ *][a-z_][a-z0-9_]*\(.*\)[ \t]*\{[ \t]*$/ {
        name = $0; sub(/\(.*/, "", name); sub(/.*[ *]/, "", name); body = 1; trivial = 1; next
    }
    body && /^\}/ { if (trivial) print name; body = 0; next }
    body {
        line = $0; gsub(/[ \t]/, "", line)
        if (line == "" || line ~ /^\(void\)[a-z_0-9]*;$/ || line ~ /^return-?[0-9]+;$/ || line == "return;") next
        trivial = 0
    }
' "$entry_c")"
for name in $standins; do
    fail "renderer_entry.c's $name does nothing but discard its arguments and answer a constant"
done

# The window is chosen while the image is built.
for platform in MACOS WINDOWS LINUX; do
    grep -qE "Platform\.includedIn\(Platform\.$platform::class\.java\)" "$entry_kt" ||
        fail "RendererEntryPoints.kt no longer asks Platform.includedIn for $platform"
done
for triple in isMac:runAppKitWindow:AppKitWindow isWindows:runWin32Window:Win32Window isLinux:runX11Window:X11Window; do
    flag="${triple%%:*}" rest="${triple#*:}"
    run="${rest%%:*}" window="${rest#*:}"
    grep -qE "val $flag = Platform\.includedIn\(" "$entry_kt" ||
        fail "$flag in RendererEntryPoints.kt is not Platform.includedIn"
    # The call sits inside the block its flag opens, before any other block closes it.
    awk -v flag="$flag" -v run="$run" '
        $0 ~ "if \\(" flag "\\) \\{" { open = 1; next }
        open && $0 ~ run "\\(" { found = 1 }
        open && /^        \}/ { open = 0 }
        END { exit found ? 0 : 1 }
    ' "$entry_kt" || fail "$run is not called inside 'if ($flag)' in RendererEntryPoints.kt"
    callers="$(grep -rl "$run(" "$src" --include='*.kt' | grep -v '/RendererEntryPoints.kt$' |
        grep -v "/$window.kt$" || true)"
    [ -z "$callers" ] || fail "$run is called outside RendererEntryPoints.kt: $callers"
done
# A check on os.name may name the platform in a message; it may not choose anything.
code_lines() { grep -vE '^[ \t]*(//|\*|/\*)' "$entry_kt"; }
if code_lines | grep -E 'os\.name' | grep -vE 'val platform = System\.getProperty\("os\.name", ""\)' >/dev/null ||
    code_lines | grep -E '\bplatform\.(startsWith|contains|lowercase|equals)|when \(platform\)' >/dev/null; then
    fail "RendererEntryPoints.kt chooses by os.name at run time again"
fi

# Another desktop's window module is reached from its own window file only. The macOS window
# borrows Win32Frames, a reentrancy guard with no C behind it, and the popup menu adapters are
# one class per desktop, each constructed only by its own window. Win32MediaTransport.kt is the
# Win32 window's way to the media transport controls, and only Win32Window.kt calls into it.
check_module() {
    local module="$1"
    shift
    local found
    found="$(grep -rl "org\.thisisthepy\.compose\.window\.graalvm\.$module\." "$src" --include='*.kt' || true)"
    for file in $found; do
        local ok=0 allowed_file
        for allowed_file in "$@"; do
            [ "$(basename "$file")" = "$allowed_file" ] && ok=1
        done
        [ "$ok" = 1 ] || fail "$(basename "$file") imports the graalvm-$module window module, which only its own window may reach"
    done
}
check_module macos AppKitWindow.kt GraalBlockingOsMenus.kt
check_module linux X11Window.kt
check_module windows Win32Window.kt Win32MediaTransport.kt GraalBlockingOsMenus.kt AppKitWindow.kt
transport_callers="$(grep -rlE 'installWin32MediaTransport\(|receiveWin32Visibility\(' "$src" --include='*.kt' |
    grep -vE '/(Win32Window|Win32MediaTransport)\.kt$' || true)"
[ -z "$transport_callers" ] || fail "the Win32 media transport is reached from outside the Win32 window: $transport_callers"
if grep -nE 'graalvm\.windows\.[A-Za-z]' "$src/AppKitWindow.kt" | grep -v 'graalvm\.windows\.Win32Frames$' >/dev/null; then
    fail "AppKitWindow.kt reaches more of the Windows window module than Win32Frames"
fi

if [ "$failures" -ne 0 ]; then
    exit 1
fi
echo "  ok: no stand-ins, and the window is chosen while the image is built"
