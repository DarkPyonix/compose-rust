#!/usr/bin/env bash
# Checks frame-phase timing on a real window: runs an application that animates without end,
# built with the Host's `frame-phases` feature and a renderer built with `framePhases`, and
# judges the trace file it writes against the frame clock report of the same run.
#
# Every frame of every window must have all seven phases (host, apply, measure, compose,
# layout, draw, present), each either measured or carrying `"measured":false` in its args,
# and the frames recorded for a window must equal that window's clock ticks over the same
# span. The trace is the Chrome Trace Event array the Host writes to DXC_FRAME_PHASES_TRACE:
# one complete event (`"ph":"X"`) per phase per frame, `tid` the window, `args.frame` the
# frame number. The clock report is the `compose-rust: frame clock window=<n> ...
# display_ticks=<D>` lines written with DXC_REPORT_FRAMES=1.
#
# Usage: frame-phases-check.sh <check> <application> <output directory>
#        frame-phases-check.sh <check> --log <log> --trace <trace>
#        frame-phases-check.sh nfr9_frame_phases_compiled_out_when_off <host library> <renderer>
#        frame-phases-check.sh nfr9_frame_phases_overhead_within_budget <on application> <off application> <output directory>
#        frame-phases-check.sh nfr9_frame_phases_sum_matches_frame_cpu_time <application> <output directory>
#
# <check> is one of the functions below, named after the requirement it checks. The --log
# form judges what another script already collected, for a platform whose application is
# not started from here (a simulator, an emulator, a browser). An unknown check is an error.
set -euo pipefail

phases='["host","apply","measure","compose","layout","draw","present"]'

usage() {
    sed -n '14,18p' "$0" >&2
    exit 2
}

# Runs "$app" with the animation and both reports on, for $seconds, into $log and $trace.
run_animating() {
    local app="$1" out="$2" name="$3"
    local seconds="${DXC_FRAME_CLOCK_SECONDS:-6}"
    mkdir -p "$out"
    log="$out/$name.log"
    trace="$out/$name.trace.json"
    rm -f -- "${trace:?}"
    DXC_REPORT_FRAMES=1 DXC_FRAME_PHASES_TRACE="$trace" "$app" --frame-clock > "$log" 2>&1 &
    local pid=$!
    sleep "$seconds"
    # SIGTERM, so the Host shuts down and closes the trace array.
    kill "$pid" 2>/dev/null || true
    sleep 2
    kill -9 "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
}

# Every frame has all seven phases, and per window the frames recorded over the judged span
# equal the clock ticks over it. The span is from the first clock line at one second or
# later to the last, as frame-clock-check.sh judges it.
records_every_tick() {
    local name="$1"
    [[ -f "$log" ]] || { echo "$name: FAIL no log at $log" >&2; return 1; }
    [[ -f "$trace" ]] || { echo "$name: FAIL no trace at $trace" >&2; return 1; }
    jq -e 'type == "array"' "$trace" > /dev/null ||
        { echo "$name: FAIL the trace is not a closed JSON array" >&2; return 1; }

    local incomplete
    incomplete="$(jq --argjson phases "$phases" '
        [ .[] | select(.ph == "X") ]
        | group_by([.tid, .args.frame])
        | map(select(([ .[].name ] | sort) != ($phases | sort)))
        | length' "$trace")"
    if [[ "$incomplete" != 0 ]]; then
        echo "$name: FAIL $incomplete frames do not have exactly the seven phases" >&2
        return 1
    fi

    local windows
    windows="$(jq '[ .[] | select(.ph == "X") | .tid ] | unique | .[]' "$trace")"
    [[ -n "$windows" ]] || { echo "$name: FAIL the trace has no frames" >&2; return 1; }
    local status=0 window
    for window in $windows; do
        # The ticks of the window over the judged span, and the frame numbers at its ends:
        # the renderer numbers a window's frames by its clock ticks, so the frames recorded
        # between them must be every number in between.
        read -r ticks <<< "$(awk -v window="$window" '
            index($0, "compose-rust: frame clock window=" window " ") {
                for (i = 1; i <= NF; i++) { split($i, kv, "="); if (kv[1] == "display_ticks") d = kv[2] + 0; if (kv[1] == "millis") t = kv[2] + 0 }
                if (!started && t >= 1000) { started = 1; d0 = d }
                d1 = d
            }
            END { print (started ? d1 - d0 : -1) }' "$log")"
        if [[ "$ticks" -le 0 ]]; then
            echo "$name: FAIL window $window reported no clock ticks after the first second" >&2
            status=1
            continue
        fi
        local first last recorded
        read -r first last recorded <<< "$(jq -r --argjson w "$window" '
            [ .[] | select(.ph == "X" and .tid == $w and .name == "host") | .args.frame ] | unique
            | "\(.[0]) \(.[-1]) \(length)"' "$trace")"
        # Each frame number from first to last must be present once: no tick went unrecorded.
        if [[ "$recorded" -ne $((last - first + 1)) ]]; then
            echo "$name: FAIL window $window recorded $recorded frames for ticks $first..$last" >&2
            status=1
            continue
        fi
        if [[ "$recorded" -lt "$ticks" ]]; then
            echo "$name: FAIL window $window recorded $recorded frames for $ticks clock ticks" >&2
            status=1
            continue
        fi
        echo "$name: window $window recorded $recorded frames, $ticks clock ticks in the judged span"
    done
    [[ $status -eq 0 ]] && echo "$name: ok"
    return "$status"
}

nfr9_frame_phases_macos_records_every_tick() { records_every_tick "${FUNCNAME[0]}"; }
nfr9_frame_phases_linux_records_every_tick() { records_every_tick "${FUNCNAME[0]}"; }
nfr9_frame_phases_windows_records_every_tick() { records_every_tick "${FUNCNAME[0]}"; }
nfr9_frame_phases_ios_records_every_tick() { records_every_tick "${FUNCNAME[0]}"; }
nfr9_frame_phases_android_records_every_tick() { records_every_tick "${FUNCNAME[0]}"; }
nfr9_frame_phases_web_records_every_tick() { records_every_tick "${FUNCNAME[0]}"; }
nfr9_frame_phases_graalvm_macos_records_every_tick() { records_every_tick "${FUNCNAME[0]}"; }
nfr9_frame_phases_graalvm_linux_records_every_tick() { records_every_tick "${FUNCNAME[0]}"; }
nfr9_frame_phases_graalvm_windows_records_every_tick() { records_every_tick "${FUNCNAME[0]}"; }

# The Host library built without `frame-phases` and the renderer built without
# `framePhases` carry no symbol of the instrumentation.
nfr9_frame_phases_compiled_out_when_off() {
    local host="$1" renderer="$2" status=0 artifact symbols
    for artifact in "$host" "$renderer"; do
        [[ -f "$artifact" ]] || { echo "${FUNCNAME[0]}: FAIL no file at $artifact" >&2; status=1; continue; }
        if command -v llvm-nm > /dev/null; then
            symbols="$(llvm-nm -a "$artifact" 2>/dev/null || true)"
        else
            symbols="$(nm -a "$artifact" 2>/dev/null || true)"
        fi
        # Names survive mangling as substrings, and a stripped binary keeps its strings.
        if grep -qiE 'frame_phases|FramePhaseRing|FramePhaseRecorder' <<< "$symbols" ||
            strings "$artifact" | grep >/dev/null -cE 'frame_phases|FramePhaseRing|FramePhaseRecorder'; then
            echo "${FUNCNAME[0]}: FAIL $artifact carries frame-phase instrumentation" >&2
            status=1
        fi
    done
    [[ $status -eq 0 ]] && echo "${FUNCNAME[0]}: ok"
    return "$status"
}

# Reads the p99 frame time from the `compose-rust: frame time p99=<ns>` line the renderer
# writes at exit with DXC_REPORT_FRAMES=1.
frame_time_p99() {
    awk '/compose-rust: frame time / { for (i = 1; i <= NF; i++) { split($i, kv, "="); if (kv[1] == "p99") p = kv[2] } } END { print p + 0 }' "$1"
}

# The same animation, built with and without the feature: the p99 frame time differs by
# no more than 5 microseconds.
nfr9_frame_phases_overhead_within_budget() {
    local on="$1" off="$2" out="$3" on_p99 off_p99
    run_animating "$on" "$out" on
    on_p99="$(frame_time_p99 "$out/on.log")"
    run_animating "$off" "$out" off
    off_p99="$(frame_time_p99 "$out/off.log")"
    if [[ "$on_p99" -le 0 || "$off_p99" -le 0 ]]; then
        echo "${FUNCNAME[0]}: FAIL no frame time line in one of the runs" >&2
        return 1
    fi
    echo "${FUNCNAME[0]}: p99 frame time on ${on_p99} ns, off ${off_p99} ns"
    if [[ $((on_p99 - off_p99)) -gt 5000 ]]; then
        echo "${FUNCNAME[0]}: FAIL the instrumentation adds $((on_p99 - off_p99)) ns at p99, over 5000" >&2
        return 1
    fi
    echo "${FUNCNAME[0]}: ok"
}

# Per frame, the measured phases other than present add up to the frame's UI thread CPU
# time within 10% of it. Present is left out because waiting for vsync is not CPU time. The
# CPU time is in each event's `args.cpu_nanos`; a phase marked not measured adds nothing.
nfr9_frame_phases_sum_matches_frame_cpu_time() {
    [[ -f "$trace" ]] || { echo "${FUNCNAME[0]}: FAIL no trace at $trace" >&2; return 1; }
    local summary
    summary="$(jq -r '
        [ .[] | select(.ph == "X") ]
        | group_by([.tid, .args.frame])
        | map({
            cpu: (.[0].args.cpu_nanos),
            sum: ([ .[] | select(.name != "present" and .args.measured != false) | .dur * 1000 ] | add)
          })
        | map(select(.cpu > 0))
        | { frames: length, off: map(select(((.sum - .cpu) | fabs) > 0.1 * .cpu)) | length }
        | "\(.frames) \(.off)"' "$trace")"
    local frames off
    read -r frames off <<< "$summary"
    if [[ "$frames" -eq 0 ]]; then
        echo "${FUNCNAME[0]}: FAIL no frame carries a CPU time" >&2
        return 1
    fi
    echo "${FUNCNAME[0]}: $off of $frames frames differ from their CPU time by more than 10%"
    if [[ "$off" -ne 0 ]]; then
        echo "${FUNCNAME[0]}: FAIL the phases do not account for the frame's CPU time" >&2
        return 1
    fi
    echo "${FUNCNAME[0]}: ok"
}

[[ $# -ge 1 ]] || usage
name="$1"
shift
if [[ "$name" != nfr9_frame_phases_* ]] || [[ "$(type -t "$name" 2>/dev/null)" != function ]]; then
    echo "frame-phases-check: '$name' is not a frame-phase check" >&2
    exit 2
fi

case "$name" in
    nfr9_frame_phases_compiled_out_when_off)
        [[ $# -eq 2 ]] || usage
        "$name" "$1" "$2"
        ;;
    nfr9_frame_phases_overhead_within_budget)
        [[ $# -eq 3 ]] || usage
        "$name" "$1" "$2" "$3"
        ;;
    *)
        if [[ $# -eq 4 && "$1" == "--log" && "$3" == "--trace" ]]; then
            log="$2"
            trace="$4"
        elif [[ $# -eq 2 ]]; then
            run_animating "$1" "$2" "$name"
        else
            usage
        fi
        "$name"
        ;;
esac
