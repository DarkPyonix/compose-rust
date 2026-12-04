#!/usr/bin/env bash
# Publishes the fork's webview hosts for Android and iOS, and the window types they name, to the
# local Maven repository.
#
# Usage: publish-window-mobile.sh [android] [ios]
#
# With no argument it publishes what this machine can build: Android everywhere, iOS on a Mac.
#
# A renderer with web content links the toolkit's webview host for its system:
#   - Android: org.thisisthepy.compose.window:android-webview, which exports common and
#     androidx.webkit. It is a dependency of the application's own Gradle build (the Host's build
#     script adds it when the `webview` feature is on) and of the webview probe.
#   - iOS: org.thisisthepy.compose.window:apple-webview and common, for iosArm64 and
#     iosSimulatorArm64, which renderer/ios/module.yaml names on its `#webview:` lines.
# The fork publishes them only to a local repository, as it does every window module, so they
# are built here from the commit renderer/scripts/build-compose.sh pins (fetched by
# scripts/fetch-fork-window.sh) and published under ~/.m2, as publish-window.sh does for the
# desktop.
#
# common is one coordinate for every system, and a publish writes its module metadata again
# with only the platforms it built. So common is published with every platform this machine
# can build for the desktop as well (the same rule as publish-window.sh), and a desktop build
# after this one still finds its own.
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$script_dir/../.." && pwd)"

android=0
ios=0
if [[ $# -eq 0 ]]; then
    android=1
    [[ "$(uname -s)" == "Darwin" ]] && ios=1
fi
for target in "$@"; do
    case "$target" in
        android) android=1 ;;
        ios) ios=1 ;;
        *) echo "publish-window-mobile: unknown target '$target' (android or ios)" >&2; exit 2 ;;
    esac
done
if [[ "$ios" == 1 && "$(uname -s)" != "Darwin" ]]; then
    echo "publish-window-mobile: iOS klibs are built on a Mac; this is $(uname -s)" >&2
    exit 1
fi

fork_dir="$("$repo/scripts/fetch-fork-window.sh")"
window="$fork_dir/extended/window"

# The same version line as publish-window.sh: a -dev COMPOSE_AS makes the module files say -dev.
version="$(sed -n 's/^COMPOSE_AS="\([^"]*\)"$/\1/p' "$script_dir/build-compose.sh")"
[[ -n "$version" ]] || { echo "error: $script_dir/build-compose.sh names no COMPOSE_AS" >&2; exit 1; }
# shellcheck source=fork-dev-version.sh
source "$script_dir/fork-dev-version.sh"
fork_dev_version_apply "$window" "$version"

modules=(common)
missing=()
[[ "$android" == 1 ]] && { [[ -d "$window/android-webview" ]] && modules+=(android-webview) || missing+=(android-webview); }
[[ "$ios" == 1 ]] && { [[ -d "$window/apple-webview" ]] && modules+=(apple-webview) || missing+=(apple-webview); }
if [[ ${#missing[@]} -gt 0 ]]; then
    echo "publish-window-mobile: the pinned fork commit has no extended/window/${missing[*]}; a mobile renderer with web content cannot resolve it until the pin includes it" >&2
    exit 1
fi

# common's platforms: what this machine builds for the desktop (as publish-window.sh), and the
# mobile ones asked for.
m2="$HOME/.m2/repository/org/thisisthepy/compose/ui"
common_platforms=(jvm)
case "$(uname -s)" in
    Darwin) [[ -d "$m2/ui-macosarm64" ]] && common_platforms+=(macosArm64) ;;
    Linux) [[ "$(uname -m)" == "x86_64" && -d "$m2/ui-linuxx64" ]] && common_platforms+=(linuxX64 linuxArm64) ;;
    MINGW*|MSYS*|CYGWIN*) common_platforms+=(mingwX64) ;;
esac
[[ "$android" == 1 ]] && common_platforms+=(android)
[[ "$ios" == 1 ]] && common_platforms+=(iosArm64 iosSimulatorArm64)
join() { local IFS=,; echo "$*" | sed 's/,/, /g'; }

# Everything changed below is put back when the script ends; the fetched sources are this
# script's own, but publish-window.sh reads the same checkout.
changed=("$window/project.yaml" "$window/common/module.yaml")
[[ "$ios" == 1 ]] && changed+=("$window/apple-webview/module.yaml")
for file in "${changed[@]}"; do cp "$file" "$file.mobile"; done
restore() { for file in "${changed[@]}"; do [[ -f "$file.mobile" ]] && mv "$file.mobile" "$file"; done; }
trap restore EXIT

{
    echo "modules:"
    for module in "${modules[@]}"; do echo "  - $module"; done
} > "$window/project.yaml"
sed "s/^  platforms: \\[.*\\]\$/  platforms: [ $(join "${common_platforms[@]}") ]/" \
    "$window/common/module.yaml.mobile" > "$window/common/module.yaml"
# apple-webview lists macosArm64 too, which publish-window.sh publishes with native/macos.
if [[ "$ios" == 1 ]]; then
    platforms="iosArm64, iosSimulatorArm64"
    [[ " ${common_platforms[*]} " == *" macosArm64 "* ]] && platforms="macosArm64, $platforms"
    sed "s/^  platforms: \\[.*\\]\$/  platforms: [ $platforms ]/" \
        "$window/apple-webview/module.yaml.mobile" > "$window/apple-webview/module.yaml"
fi

cd "$window"
"$script_dir/prefetch-github-assets.sh" || true
./kotlin publish mavenLocal
echo "published ${modules[*]} (common for: ${common_platforms[*]}) from $fork_dir"
