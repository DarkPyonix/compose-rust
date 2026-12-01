#!/usr/bin/env bash
# Usage: ./scripts/tests/frame-clock-check.test.sh
#
# The frame clock judge in .github/scripts/frame-clock-check.sh, on logs written here: a real
# display clock is held to 0.95 * D <= H <= D, a fallback clock only to H <= D and H > 0.
set -uo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
check="$root/.github/scripts/frame-clock-check.sh"
name=nfr9_one_frame_clock_per_window_linux_host_frames_equal_clock_ticks
dir="$root/.scratch/frame-clock-check-test"
mkdir -p "$dir"
failures=0

# A log of five lines a second apart, the Host given <per> frames a second against <ticks>.
write_log() {
    local clock="$1" per="$2" ticks="$3" i
    for i in 0 1 2 3 4; do
        echo "compose-rust: frame clock window=1 host_frames=$((i * per)) display_ticks=$((i * ticks)) millis=$((i * 1000 + 5)) clock=$clock"
    done > "$dir/log"
}

expect() {
    local want="$1" label="$2"
    if "$check" "$name" --log "$dir/log" > "$dir/out" 2>&1; then got=pass; else got=fail; fi
    if [[ "$got" == "$want" ]]; then
        echo "ok    $label"
    else
        echo "FAIL  $label: expected $want, got $got" >&2
        sed 's/^/        /' "$dir/out" >&2
        failures=$((failures + 1))
    fi
}

write_log fallback-60hz 30 60; expect pass "a fallback clock passes well under 95% of its ticks"
write_log fallback-60hz 61 60; expect fail "a fallback clock fails above its ticks"
write_log fallback-60hz 0 60; expect fail "a fallback clock fails a window given no Host frame"
write_log displaylink 59 60; expect pass "a display clock passes at 59 of 60"
write_log displaylink 50 60; expect fail "a display clock fails under 95% of its ticks"
write_log displaylink 61 60; expect fail "a display clock fails above its ticks"

rm -f -- "${dir:?}/log" "${dir:?}/out"
exit "$failures"
