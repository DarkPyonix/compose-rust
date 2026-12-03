#!/usr/bin/env bash
# Usage: scripts/parity/scenes.sh <output directory> <application> <scene ...>
#
# The measured scenes of the renderer's frame costs, on the Kotlin/Native macOS renderer, each
# run twice: once as the application sends it through the Host, and once as the same screen
# written in Compose (its twin), in the same window with the same frame counts. The renderer
# measures itself and quits; see renderer/macos/src/ParityScenes.kt for what it measures and
# compose-rust/tests/fixtures/consumer/src/parity_scene.rs for the scenes.
#
# The application is the consumer fixture built with `frame-phases` against a renderer built
# with framePhases, so the lines carry the phase times as well as the allocation. Each run
# leaves `<scene>-<kind>.err` in the output directory, holding the `parity scene` lines:
#
#   compose-rust: parity scene scene=<name> kind=<renderer|compose> run=<1|2> frames=<n>
#     alloc_bytes_per_frame=<b> gc_collections=<c> valid=<0|1> recompositions=<r>
#     compose_p99_ns=<ns> draw_p99_ns=<ns>
#
# Scenes: driven, css, renderer_played, empty, column, lazy_column, offsets, and driven_raw,
# a control that sends driven's batch by hand with no composition behind it. `empty` has no
# twin: a frame with no records is held to zero bytes, not to a twin. A run that does not end
# by itself within SCENE_SECONDS (120 by default) is killed and leaves no line, which the
# check reading the lines reports as a failure. .github/scripts/parity-scenes-check.sh judges
# the lines.
set -uo pipefail

if [[ $# -lt 3 ]]; then
    echo "usage: $0 <output directory> <application> <scene ...>" >&2
    exit 2
fi
out="$1"
app="$2"
shift 2
mkdir -p "$out"
out="$(cd "$out" && pwd)"
limit="${SCENE_SECONDS:-120}"

# One run of [scene] as [kind]: `renderer` through the Host, `compose` as the twin.
run_scene() {
    local scene="$1" kind="$2"
    local err="$out/$scene-$kind.err"
    local twin=0
    [[ "$kind" == compose ]] && twin=1
    DXC_PARITY_SCENE="$scene" DXC_PARITY_TWIN="$twin" "$app" --parity-scene="$scene" \
        > "$out/$scene-$kind.out" 2> "$err" &
    local pid=$!
    local waited=0
    while kill -0 "$pid" 2>/dev/null && [[ $waited -lt $((limit * 10)) ]]; do
        sleep 0.1
        waited=$((waited + 1))
    done
    if kill -0 "$pid" 2>/dev/null; then
        echo "scenes: $scene ($kind) did not end within $limit seconds" >&2
        kill "$pid" 2>/dev/null || true
        sleep 1
        kill -9 "$pid" 2>/dev/null || true
    fi
    wait "$pid" 2>/dev/null || true
    grep 'parity scene ' "$err" || echo "scenes: $scene ($kind) printed no measurement" >&2
}

for scene in "$@"; do
    run_scene "$scene" renderer
    [[ "$scene" == empty ]] || run_scene "$scene" compose
done
