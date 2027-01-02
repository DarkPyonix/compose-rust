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

# Android's own bridge, read by a real accessibility service on the emulator
# (renderer/android/accessibility-counter/), which logs under the tag compose-rust-a11y
# `connected=1 millis=<t> events=<E> content_changed=<C> window_changed=<W> saw_window=<0|1>`
# once a second. An animation that changes no semantics sends no content change after the
# first second, and the service must have connected and seen the application's window, so a
# service that heard nothing never passes.
nfr9_accessibility_android_animation_sends_nothing() { judge=android_nothing; }

# The control for that check: the same screen changes its words once, and the service hears
# at least one content change. Without it, a silent service would read as a quiet screen.
nfr9_accessibility_android_service_hears_a_label_change() { judge=android_control; }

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

# The names the accessibility's entry point can have in a backtrace. Kotlin/Native writes a
# function as `kfun:<package>.<Class>#describeForReaders(kotlin.Boolean){}`, a default-argument
# bridge adds `$default`, and a demangled form keeps only `ComposeWindow.describeForReaders`.
# Every one of them contains the plain name, which is what is matched.
describe_symbol=describeForReaders

# The debug symbols for [app]: its dSYM beside it, or the one DXC_DSYM names.
dsym_of() {
    local app="$1"
    if [[ -n "${DXC_DSYM:-}" && -d "$DXC_DSYM" ]]; then
        echo "$DXC_DSYM"
    elif [[ -d "$app.dSYM" ]]; then
        echo "$app.dSYM"
    fi
}

# Whether the symbol can be seen at all, in the binary or its dSYM. A profile that cannot see
# it would read every frame as costing nothing, which is exactly the answer (a) wants, so a
# blind profile is a failure and never a pass.
symbol_visible() {
    local app="$1" dsym
    if nm -j "$app" 2>/dev/null | grep >/dev/null -c "$describe_symbol"; then
        return 0
    fi
    dsym="$(dsym_of "$app")"
    if [[ -n "$dsym" ]]; then
        local dwarf
        for dwarf in "$dsym"/Contents/Resources/DWARF/*; do
            nm -j "$dwarf" 2>/dev/null | grep >/dev/null -c "$describe_symbol" && return 0
        done
    fi
    return 1
}

# Records [app] on [screen] with the Time Profiler and prints, on one line, the p99 over
# 8.33 ms frame slots of the main thread's time under the accessibility entry point in
# milliseconds, then the samples recorded, the main thread's samples, and the main thread's
# samples under the entry point.
profile_p99() {
    local app="$1" screen="$2" out="$3"
    local trace="$out/$name$screen.trace" xml="$out/$name$screen.xml" dsym
    rm -rf "$trace"
    DXC_ACCESSIBILITY_READER=1 xcrun xctrace record --template 'Time Profiler' --time-limit "${seconds}s" \
        --output "$trace" --launch -- "$app" "$screen" > "$out/$name$screen.record.log" 2>&1 || true
    dsym="$(dsym_of "$app")"
    if [[ -n "$dsym" ]]; then
        xcrun xctrace symbolicate --input "$trace" --dsym "$dsym" > "$out/$name$screen.symbolicate.log" 2>&1 || true
    fi
    xcrun xctrace export --input "$trace" \
        --xpath '/trace-toc/run[@number="1"]/data/table[@schema="time-profile"]' > "$xml" || true
    # One row per sample: its time, its thread and its backtrace, where a frame is written
    # in full the first time and by reference after.
    awk -v slot_ns=8333333 -v symbol="$describe_symbol" '
        function note_names(text,    piece, id, fname) {
            while (match(text, /<frame id="[0-9]+" name="[^"]*"/)) {
                piece = substr(text, RSTART, RLENGTH)
                id = piece; sub(/.*id="/, "", id); sub(/".*/, "", id)
                fname = piece; sub(/.*name="/, "", fname); sub(/"$/, "", fname)
                names[id] = fname
                if (index(fname, symbol) > 0) hit = 1
                text = substr(text, RSTART + RLENGTH)
            }
        }
        /<row>/ { inrow = 1; hit = 0; main = 0; t = -1; weight = 1000000 }
        { note_names($0) }
        inrow && /<sample-time/ { s = $0; sub(/.*<sample-time[^>]*>/, "", s); sub(/<.*/, "", s); t = s + 0 }
        inrow && /<weight/ { w = $0; sub(/.*<weight[^>]*>/, "", w); sub(/<.*/, "", w); if (w + 0 > 0) weight = w + 0 }
        inrow && /fmt="Main Thread/ { main = 1 }
        inrow {
            rest = $0
            while (match(rest, /<frame ref="[0-9]+"/)) {
                r = substr(rest, RSTART, RLENGTH); sub(/.*ref="/, "", r); sub(/"/, "", r)
                if (index(names[r], symbol) > 0) hit = 1
                rest = substr(rest, RSTART + RLENGTH)
            }
        }
        /<\/row>/ {
            inrow = 0
            if (t >= 0) {
                samples++
                slot = int(t / slot_ns)
                if (first == "" || slot < first) first = slot
                if (slot > last) last = slot
                if (main) mains++
                if (main && hit) { spent[slot] += weight; hits++ }
            }
        }
        END {
            if (samples == 0) { printf "none 0 0 0\n"; exit }
            n = 0
            for (s = first; s <= last; s++) values[n++] = spent[s] + 0
            for (i = 1; i < n; i++) { v = values[i]; j = i - 1; while (j >= 0 && values[j] > v) { values[j + 1] = values[j]; j-- }; values[j + 1] = v }
            k = int(0.99 * (n - 1))
            printf "%.3f %d %d %d\n", values[k] / 1000000, samples, mains + 0, hits + 0
        }
    ' "$xml"
}

judge_cost() {
    local app="$1" out="$2" still busy
    if ! symbol_visible "$app"; then
        echo "$name: FAIL $describe_symbol is in neither $app nor a dSYM beside it (or DXC_DSYM), so a profile could not tell its cost from zero"
        return 1
    fi
    read -r still still_samples still_main still_hits <<< "$(profile_p99 "$app" --accessibility-still "$out")"
    read -r busy busy_samples busy_main busy_hits <<< "$(profile_p99 "$app" --accessibility-one-label "$out")"
    echo "$name: (a) no semantics change, p99 $still ms a frame under $describe_symbol ($still_hits of $still_main main-thread samples, $still_samples in all)"
    echo "$name: (b) one label of 1000 changing, p99 $busy ms a frame under $describe_symbol ($busy_hits of $busy_main main-thread samples, $busy_samples in all)"
    if [[ "$still" == none || "$busy" == none || "$still_main" -eq 0 || "$busy_main" -eq 0 ]]; then
        echo "$name: FAIL the profiler recorded no main-thread samples, so there is nothing to judge"
        return 1
    fi
    # (b) describes on every frame with a reader listening. A profile that finds no sample
    # under the entry point there is not seeing it, and its zero for (a) means nothing.
    if [[ "$busy_hits" -eq 0 ]]; then
        echo "$name: FAIL no sample under $describe_symbol even with a label changing every frame: the profile cannot see the accessibility"
        return 1
    fi
    if ! awk -v v="$still" 'BEGIN { exit !(v == 0) }'; then
        echo "$name: FAIL (a) costs $still ms a frame where a pure Compose window costs nothing"
        return 1
    fi
    echo "$name: ok"
}

# Judges the accessibility service's lines in [log].
judge_android() {
    local log="$1" line
    if ! grep -q "compose-rust-a11y: connected=1" "$log"; then
        echo "$name: FAIL the accessibility service never connected"
        return 1
    fi
    line="$(awk '
        index($0, "compose-rust-a11y: connected=1 ") {
            for (i = 1; i <= NF; i++) { split($i, kv, "="); v[kv[1]] = kv[2] }
            # The settle is the first second after the window of the application appeared, not
            # after the service connected, which is before the application starts.
            if (tw == "" && v["saw_window"] + 0 == 1) tw = v["millis"] + 0
            if (!started && tw != "" && v["millis"] + 0 >= tw + 1000) { started = 1; c0 = v["content_changed"] + 0; t0 = v["millis"] + 0 }
            c1 = v["content_changed"] + 0; t1 = v["millis"] + 0; e1 = v["events"] + 0; seen = v["saw_window"] + 0
        }
        END { if (started && t1 - t0 >= 2000) printf "%d %d %d %.2f\n", c1 - c0, e1, seen, (t1 - t0) / 1000 }
    ' "$log")"
    if [[ -z "$line" ]]; then
        echo "$name: FAIL the service did not report two seconds past the first second after the window appeared"
        return 1
    fi
    read -r changed events seen seconds_judged <<< "$line"
    echo "$name: $changed content changes over $seconds_judged s after the first second, $events events in all, window seen: $seen"
    if [[ "$seen" -ne 1 ]]; then
        echo "$name: FAIL the service never saw the application's window, so its silence means nothing"
        return 1
    fi
    case "$judge" in
        android_nothing)
            if [[ "$changed" -ne 0 ]]; then
                echo "$name: FAIL $changed content changes where nothing a reader is told changed"
                return 1
            fi
            ;;
        android_control)
            if [[ "$changed" -lt 1 ]]; then
                echo "$name: FAIL the words changed and the service heard no content change"
                return 1
            fi
            ;;
    esac
    echo "$name: ok"
}

if [[ "$2" == "--log" ]]; then
    log="$3"
    [[ -f "$log" ]] || { echo "$name: FAIL no log at $log" >&2; exit 1; }
    case "$judge" in
        android_*) judge_android "$log" ;;
        *) judge_log "$log" ;;
    esac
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
