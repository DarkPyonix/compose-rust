#!/usr/bin/env bash
# renderer/scripts/publish-window.sh publishes the fork's webview hosts beside the window of the
# same system, so a renderer built with web content (COMPOSE_RUST_WEBVIEW=1) resolves its
# `#webview:` dependency from the local repository. Read statically, without the fork:
#   - each desktop webview module is added through add_webview_module, next to its window;
#   - add_webview_module skips a folder the pinned commit does not have, and says so;
#   - linux-webview is published once per architecture, as native/linux is;
#   - apple-webview is narrowed to macosArm64, since common is published here for no iOS target;
#   - every webview coordinate a renderer module.yaml names is one this script publishes.
set -euo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
script="$repo/renderer/scripts/publish-window.sh"
failures=0
fail() { echo "  FAIL: $1" >&2; failures=$((failures + 1)); }

echo "publish-window.sh publishes the webview hosts"

bash -n "$script" || fail "publish-window.sh does not parse"

grep -q 'add_webview_module graalvm/graalvm-webview' "$script" || fail "graalvm-webview is not published"
grep -q 'add_webview_module apple-webview' "$script" || fail "apple-webview is not published"
grep -q 'add_webview_module windows-webview' "$script" || fail "windows-webview is not published"
grep -q '  - linux-webview' "$script" || fail "linux-webview is not in the per-architecture project"

# Each next to its window: the same block that adds the window module.
grep -A1 'graalvm/graalvm-linux graalvm/graalvm-windows)' "$script" | grep >/dev/null -c graalvm-webview ||
    fail "graalvm-webview is not added with the GraalVM window modules"
grep -A1 'modules+=(native/macos)' "$script" | grep >/dev/null -c apple-webview ||
    fail "apple-webview is not added with native/macos"
grep -A1 'modules+=(windows-shared)' "$script" | grep >/dev/null -c windows-webview ||
    fail "windows-webview is not added with windows-shared"

# The guard: a folder the pinned commit lacks is skipped with a message, not a failure.
guard="$(sed -n '/^add_webview_module() {/,/^}/p' "$script")"
[[ -n "$guard" ]] || fail "add_webview_module is not defined"
grep -q '\-d "\$window/\$1"' <<<"$guard" || fail "add_webview_module does not check the folder exists"
grep -q 'skipping' <<<"$guard" || fail "add_webview_module does not say what it skipped"
grep -q 'has no extended/window/linux-webview; skipping' "$script" || fail "linux-webview has no skip message"

grep -q 'platforms: \[ macosArm64 \]/" *"\$window/apple-webview/module.yaml"\|platforms: \[ macosArm64 \]/'"'"' "\$window/apple-webview/module.yaml"' "$script" ||
    fail "apple-webview is not narrowed to macosArm64"
grep -q 'platforms: \[ \$architecture \]/" "\$webview_module.all"' "$script" ||
    fail "linux-webview is not narrowed to one architecture per publish"

# Every desktop `#webview:` coordinate is one the script publishes.
for coordinate in $(grep -ho '#webview: - org.thisisthepy.compose.window:[a-z0-9-]*' \
        "$repo"/renderer/{desktop,macos,windows,linux}/module.yaml | sed 's/.*window://' | sort -u); do
    case "$coordinate" in
        graalvm-webview|apple-webview|windows-webview|linux-webview-linuxx64|linux-webview-linuxarm64) ;;
        *) fail "a renderer asks for $coordinate, which publish-window.sh does not publish" ;;
    esac
done

if (( failures > 0 )); then
    echo "$failures failure(s)" >&2
    exit 1
fi
echo "ok"
