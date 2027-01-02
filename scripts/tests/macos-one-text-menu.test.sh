#!/usr/bin/env bash
# The macOS window puts up one right-click menu, and it is the one Compose asks for.
#
# The fork's macOS window can put up a text edit menu of its own on a right click. Compose on
# this platform already answers a text field's or a selection's menu with the system's NSMenu,
# and an application that provides a menu of its own replaces that one. The window's own menu
# knows neither: on as well, a right click on a field would bring up two menus.
#
# So this checks that the renderer turns the window's menu off on every window it opens, and
# that Compose's path to the system's menu is the one turned on.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
macos="$repo_root/renderer/macos/src"
fail=0
fail() { echo "FAIL: $1"; fail=1; }

grep -q 'editMenuOnRightClick = false' "$macos/MacosWindowBackend.kt" ||
    fail "leaveRightClickMenuToCompose no longer turns the window's own menu off"
armed="$(grep -rn 'editMenuOnRightClick = true' "$macos" || true)"
[[ -z "$armed" ]] || fail "the renderer turns on the window's own text menu, which comes up beside Compose's: $armed"
# The single window is made in MacosRenderer.kt and the windows of several in
# MacosWindowBackend.kt, and no other file makes one.
makers="$(grep -rlE '(=|return) MacosWindow\(' "$macos" | sort | xargs -n1 basename | tr '\n' ' ')"
[[ "$makers" == "MacosRenderer.kt MacosWindowBackend.kt " ]] ||
    fail "windows are made in '$makers', which this check does not read"
for file in MacosRenderer.kt MacosWindowBackend.kt; do
    grep -qE '^[[:space:]]+[a-z]+\.leaveRightClickMenuToCompose\(\)' "$macos/$file" ||
        fail "$file makes a window and does not leave its right-click menu to Compose"
done
grep -q 'ComposeFoundationFlags.isNewContextMenuEnabled = true' "$macos/MacosRenderer.kt" ||
    fail "MacosRenderer.kt does not turn on Compose's path to the system's menu"

[[ "$fail" -eq 0 ]] || exit 1
echo "ok: one right-click menu on the macOS window, the one Compose asks for"
