#!/usr/bin/env bash
# Checks that a window's accessibility costs nothing on a frame where no semantics changed,
# sends only the nodes that did change, does nothing while no reader listens, and answers a
# reader on the scene's own thread. Each check runs an application (or judges a log another
# script collected) with the renderer reporting what its accessibility did.
#
# With DXC_REPORT_ACCESSIBILITY set the renderer writes, once a second per window,
#
#   compose-rust: accessibility window=<n> millis=<t> frames=<F> described=<D> sent=<S> reader_queries=<Q> off_thread=<O>
#
# each counted from when the window opened: F frames drawn, D semantics nodes described,
# S platform elements created, changed or removed (with the notifications that go with
# them), Q queries a reader made of the window, and O of those that arrived on a thread
# other than the scene's. With DXC_ACCESSIBILITY_READER set the window counts as having a
# reader from its first frame, the way it does once a reader has asked it something; this is
# for a machine where no outside reader is trusted, which a CI runner is. The first second
# is left out (the window is still starting) and what is judged is the difference between
# the line after it and the last line.
#
# The application is the consumer fixture: `--accessibility-still` is a box whose width
# changes on every frame and whose semantics never change; `--accessibility-one-label` is a
# thousand lines of which one changes its text on every frame.
#
# Usage: accessibility-update-check.sh <check> <application> <output directory>
#        accessibility-update-check.sh <check> --log <log>
#
# <check> is one of the functions below, each named after the requirement it checks. An
# unknown check is an error.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# What the run is: the screen it opens, whether a reader listens, and what is judged.
reader=1
argument=--accessibility-still
judge=nothing_sent
outside_reader=""

# An animation that changes no semantics, with a reader listening: nothing described and
# nothing sent after the first frame.
nfr9_accessibility_animation_without_semantics_change_sends_nothing() { :; }

# One label of a thousand changes on every frame, with a reader listening: at most one node
# described and one element sent a frame.
nfr9_accessibility_one_node_change_updates_that_node_only() {
    argument=--accessibility-one-label
    judge=one_node_a_frame
}

# The same thousand lines with no reader at all: nothing described and nothing sent.
nfr9_accessibility_no_reader_describes_nothing() {
    argument=--accessibility-one-label
    reader=0
    judge=nothing_sent
}

# A real AT-SPI client reads the window for the whole run: it asked, and every question
# arrived on the scene's thread.
nfr9_accessibility_linux_reader_query_arrives_on_the_scene_thread() {
    reader=0
    judge=queries_on_scene_thread
    outside_reader=atspi
}

# A real UI Automation client reads the window for the whole run, the same judgement.
nfr9_accessibility_windows_reader_query_arrives_on_the_scene_thread() {
    reader=0
    judge=queries_on_scene_thread
    outside_reader=uia
}

# The platform's own bridge on iOS and Android: an animation that changes no semantics sends
# nothing. Judged from a log the simulator or emulator script collected.
nfr9_accessibility_ios_animation_sends_nothing() { :; }
nfr9_accessibility_android_animation_sends_nothing() { :; }

# What accessibility costs a frame, measured the way the requirement says: a Time Profiler
# recording of the macOS release build, the samples under describeForReaders counted per
# 8.33 ms frame slot, and the p99 of that. (a), an animation that changes no semantics with a
# reader listening, must be zero within what the profiler can see. (b), one label of a
# thousand changing every frame, is reported; its bound is the measured value with 50% on
# top once that is set.
nfr9_accessibility_cost_stays_inside_the_frame_budget() {
    judge=cost
}

usage() {
    echo "usage: $0 <check> <application> <output directory>" >&2
    echo "       $0 <check> --log <log>" >&2
    exit 2
}

[[ $# -eq 3 ]] || usage
name="$1"
if [[ "$name" != nfr9_accessibility_* ]] || [[ "$(type -t "$name" 2>/dev/null)" != function ]]; then
    echo "accessibility-update-check: '$name' is not an accessibility update check" >&2
    exit 2
fi
"$name"

seconds="${DXC_ACCESSIBILITY_SECONDS:-6}"

# Runs the application on [argument] for [seconds], with an outside reader when the check
# has one, and leaves its output in [log].
run_application() {
    local app="$1" log="$2"
    : > "$log"
    if [[ "$reader" == 1 ]]; then
        DXC_REPORT_ACCESSIBILITY=1 DXC_ACCESSIBILITY_READER=1 "$app" "$argument" > "$log" 2>&1 &
    else
        DXC_REPORT_ACCESSIBILITY=1 "$app" "$argument" > "$log" 2>&1 &
    fi
    local pid=$! client=""
    sleep 1
    case "$outside_reader" in
        atspi)
            python3 -I "$here/atspi-walk.py" --poll "$(basename "$app")" "$((seconds - 1))" > "$log.reader" 2>&1 &
            client=$!
            ;;
        uia)
            powershell.exe -NoProfile -Command "
                Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes
                \$end = (Get-Date).AddSeconds($((seconds - 1)))
                \$root = [System.Windows.Automation.AutomationElement]::RootElement
                \$process = [System.Windows.Automation.PropertyCondition]::new(
                    [System.Windows.Automation.AutomationElement]::ProcessIdProperty, $pid)
                \$asked = 0
                while ((Get-Date) -lt \$end) {
                    \$window = \$root.FindFirst([System.Windows.Automation.TreeScope]::Children, \$process)
                    if (\$window) {
                        \$all = \$window.FindAll([System.Windows.Automation.TreeScope]::Descendants,
                            [System.Windows.Automation.Condition]::TrueCondition)
                        foreach (\$e in \$all) { \$null = \$e.Current.BoundingRectangle; \$asked++ }
                    }
                    Start-Sleep -Milliseconds 100
                }
                Write-Output \"uia queries \$asked\"
            " > "$log.reader" 2>&1 &
            client=$!
            ;;
    esac
    sleep "$((seconds - 1))"
    [[ -n "$client" ]] && wait "$client" 2>/dev/null || true
    kill "$pid" 2>/dev/null || true
    sleep 1
    kill -9 "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
}

# The deltas of window 1's report lines between the first line after a second and the last,
# printed as "F D S Q O seconds", or nothing when there are too few lines to judge.
deltas() {
    awk '
        index($0, "compose-rust: accessibility window=1 ") {
            for (i = 1; i <= NF; i++) {
                split($i, kv, "=")
                v[kv[1]] = kv[2] + 0
            }
            if (!started && v["millis"] >= 1000) {
                started = 1
                f0 = v["frames"]; d0 = v["described"]; s0 = v["sent"]; q0 = v["reader_queries"]; o0 = v["off_thread"]; t0 = v["millis"]
            }
            f1 = v["frames"]; d1 = v["described"]; s1 = v["sent"]; q1 = v["reader_queries"]; o1 = v["off_thread"]; t1 = v["millis"]
        }
        END {
            if (started && t1 - t0 >= 2000) printf "%d %d %d %d %d %.2f\n", f1 - f0, d1 - d0, s1 - s0, q1 - q0, o1 - o0, (t1 - t0) / 1000
        }
    ' "$1"
}

judge_log() {
    local log="$1" line
    line="$(deltas "$log")"
    if [[ -z "$line" ]]; then
        echo "$name: FAIL the renderer reported under two seconds of accessibility after the first"
        return 1
    fi
    read -r frames described sent queries off seconds_judged <<< "$line"
    echo "$name: $frames frames, $described nodes described, $sent elements sent, $queries reader queries ($off off the scene thread) over $seconds_judged s"
    if [[ "$frames" -le 0 ]]; then
        echo "$name: FAIL the window drew no frame, so there was nothing to judge"
        return 1
    fi
    case "$judge" in
        nothing_sent)
            if [[ "$described" -ne 0 || "$sent" -ne 0 ]]; then
                echo "$name: FAIL $described nodes described and $sent elements sent where nothing should be"
                return 1
            fi
            ;;
        one_node_a_frame)
            if [[ "$described" -gt "$frames" || "$sent" -gt "$frames" ]]; then
                echo "$name: FAIL more than one node a frame: $described described and $sent sent over $frames frames"
                return 1
            fi
            if [[ "$sent" -eq 0 ]]; then
                echo "$name: FAIL the changing label was never sent"
                return 1
            fi
            ;;
        queries_on_scene_thread)
            if [[ "$queries" -le 0 ]]; then
                echo "$name: FAIL the reader's questions never reached the window"
                return 1
            fi
            if [[ "$off" -ne 0 ]]; then
                echo "$name: FAIL $off of $queries reader queries arrived off the scene thread"
                return 1
            fi
            ;;
    esac
    echo "$name: ok"
}

# Records [app] on [screen] with the Time Profiler and prints the p99, over 8.33 ms frame
# slots, of the main thread's time under describeForReaders, in milliseconds.
profile_p99() {
    local app="$1" screen="$2" out="$3"
    local trace="$out/$name$screen.trace" xml="$out/$name$screen.xml"
    rm -rf "$trace"
    DXC_ACCESSIBILITY_READER=1 xcrun xctrace record --template 'Time Profiler' --time-limit "${seconds}s" \
        --output "$trace" --launch -- "$app" "$screen" > "$out/$name$screen.record.log" 2>&1 || true
    xcrun xctrace export --input "$trace" \
        --xpath '/trace-toc/run[@number="1"]/data/table[@schema="time-profile"]' > "$xml"
    # One row per sample: its time, its thread and its backtrace, where a frame is written
    # in full the first time and by reference after. The samples on the main thread whose
    # backtrace has describeForReaders are the accessibility's.
    awk -v slot_ns=8333333 '
        {
            line = $0
            while (match(line, /<frame id="[0-9]+" name="[^"]*"/)) {
                piece = substr(line, RSTART, RLENGTH)
                id = piece; sub(/.*id="/, "", id); sub(/".*/, "", id)
                fname = piece; sub(/.*name="/, "", fname); sub(/"$/, "", fname)
                names[id] = fname
                line = substr(line, RSTART + RLENGTH)
            }
        }
        /<row>/ { inrow = 1; hit = 0; main = 0; t = -1; weight = 1000000 }
        inrow && /<sample-time/ { s = $0; sub(/.*<sample-time[^>]*>/, "", s); sub(/<.*/, "", s); t = s + 0 }
        inrow && /<weight/ { w = $0; sub(/.*<weight[^>]*>/, "", w); sub(/<.*/, "", w); if (w + 0 > 0) weight = w + 0 }
        inrow && /fmt="Main Thread/ { main = 1 }
        inrow && /describeForReaders/ { hit = 1 }
        inrow {
            rest = $0
            while (match(rest, /<frame ref="[0-9]+"/)) {
                r = substr(rest, RSTART, RLENGTH); sub(/.*ref="/, "", r); sub(/"/, "", r)
                if (index(names[r], "describeForReaders") > 0) hit = 1
                rest = substr(rest, RSTART + RLENGTH)
            }
        }
        /<\/row>/ {
            inrow = 0
            if (t >= 0) {
                slot = int(t / slot_ns)
                if (first == "" || slot < first) first = slot
                if (slot > last) last = slot
                if (main && hit) spent[slot] += weight
            }
        }
        END {
            if (first == "") { print "none"; exit }
            n = 0
            for (s = first; s <= last; s++) values[n++] = spent[s] + 0
            # Sorted by insertion, which is enough for the few hundred slots of a run.
            for (i = 1; i < n; i++) { v = values[i]; j = i - 1; while (j >= 0 && values[j] > v) { values[j + 1] = values[j]; j-- }; values[j + 1] = v }
            k = int(0.99 * (n - 1))
            printf "%.3f\n", values[k] / 1000000
        }
    ' "$xml"
}

judge_cost() {
    local app="$1" out="$2" still busy
    still="$(profile_p99 "$app" --accessibility-still "$out")"
    busy="$(profile_p99 "$app" --accessibility-one-label "$out")"
    echo "$name: (a) no semantics change, p99 $still ms a frame under describeForReaders"
    echo "$name: (b) one label of 1000 changing, p99 $busy ms a frame under describeForReaders"
    if [[ "$still" == none || "$busy" == none ]]; then
        echo "$name: FAIL the profiler recorded no samples"
        return 1
    fi
    if ! awk -v v="$still" 'BEGIN { exit !(v == 0) }'; then
        echo "$name: FAIL (a) costs $still ms a frame where a pure Compose window costs nothing"
        return 1
    fi
    echo "$name: ok"
}

if [[ "$2" == "--log" ]]; then
    log="$3"
    [[ -f "$log" ]] || { echo "$name: FAIL no log at $log" >&2; exit 1; }
    judge_log "$log"
    exit $?
fi

app="$2"
out="$3"
mkdir -p "$out"
if [[ "$judge" == cost ]]; then
    judge_cost "$app" "$out"
    exit $?
fi
log="$out/$name.log"
run_application "$app" "$log"
if ! judge_log "$log"; then
    echo "--- $log" >&2
    tail -n 40 "$log" >&2
    [[ -f "$log.reader" ]] && { echo "--- $log.reader" >&2; tail -n 20 "$log.reader" >&2; }
    exit 1
fi
