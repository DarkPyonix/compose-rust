#!/usr/bin/env bash
# Verifies that the Windows renderer wires Chrome.FullSize to
# dxc_native_window_configure_app_caption, provides LocalWindowDrag via
# dxc_native_window_begin_drag, and follows the theme colour scheme via
# dxc_native_window_set_color_scheme.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
CALLS="$ROOT/renderer/windows/src/Win32Calls.kt"
WIN="$ROOT/renderer/windows/src/Win32Window.kt"
SINGLE="$ROOT/renderer/windows/src/WindowsRenderer.kt"
MULTI="$ROOT/renderer/windows/src/WindowsMultiWindow.kt"

grep -q 'dxc_native_window_configure_app_caption' "$CALLS" || { echo "FAIL: Win32Calls.kt missing dxc_native_window_configure_app_caption"; exit 1; }
grep -q 'dxc_native_window_begin_drag' "$CALLS" || { echo "FAIL: Win32Calls.kt missing dxc_native_window_begin_drag"; exit 1; }
grep -q 'configureAppCaption(config.chrome == Chrome.FullSize)' "$WIN" || { echo "FAIL: Win32Window.openOf missing configureAppCaption"; exit 1; }
grep -q 'configureAppCaption(appCaption)' "$WIN" || { echo "FAIL: Win32Window.open missing configureAppCaption"; exit 1; }
grep -q 'fun beginDrag()' "$WIN" || { echo "FAIL: Win32Window missing beginDrag()"; exit 1; }
# Both window paths provide the drag through WindowsPlatformLocals, whose drag goes through the
# windowsWindowDrag seam (the multi-window check swaps it) and defaults to Win32Window.beginDrag.
grep -q 'LocalWindowDrag provides { windowsWindowDrag(window) }' "$SINGLE" || { echo "FAIL: WindowsRenderer.kt missing LocalWindowDrag"; exit 1; }
grep -q 'windowsWindowDrag: (Win32Window) -> Unit = { it.beginDrag() }' "$SINGLE" || { echo "FAIL: windowsWindowDrag does not default to beginDrag"; exit 1; }
grep -q 'setWindowColorScheme(' "$SINGLE" || { echo "FAIL: WindowsRenderer.kt missing setWindowColorScheme"; exit 1; }
[ "$(grep -c 'WindowsPlatformLocals(window' "$MULTI")" -ge 2 ] || { echo "FAIL: WindowsMultiWindow.kt does not provide LocalWindowDrag in both chromes"; exit 1; }

echo "ok    the Windows renderer wires Chrome.FullSize app caption, LocalWindowDrag, and colour scheme"
