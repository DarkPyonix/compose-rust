#!/usr/bin/env bash
# The Windows renderer draws through one window: the fork's C file, the resize decisions in it,
# asked for the way the C expects.
#
# win32_window.c decides how a size change is drawn (CPU frames copied in, or GPU frames), and
# the renderer only opts in and draws what it is handed. A second copy of that C, or a renderer
# that stopped opting in, would change the behaviour and nothing in a build would say so.
# Nothing here needs Windows: it reads the build, the renderer's Kotlin and the fork's C at the
# pinned commit.
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$repo_root"

# The window's C is the Compose fork's windows-shared module, at the commit build-compose.sh pins.
source "$repo_root/scripts/tests/fork-window.sh"
fork_window_or_skip "$repo_root"
window_c="$fork_window/windows-shared/c/win32_window.c"
kn_build="renderer/desktop/scripts/build-windows.sh"
kn_kotlin="renderer/windows/src/Win32Window.kt"
status=0

fail() {
    echo "FAIL: $1"
    status=1
}

for file in "$window_c" "$kn_build" "$kn_kotlin"; do
    [ -f "$file" ] || { echo "FAIL: $file is missing"; exit 1; }
done

# One window file, the fork's, and the build compiles it. A copy back in this tree would be a
# second window that drifts from the first.
copies="$(git ls-files | grep -c '/win32_window\.c$')"
[ "$copies" = 0 ] || fail "there are $copies copies of win32_window.c in this tree; the renderer compiles the fork's"
grep -q 'compile "\$c_dir/win32_window.c"' "$kn_build" ||
    fail "the Kotlin/Native build no longer compiles win32_window.c"
grep -qE '^c_dir=.*fetch-fork-window\.sh.*/extended/window/windows-shared/c"' "$kn_build" ||
    fail "the Kotlin/Native build's c_dir is not the fork's extended/window/windows-shared/c"

# The resize decisions live in the C, and the renderer reaches them through the fork's Win32Loop.
for symbol in dxc_native_frame_mode dxc_native_raster_begin dxc_native_raster_end; do
    grep -qE "^(int32_t|void) $symbol\(" "$window_c" || fail "$window_c no longer defines $symbol"
done
for call in 'Win32Loop.rasterFrameWanted' 'Win32Loop.beginRasterFrame()' 'Win32Loop.endRasterFrame()'; do
    grep -qF "$call" "$kn_kotlin" || fail "the Kotlin/Native renderer does not call $call"
done

# The window has one drawing route: resize frames are always on the CPU and nothing chooses
# otherwise. The switch the fork deleted is named nowhere, in its C or in the renderer.
for name in dxc_native_set_raster_resize setRasterResize DXC_RASTER_RESIZE; do
    for file in "$window_c" "$kn_kotlin"; do
        ! grep -qw "$name" "$file" || fail "$file still names $name, the deleted switch between resize routes"
    done
done

# It draws a frame at rest through the swapchain, the one GPU path.
grep -qE 'else drawFrame\(\)' "$kn_kotlin" ||
    fail "the Kotlin/Native renderer does not draw frames at rest through drawFrame"

# It draws a CPU frame when the window asks for one.
grep -qE 'if \(Win32Loop\.rasterFrameWanted\) drawRasterFrame' "$kn_kotlin" ||
    fail "the Kotlin/Native renderer does not draw CPU frames when the window asks"

# Keys: one table, which the renderer links rather than copies.
link="renderer/windows/src/shared/WindowEvents.kt"
if [ ! -L "$link" ] || [ "$(readlink "$link")" != "../../../desktop/src/WindowEvents.kt" ]; then
    fail "$link is not a link to the shared WindowEvents.kt, so there would be a second key table"
fi

[ $status -eq 0 ] && echo "ok: the Windows renderer compiles the fork's one win32_window.c and draws through its one route"
exit $status
