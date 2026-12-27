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
)

for renderer in macos linux windows; do
    for file in "${files[@]}"; do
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
