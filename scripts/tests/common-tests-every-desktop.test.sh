#!/usr/bin/env bash
# Common Kotlin tests that every native desktop renderer has to run as well as the JVM.
#
# They are in renderer/desktop/test/, and a native renderer runs only the ones its own test
# folder links to. The JVM hides some faults: it reports an exception a coroutine lets out and
# goes on, where a native renderer ends, and it reads records through Java's own byte buffer,
# where a native renderer has one written by hand.
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
failures=0

files=(
    # Untrusted content does not end the application.
    UntrustedContentTest.kt SvgNestingTest.kt ImageFixtures.kt
    # What each renderer's own Skia draws.
    BrushAssetTest.kt ShadowBlurPaintTest.kt SvgEllipseGradientTest.kt
    SettingsIconGeometryTest.kt SpinnerStrokeTest.kt
    # Records read and refused through each renderer's own byte buffer.
    CodeEditorEventsTest.kt ProtocolStringTest.kt RichTextRequestsTest.kt
    # What a window's frames and resizes rely on.
    WindowFramesTest.kt ResizeSyncTest.kt StoppedFrameClockTest.kt
)

# Tests of code that only some of the renderers have: AppKit's own loop serves a macOS window,
# and only the Linux window keeps the buttons it told the scene about here.
files_of() {
    case "$1" in
        linux) echo FrameWakeTest.kt WindowTextScaleTest.kt HeldButtonsTest.kt ;;
        windows) echo FrameWakeTest.kt WindowTextScaleTest.kt ;;
    esac
}

for renderer in macos linux windows; do
    for file in "${files[@]}" $(files_of "$renderer"); do
        link="$repo_root/renderer/$renderer/test/$file"
        if [[ -L "$link" && "$(readlink "$link")" == "../../desktop/test/$file" && -f "$link" ]]; then
            echo "ok    the $renderer renderer runs $file"
        else
            echo "FAIL  the $renderer renderer has no link to renderer/desktop/test/$file"
            failures=$((failures + 1))
        fi
    done
done

if (( failures > 0 )); then exit 1; fi
echo "all passed"
