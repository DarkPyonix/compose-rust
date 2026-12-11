#!/usr/bin/env bash
# The Linux live resize check has to find the application's window every time, or it fails
# for a reason that has nothing to do with resizing. Two things made that search depend on
# luck, and both are read out of the script here, which needs no display.
#
# The manager and the application were started together, so whether the window was mapped
# before or after openbox took the screen changed from run to run. The application has to
# start only after the manager has set _NET_SUPPORTING_WM_CHECK.
#
# The search fell back to the first visible window with any name. The window the check opens
# has no title, so that fallback could never find it, only some other window. The window is
# found by the process that owns it, and only that way.
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
script="$repo_root/.github/scripts/linux-live-resize.sh"
status=0
fail() { echo "FAIL: $1"; status=1; }

[[ -f "$script" ]] || { echo "FAIL: $script is missing"; exit 1; }
bash -n "$script" || fail "the script does not parse"

line_of() { grep -n -- "$1" "$script" | head -1 | cut -d: -f1; }
manager_wait="$(line_of '_NET_SUPPORTING_WM_CHECK 2>')"
app_start="$(line_of 'DXC_EDGE_MARK=1 "\$@"')"
if [[ -z "$manager_wait" ]]; then
    fail "the script does not wait for the window manager to take the screen"
elif [[ -z "$app_start" ]] || ((app_start < manager_wait)); then
    fail "the application starts before the script has waited for the window manager"
fi

grep -q 'xdotool search --pid "\$app"' "$script" ||
    fail "the window is not looked up by the process that owns it"
if grep -q -- "--name" "$script"; then
    fail "the window is still looked up by name, which an untitled window does not have"
fi

if ((status == 0)); then
    echo "ok    the live resize check waits for openbox and finds the window by its process"
fi
exit "$status"
