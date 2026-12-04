#!/usr/bin/env bash
# renderer/scripts/publish-window-mobile.sh publishes the fork's Android and iOS webview hosts
# and common. This runs it in a copy of the tree, with the fork fetch stubbed to a fork whose
# ./kotlin only records the project and module files it was run with, and checks:
#   - android: the project lists common and android-webview, and common is built for android
#     and the JVM;
#   - ios (on a Mac): apple-webview is built for both iOS targets, and common for both too;
#   - common keeps the desktop platforms this machine publishes (macosArm64 once the fork's
#     macOS Compose is in the local repository), so a desktop build after it still resolves;
#   - every file it changed in the fork checkout is put back;
#   - a pinned fork with no android-webview fails with a message naming it;
#   - an unknown target is refused.
set -euo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
failures=0
fail() { echo "  FAIL: $1" >&2; failures=$((failures + 1)); }

echo "publish-window-mobile.sh publishes the mobile webview hosts with common"

mkdir -p "$repo/.scratch"
work="$(mktemp -d "$repo/.scratch/publish-window-mobile-test.XXXXXX")"
trap 'rm -rf "$work"' EXIT

tree="$work/tree"
fork="$work/fork"
window="$fork/extended/window"
home="$work/home"
mkdir -p "$tree/renderer/scripts" "$tree/scripts" "$window/common" "$window/android-webview" \
    "$window/apple-webview" "$home"
cp "$repo/renderer/scripts/publish-window-mobile.sh" "$tree/renderer/scripts/"
# The version line the modules publish on, and the -dev rewrite it may ask for.
cp "$repo/renderer/scripts/build-compose.sh" "$repo/renderer/scripts/fork-dev-version.sh" "$tree/renderer/scripts/"
printf '#!/usr/bin/env bash\nexit 0\n' > "$tree/renderer/scripts/prefetch-github-assets.sh"
printf '#!/usr/bin/env bash\necho "%s"\n' "$fork" > "$tree/scripts/fetch-fork-window.sh"
chmod +x "$tree/scripts/fetch-fork-window.sh" "$tree/renderer/scripts/prefetch-github-assets.sh"
printf 'modules:\n  - common\n  - scene\n' > "$window/project.yaml"
printf 'product:\n  type: kmp/lib\n  platforms: [ jvm, android, macosArm64, iosArm64, iosSimulatorArm64 ]\n' > "$window/common/module.yaml"
printf 'product:\n  type: lib\n  platforms: [ macosArm64, iosArm64, iosSimulatorArm64 ]\n' > "$window/apple-webview/module.yaml"
cat > "$window/kotlin" <<STUB
#!/usr/bin/env bash
{
    echo "args: \$*"
    cat project.yaml common/module.yaml apple-webview/module.yaml
} > "$work/published"
STUB
chmod +x "$window/kotlin"
originals="$(cat "$window/project.yaml" "$window/common/module.yaml" "$window/apple-webview/module.yaml")"

run() { HOME="$home" bash "$tree/renderer/scripts/publish-window-mobile.sh" "$@"; }

rm -f "$work/published"
run android >/dev/null 2>&1 || fail "android: the script failed"
published="$(cat "$work/published" 2>/dev/null || true)"
grep -q 'args: publish mavenLocal' <<<"$published" || fail "android: ./kotlin publish mavenLocal did not run"
grep -q '^  - android-webview$' <<<"$published" || fail "android: android-webview is not in the project"
grep -q '^  - apple-webview$' <<<"$published" && fail "android: apple-webview was published too"
grep -q '^  - scene$' <<<"$published" && fail "android: the fork's other modules were left in the project"
grep -qE '^  platforms: \[ jvm.*android' <<<"$published" || fail "android: common is not built for jvm and android"
[[ "$(cat "$window/project.yaml" "$window/common/module.yaml" "$window/apple-webview/module.yaml")" == "$originals" ]] ||
    fail "android: the fork checkout was not put back"

if [[ "$(uname -s)" == "Darwin" ]]; then
    mkdir -p "$home/.m2/repository/org/thisisthepy/compose/ui/ui-macosarm64"
    rm -f "$work/published"
    run ios >/dev/null 2>&1 || fail "ios: the script failed"
    published="$(cat "$work/published" 2>/dev/null || true)"
    grep -q '^  - apple-webview$' <<<"$published" || fail "ios: apple-webview is not in the project"
    grep -q '^  platforms: \[ jvm, macosArm64, iosArm64, iosSimulatorArm64 \]$' <<<"$published" ||
        fail "ios: common is not built for the desktop and both iOS targets"
    grep -q '^  platforms: \[ macosArm64, iosArm64, iosSimulatorArm64 \]$' <<<"$published" ||
        fail "ios: apple-webview is not built for both iOS targets beside macosArm64"
    [[ "$(cat "$window/project.yaml" "$window/common/module.yaml" "$window/apple-webview/module.yaml")" == "$originals" ]] ||
        fail "ios: the fork checkout was not put back"
else
    run ios >/dev/null 2>&1 && fail "ios: accepted on a system that cannot build iOS klibs"
fi

mv "$window/android-webview" "$window/android-webview.away"
if output="$(run android 2>&1)"; then
    fail "a fork without android-webview was published anyway"
else
    grep -q 'android-webview' <<<"$output" || fail "the failure does not name android-webview: $output"
fi
mv "$window/android-webview.away" "$window/android-webview"

run windows >/dev/null 2>&1 && fail "an unknown target was accepted"

if [[ "$failures" -gt 0 ]]; then
    echo "$failures failed" >&2
    exit 1
fi
echo "ok"
