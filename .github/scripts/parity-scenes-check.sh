#!/usr/bin/env bash
# Judges the renderer's frame costs against the same screens written in Compose, on the
# Kotlin/Native renderer: the bytes allocated per frame, the nodes recomposed, and the draw
# phase's p99. The numbers are the `parity scene` lines scripts/parity/scenes.sh collects.
#
# Usage: parity-scenes-check.sh all <application> <output directory>
#        parity-scenes-check.sh <check> <application> <output directory>
#        parity-scenes-check.sh <check> --lines <output directory>
#
# `all` runs every scene once and then every check, which is what CI does. A single <check>
# runs the scenes it reads; with --lines it reads what an earlier run left in the directory.
# <check> is one of the functions below, named after the requirement it checks. Every check
# fails rather than warns: a ceiling that is passed is a failed run.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$here/../.." && pwd)"

usage() {
    sed -n '6,8p' "$0" >&2
    exit 2
}

# The value of [key] in run [run] of [scene] as [kind], or nothing when it was not printed.
field() {
    local scene="$1" kind="$2" run="$3" key="$4"
    local file="$out/$scene-$kind.err"
    [[ -f "$file" ]] || return 0
    grep "parity scene scene=$scene kind=$kind run=$run " "$file" | tail -1 |
        sed -nE "s/.* $key=(-?[0-9]+).*/\1/p" || true
}

# Fails unless run [run] of [scene] as [kind] printed a measurement no collection cut into.
require_valid() {
    local name="$1" scene="$2" kind="$3" run="${4:-1}"
    local valid
    valid="$(field "$scene" "$kind" "$run" valid)"
    if [[ -z "$valid" ]]; then
        echo "$name: FAIL $scene ($kind) printed no measurement for run $run" >&2
        return 1
    fi
    if [[ "$valid" != 1 ]]; then
        echo "$name: FAIL $scene ($kind) run $run had a collection inside it on every try" >&2
        return 1
    fi
}

# The scene's bytes per frame are within the twin's plus the larger of a tenth and 1 KiB,
# and no node the renderer made was recomposed while it was measured.
allocation_matches_compose() {
    local name="$1" scene="$2"
    require_valid "$name" "$scene" renderer || return 1
    require_valid "$name" "$scene" compose || return 1
    local renderer baseline ceiling recomposed
    renderer="$(field "$scene" renderer 1 alloc_bytes_per_frame)"
    baseline="$(field "$scene" compose 1 alloc_bytes_per_frame)"
    recomposed="$(field "$scene" renderer 1 recompositions)"
    ceiling=$((baseline + baseline / 10))
    [[ $ceiling -ge $((baseline + 1024)) ]] || ceiling=$((baseline + 1024))
    echo "$name: renderer $renderer bytes per frame, Compose $baseline, ceiling $ceiling, $recomposed nodes recomposed"
    if [[ "$recomposed" != 0 ]]; then
        echo "$name: FAIL $recomposed nodes the renderer made were recomposed while $scene ran" >&2
        return 1
    fi
    if [[ "$renderer" -gt "$ceiling" ]]; then
        echo "$name: FAIL the renderer allocates $renderer bytes per frame, over $ceiling" >&2
        return 1
    fi
    echo "$name: ok"
}

nfr9_renderer_allocation_driven_matches_compose() { allocation_matches_compose "${FUNCNAME[0]}" driven; }
nfr9_renderer_allocation_css_matches_compose() { allocation_matches_compose "${FUNCNAME[0]}" css; }
nfr9_renderer_allocation_renderer_played_matches_compose() { allocation_matches_compose "${FUNCNAME[0]}" renderer_played; }

# A frame asked for and answered with no records allocates nothing at all.
nfr9_renderer_allocation_empty_frame_allocates_nothing() {
    local name="${FUNCNAME[0]}"
    require_valid "$name" empty renderer || return 1
    local bytes
    bytes="$(field empty renderer 1 alloc_bytes_per_frame)"
    echo "$name: $bytes bytes per empty frame"
    if [[ "$bytes" != 0 ]]; then
        echo "$name: FAIL a frame with no records allocates $bytes bytes" >&2
        return 1
    fi
    echo "$name: ok"
}

# The second measurement, taken right after the first, allocates no more per frame.
nfr9_renderer_allocation_does_not_grow_across_runs() {
    local name="${FUNCNAME[0]}" status=0 scene first second
    for scene in driven css renderer_played; do
        require_valid "$name" "$scene" renderer 1 || { status=1; continue; }
        require_valid "$name" "$scene" renderer 2 || { status=1; continue; }
        first="$(field "$scene" renderer 1 alloc_bytes_per_frame)"
        second="$(field "$scene" renderer 2 alloc_bytes_per_frame)"
        echo "$name: $scene first run $first bytes per frame, second $second"
        if [[ "$second" -gt "$first" ]]; then
            echo "$name: FAIL $scene allocates more in its second run, so something grows" >&2
            status=1
        fi
    done
    [[ $status -eq 0 ]] && echo "$name: ok"
    return "$status"
}

# The draw phase's p99 is no more than the twin's times 1.1.
draw_matches_compose() {
    local name="$1" scene="$2"
    local renderer baseline
    renderer="$(field "$scene" renderer 1 draw_p99_ns)"
    baseline="$(field "$scene" compose 1 draw_p99_ns)"
    if [[ -z "$renderer" || -z "$baseline" ]]; then
        echo "$name: FAIL $scene printed no draw time for one of the two" >&2
        return 1
    fi
    if [[ "$renderer" -le 0 || "$baseline" -le 0 ]]; then
        echo "$name: FAIL no draw phase was recorded: is the renderer built with framePhases?" >&2
        return 1
    fi
    echo "$name: draw p99 renderer $renderer ns, Compose $baseline ns"
    if [[ $((renderer * 10)) -gt $((baseline * 11)) ]]; then
        echo "$name: FAIL the renderer draws $scene in $renderer ns at p99, over 1.1 times $baseline" >&2
        return 1
    fi
    echo "$name: ok"
}

nfr9_draw_column_matches_compose() { draw_matches_compose "${FUNCNAME[0]}" column; }
nfr9_draw_lazy_column_matches_compose() { draw_matches_compose "${FUNCNAME[0]}" lazy_column; }

# The compose phase of a hundred nodes moved by the Host every frame, beside the twin's. A
# number recorded with the requirement rather than a ceiling, so it reports and does not fail
# unless the scene printed nothing.
host_observation_offsets_compose_phase() {
    local renderer baseline
    renderer="$(field offsets renderer 1 compose_p99_ns)"
    baseline="$(field offsets compose 1 compose_p99_ns)"
    if [[ -z "$renderer" || -z "$baseline" ]]; then
        echo "offsets: FAIL no compose time was printed" >&2
        return 1
    fi
    echo "offsets: compose p99 renderer $renderer ns, Compose $baseline ns," \
        "$(field offsets renderer 1 recompositions) nodes recomposed"
}

# The hand-written control beside `driven`: the same batch with no composition on the Host,
# so a difference between the two is the Host's and not the renderer's. Reported, not judged.
driven_raw_control() {
    local raw composed
    raw="$(field driven_raw renderer 1 alloc_bytes_per_frame)"
    composed="$(field driven renderer 1 alloc_bytes_per_frame)"
    if [[ -z "$raw" ]]; then
        echo "driven_raw: FAIL no measurement was printed" >&2
        return 1
    fi
    echo "driven_raw: renderer $raw bytes per frame by hand, $composed through the composition"
}

# The scenes each check reads.
scenes_for() {
    case "$1" in
        nfr9_renderer_allocation_driven_matches_compose) echo driven ;;
        nfr9_renderer_allocation_css_matches_compose) echo css ;;
        nfr9_renderer_allocation_renderer_played_matches_compose) echo renderer_played ;;
        nfr9_renderer_allocation_empty_frame_allocates_nothing) echo empty ;;
        nfr9_renderer_allocation_does_not_grow_across_runs) echo driven css renderer_played ;;
        nfr9_draw_column_matches_compose) echo column ;;
        nfr9_draw_lazy_column_matches_compose) echo lazy_column ;;
        host_observation_offsets_compose_phase) echo offsets ;;
        driven_raw_control) echo driven_raw driven ;;
        *) return 1 ;;
    esac
}

checks=(
    nfr9_renderer_allocation_driven_matches_compose
    nfr9_renderer_allocation_css_matches_compose
    nfr9_renderer_allocation_renderer_played_matches_compose
    nfr9_renderer_allocation_empty_frame_allocates_nothing
    nfr9_renderer_allocation_does_not_grow_across_runs
    nfr9_draw_column_matches_compose
    nfr9_draw_lazy_column_matches_compose
    host_observation_offsets_compose_phase
    driven_raw_control
)

[[ $# -eq 3 ]] || usage
check="$1"
if [[ "$2" == --lines ]]; then
    out="$3"
    app=""
else
    app="$2"
    out="$3"
fi
mkdir -p "$out"
out="$(cd "$out" && pwd)"

if [[ "$check" == all ]]; then
    if [[ -n "$app" ]]; then
        "$repo/scripts/parity/scenes.sh" "$out" "$app" driven css renderer_played empty column lazy_column offsets driven_raw
    fi
    status=0
    for name in "${checks[@]}"; do "$name" || status=1; done
    exit "$status"
fi

needed="$(scenes_for "$check")" || { echo "unknown check: $check" >&2; usage; }
if [[ -n "$app" ]]; then
    # shellcheck disable=SC2086
    "$repo/scripts/parity/scenes.sh" "$out" "$app" $needed
fi
"$check"
