#!/usr/bin/env bash
# Whether `system-ui` text on the macOS Kotlin/Native renderer is as wide as CoreText and
# Chromium set it.
#
# Usage: text-width-check.sh <capture directory>
#
# The directory is what the renderer's test fr40_system_ui_pangram_screen_before_and_after_the_platform_face
# (renderer/desktop/test/SystemUiTextTest.kt, linked into renderer/macos/test/) writes when
# COMPOSE_RUST_TEXT_CAPTURE names it:
#   system-ui-widths.tsv    every line of the pangram screen, measured and drawn, in two states;
#   system-ui-before.png    the screen in the toolkit's default family, which is what the
#                           renderer set interface text in before it took the platform's face;
#   system-ui-after.png     the screen in the platform's face, SF by name, tracked and at its
#                           optical size.
#
# The widths of the regular pangram at 11, 13 and 20px in the after state are held to the
# widths CoreText and Chromium set it at, within a pixel, the same numbers and tolerance the
# renderer's own test holds them to. Every row of both states goes into a table on standard
# output, so a run says what moved and by how much. The pictures are not compared here: they
# are kept for a person to compare by eye.
set -uo pipefail

# The regular pangram's width in CoreText and Chromium, by size in px, recorded in VS Code on
# macOS. A row of the after state at one of these sizes has to be within TOLERANCE of it.
REFERENCE_WIDTHS="11:234.11 13:270.12 20:388.66"
TOLERANCE=1

# check_system_ui_widths <widths.tsv>
#
# Prints a Markdown table of every row and a line per reference size, and answers 0 where
# every reference size is there and within the tolerance, 1 otherwise.
check_system_ui_widths() {
    local tsv="$1"
    if [[ ! -s "$tsv" ]]; then
        echo "FAIL no widths at $tsv: the macOS renderer's test did not write them (is COMPOSE_RUST_TEXT_CAPTURE passed to the test run?)"
        return 1
    fi
    awk -F '\t' -v references="$REFERENCE_WIDTHS" -v tolerance="$TOLERANCE" '
        BEGIN {
            count = split(references, pairs, " ")
            for (i = 1; i <= count; i++) {
                split(pairs[i], pair, ":")
                want[pair[1] + 0] = pair[2] + 0
                order[i] = pair[1] + 0
            }
        }
        NR == 1 {
            if ($1 != "state" || $6 != "measured") {
                print "FAIL the widths file does not start with the expected header: " $0
                bad = 1
                exit
            }
            print "| state | line | size | weight | italic | measured | drawn |"
            print "|---|---|---:|---:|---|---:|---:|"
            next
        }
        NF >= 7 {
            printf "| %s | %s | %s | %s | %s | %.2f | %.2f |\n", $1, $2, $3, $4, $5, $6, $7
            key = $2 "@" ($3 + 0)
            if ($1 == "before") before[key] = $6 + 0
            if ($1 == "after" && $2 == "regular" && ($3 + 0) in want) got[$3 + 0] = $6 + 0
            if ($1 == "after") after[key] = $6 + 0
            next
        }
        { print "FAIL a row with " NF " fields: " $0; bad = 1 }
        END {
            if (bad && NR <= 1) exit 1
            print ""
            for (i = 1; i <= count; i++) {
                size = order[i]
                if (!(size in got)) {
                    printf "FAIL regular pangram at %spx: no row in the after state\n", size
                    bad = 1
                    continue
                }
                off = got[size] - want[size]
                if (off < 0) off = -off
                moved = ""
                key = "regular@" size
                if (key in before) moved = sprintf(", %.2f px before", before[key])
                if (off <= tolerance) {
                    printf "ok   regular pangram at %spx: %.2f px, Chromium %.2f px (%.2f off%s)\n", size, got[size], want[size], off, moved
                } else {
                    printf "FAIL regular pangram at %spx: %.2f px, Chromium %.2f px (%.2f off, more than %s%s)\n", size, got[size], want[size], off, tolerance, moved
                    bad = 1
                }
            }
            exit bad ? 1 : 0
        }
    ' "$tsv"
}

if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
    if [[ $# -ne 1 ]]; then
        echo "usage: $0 <capture directory>" >&2
        exit 2
    fi
    dir="$1"
    status=0
    check_system_ui_widths "$dir/system-ui-widths.tsv" || status=1
    for picture in system-ui-before.png system-ui-after.png; do
        if [[ -s "$dir/$picture" ]]; then
            echo "kept $picture"
        else
            echo "FAIL $picture was not written"
            status=1
        fi
    done
    exit $status
fi
