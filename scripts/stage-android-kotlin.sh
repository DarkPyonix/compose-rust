#!/usr/bin/env bash
# Usage: ./scripts/stage-android-kotlin.sh [destination]
#
# Copies the Android renderer's Kotlin into the crate, so that publishing the crate
# publishes it.
#
# Android is the one platform where the Kotlin cannot be frozen ahead of time: the desktop
# ships a native-image shared library and iOS a Kotlin/Native archive, but Android runs on
# ART and the Kotlin has to be compiled by the application's own Gradle build. It has to
# travel as source, and dx's Gradle template only accepts Maven coordinates for
# dependencies, so there is no way to hand it a compiled artifact even if we built one.
#
# Most of `android/src` is symlinks into the desktop renderer's directory, which is how
# there is one copy of the interpreter. A symlink is not something `cargo package` can
# carry, so this resolves them.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$repo_root"

source_dir="renderer/android/src"
destination="${1:-compose-rust/android-kotlin}"

[[ -d "$source_dir" ]] || { echo "no Android sources at $source_dir" >&2; exit 1; }

rm -rf "$destination"
mkdir -p "$destination"
# -L to follow the symlinks rather than copy them.
cp -RL "$source_dir/." "$destination/"
# A renderer that records frame phases, when COMPOSE_RUST_FRAME_PHASES=1 asks for one: the
# build constant is turned on in the staged copy only, never in the sources, so what is
# checked in and published stays off.
if [[ "${COMPOSE_RUST_FRAME_PHASES:-0}" == "1" ]]; then
    constant="$destination/shared/FramePhasesBuild.kt"
    grep -qxF 'internal const val FRAME_PHASES = false' "$constant" ||
        { echo "$constant does not hold the frame-phase constant" >&2; exit 1; }
    sed -i.bak -e 's/^internal const val FRAME_PHASES = false$/internal const val FRAME_PHASES = true/' "$constant"
    rm -f -- "${constant:?}.bak"
fi

# The files a renderer with web content adds, kept apart: the Host's build script puts them into
# an application's sources only when it turns on the `webview` feature. Under bridge/, so the
# webview's WebViewInstall.kt lands on the no-webview one when they are copied in.
webview_destination="${destination}-webview"
rm -rf "$webview_destination"
mkdir -p "$webview_destination/bridge"
cp -L renderer/android/webview/*.kt "$webview_destination/bridge/"

count="$(find "$destination" -name '*.kt' | wc -l | tr -d ' ')"
links="$(find "$destination" "$webview_destination" -type l | wc -l | tr -d ' ')"
[[ "$links" -eq 0 ]] || { echo "$links symlinks survived the copy" >&2; exit 1; }
echo "staged $count Kotlin files into $destination"
