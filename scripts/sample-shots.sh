#!/usr/bin/env bash
# Usage: ./scripts/sample-shots.sh [output-directory] [name-filter]
#
# Pictures of the samples: both colour schemes, the three window widths each of them
# changes shape at, and every design system the sample can actually be drawn in. An
# adaptive sample is all seven (Material3, Cupertino, Fluent, Gnome, Breeze, Deepin,
# LiquidGlass); a unified one is the one it names, because the other six are screens
# it will never show.
#
# Two steps, because the two halves of the screen live in two languages. The samples
# record the bytes their Host would have sent, and the Renderer draws those bytes in a
# window of the size the recording's name carries. Nothing is restated in Kotlin, so what
# comes out is what an application would really have produced.
#
# The name filter is a plain substring matched against the recording's file name, which is
# `<Sample>-<System>-<Scheme>-<class>-<width>x<height>`. `Cupertino-Light` is a scheme
# under one system, `Todo-` is one sample everywhere, and no filter renders every recorded
# screen (each adaptive screen produces 42 pictures: 7 systems x 2 schemes x 3 widths).

set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$repo_root"

# Absolute, because the Kotlin half runs from the renderer project rather than from here
# and a relative path would land somewhere neither of them meant.
directory="${1:-$repo_root/target/sample-shots}"
case "$directory" in
    /*) ;;
    *) directory="$PWD/$directory" ;;
esac
filter="${2:-}"

mkdir -p "$directory"
rm -f "$directory"/*.bin "$directory"/*.png

# Every recording test says so in its name, whichever requirement it is named after.
DXC_FRAME_DIR="$directory" cargo test --workspace is_recorded --quiet
# The desktop module asks for the Compose fork's desktop modules by versions only the fork
# publishes; checked before the toolchain runs, which would otherwise remember the failed
# download and keep failing after they are published.
"$repo_root/renderer/scripts/require-fork-artifacts.sh" desktop
cd "$repo_root/renderer"
# Through retry-resolution.sh: a download Maven Central refused (429) or dropped is run
# again, a failing test is not.
DXC_FRAME_DIR="$directory" DXC_FRAME_FILTER="$filter" \
    DXC_RETRY_LOG="${DXC_RETRY_LOG:-$repo_root/renderer/build/sample-shots-retry.log}" \
    ./scripts/retry-resolution.sh ./kotlin test -p jvm --include-module desktop --include-classes '*SampleScreenshotTest'

echo "wrote $(ls "$directory"/*.png | wc -l | tr -d ' ') pictures to $directory"
