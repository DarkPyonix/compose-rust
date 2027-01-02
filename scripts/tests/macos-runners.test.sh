#!/usr/bin/env bash
# Every job that asks for an arm64 Mac is one that needs it.
#
# GitHub's arm64 Macs are scarce: jobs have waited hours for one and been cancelled without a
# step run, while macos-15-intel is given out quickly. A job that runs no arm64 program belongs
# on the Intel image. A job that does need an arm64 Mac is listed here with its reason.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."

# <workflow> <how many places name an arm64 Mac> <why>
expected="$(sort <<'LIST'
cache-warm.yml 1 the Compose the arm64 renderer jobs take from the cache
packager-macos.yml 1 an updated app has to start under Apple silicon's signature rule
publish-schema-renderer.yml 1 the iOS renderer, with the simulator's
static-renderer.yml 1 the Apple silicon renderer
test-compose-from-fork.yml 1 the Apple silicon renderer from the fork
test-gui-comparison.yml 1 the renderer it measures is published for Apple silicon only
test-graalvm-renderer.yml 1 the arm64 native image, started and drawn
test-kn-desktop-renderer.yml 1 the Apple silicon renderer's own tests
test-mobile-webview.yml 1 an arm64 iOS simulator
test-native-renderer.yml 2 the finished arm64 executable, and an arm64 iOS simulator
test-samples.yml 2 the samples for Apple silicon and for iOS
test-windows-resize-metrics.yml 1 times the arm64 renderer's window
test.yml 2 the tests of the iOS renderer in an arm64 simulator, and the Rust checks before a version
LIST
)"
# A place is a value (`runs-on: macos-26`, `"runs-on":"macos-latest"`, `&& 'macos-latest'`), not
# a comment, a job's name or a comparison.
found="$(grep -nE "(macos-latest|macos-[0-9]+)([^0-9a-z-]|$)" .github/workflows/*.yml |
    grep -vE ':[0-9]+: *(#|name:)' | grep -vE '!= "macos' | sed -E 's|.*/([^/:]+):[0-9]+:.*|\1|' |
    sort | uniq -c | awk '{ print $2, $1 }')"
if [[ "$(cut -d' ' -f1,2 <<< "$expected")" != "$found" ]]; then
    echo "FAIL - the jobs that ask for an arm64 Mac are not the ones listed in this test:"
    diff <(cut -d' ' -f1,2 <<< "$expected") <(echo "$found") || true
    exit 1
fi
echo "ok   - only jobs that need an arm64 Mac ask for one"
