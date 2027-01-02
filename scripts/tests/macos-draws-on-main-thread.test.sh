#!/usr/bin/env bash
# The macOS renderer draws on the process main thread (8MB stack). A thread made with pthread
# gets the 512KB secondary-thread default, which overflowed in Skia RenderNode recording when a
# renderer still drew on a thread of its own.
#
# This fails when the entry point stops requiring the main thread, or the macOS renderer
# creates a thread to draw on.
set -uo pipefail
cd "$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
status=0
fail() { echo "FAIL: $1"; status=1; }
entry=renderer/staticlib/src/IosEntryPoints.kt
link=renderer/staticlib-macos/src/MacosEntryPoints.kt
api=renderer/macos/src/RendererApi.kt

[[ "$(readlink "$link")" == "../../staticlib/src/IosEntryPoints.kt" ]] || fail "$link is not the shared entry point $entry"
grep -q 'RendererApi.run()' "$entry" || fail "$entry does not enter the renderer through RendererApi.run"
run="$(sed -n '/fun run(): Int/,/^    }/p;/fun run(): Int =/,/^$/p' "$api")"
grep -q '!NSThread.isMainThread -> RUN_NOT_MAIN_THREAD' <<< "$run" ||
    fail "$api no longer refuses to run off the main thread"
threads="$(grep -rnE 'pthread_create|NSThread\.detach|NSThread\(|detachNewThread' renderer/macos/src --include='*.kt' |
    grep -vE ':[0-9]+:[[:space:]]*(//|\*|/\*)' || true)"
[[ -z "$threads" ]] || fail "the macOS renderer creates a thread, which would get a small default stack: $threads"
exit $status
