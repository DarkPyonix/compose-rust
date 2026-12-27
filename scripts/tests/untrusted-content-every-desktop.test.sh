#!/usr/bin/env bash
# The tests that untrusted content does not end the application run on every desktop renderer.
#
# They are common Kotlin in renderer/desktop/test/, and a native renderer runs only the ones its
# own test folder links to. They ran on the JVM alone once, where an exception a coroutine lets
# out is reported and the process goes on; in a native renderer the same exception ends it.
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
failures=0

for renderer in macos linux windows; do
    for file in UntrustedContentTest.kt SvgNestingTest.kt ImageFixtures.kt; do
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
