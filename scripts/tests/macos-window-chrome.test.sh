#!/usr/bin/env bash
# The macOS window builds its title bar from MacosWindowChrome and the system's own shapes.
#
# The window itself is the Compose fork's (extended/window), which tests that it applies what
# it is given. This checks that the renderer decides the bar in one place and hands that
# decision to its window, and gives it no corner or button inset of its own.
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
native_entry="$repo_root/renderer/macos/src/MacosRenderer.kt"
shared_link="$repo_root/renderer/macos/src/shared/MacosWindowChrome.kt"
status=0

fail() { echo "FAIL: $1"; status=1; }

[[ -f "$native_entry" ]] || { echo "FAIL: $native_entry is missing"; exit 1; }

[[ -L "$shared_link" ]] || fail "the Kotlin/Native renderer does not link the shared MacosWindowChrome.kt"

grep -q 'MacosWindowChrome.of(' "$native_entry" || fail "the Kotlin/Native window does not ask MacosWindowChrome"
grep -q 'fullSizeContentView = chrome.fullSizeContentView' "$native_entry" \
    || fail "the Kotlin/Native window is not given the chrome MacosWindowChrome chose"
if grep -q 'buttonInset\|windowCornerRadius' "$native_entry"; then
    fail "the Kotlin/Native window is given its own corner or button inset, which stands inside the system's"
fi

[[ $status -eq 0 ]] && echo "the macOS window builds from one chrome description: ok"
exit $status
