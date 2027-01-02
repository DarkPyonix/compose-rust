#!/usr/bin/env bash
# Drags files onto an application from another process, with real mouse input, and fails unless
# the application hears them. macOS and Windows; check-linux-input-access.sh does the drop on
# Linux, over XDND.
#
# Usage: check-file-drop.sh <application> <output directory>
#
#   <application>  the consumer fixture (compose-rust/tests/fixtures/consumer), which with
#                  --input-check draws a FileDropTarget and prints what it hears
#   <output directory>  where the logs, the drag tool and the dragged files go
#
# Two drags. Two files let go over the target arrive as two paths in one event, with a space
# and Korean in the names. Files that come over the target and go away again are told as an
# entry and a leave, and no drop.
#
# The drag tool is file-drag.c or file-drag.m. It needs a desktop, a mouse nobody else is
# moving, and on macOS the permission to post mouse events; without them it says so and this
# fails, because a check that did not run has shown nothing.
set -euo pipefail

if [[ $# -ne 2 ]]; then
    echo "usage: $0 <application> <output directory>" >&2
    exit 2
fi
app="$1"
mkdir -p "$2"
out="$(cd "$2" && pwd)"
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
host_log="$out/host.log"
drag_log="$out/drag.log"
: >"$host_log"
: >"$drag_log"

fail() {
    echo "fail  $1" >&2
    shift
    for line in "$@"; do echo "      $line" >&2; done
    echo "-- what the application heard" >&2
    cat "$host_log" >&2
    echo "-- the last drags" >&2
    tail -20 "$drag_log" >&2
    exit 1
}

case "$(uname -s)" in
    Darwin)
        tool="$out/file-drag"
        cc -fobjc-arc -O1 "$here/file-drag.m" -framework AppKit -o "$tool"
        native() { echo "$1"; }
        ;;
    MINGW*|MSYS*|CYGWIN*)
        tool="$out/file-drag.exe"
        (
            cd "$out"
            MSYS_NO_PATHCONV=1 cl.exe /nologo /W3 /O1 /Fefile-drag.exe "$(cygpath -w "$here/file-drag.c")" \
                user32.lib ole32.lib shell32.lib uuid.lib
        )
        native() { cygpath -w "$1"; }
        ;;
    *)
        echo "this drags on macOS and Windows only (this is $(uname -s))" >&2
        exit 2
        ;;
esac

first="$out/dropped file.txt"
second="$out/두 번째.txt"
: >"$first"
: >"$second"

"$app" --input-check >"$host_log" 2>&1 &
app_pid=$!
trap 'kill "$app_pid" 2>/dev/null || true' EXIT
sleep 5
kill -0 "$app_pid" 2>/dev/null || fail "the application ended before anything was dragged"

# macOS finds the window by its process, Windows by the title a window nobody named has.
target="$app_pid"
[[ "$(uname -s)" == Darwin ]] || target="compose-rust"

# drag <y> drop|leave: one drag to that height of the window. Status 1 is a drag the window did
# not take, which is an answer; anything else but 0 is a drag that was not made.
drag() {
    local status=0
    echo "-- $2 at 80,$1" >>"$drag_log"
    MSYS_NO_PATHCONV=1 "$tool" "$target" 80 "$1" "$2" "$(native "$first")" "$(native "$second")" \
        >>"$drag_log" 2>&1 || status=$?
    [[ "$status" -le 1 ]] || fail "the drag could not be made (status $status)"
    kill -0 "$app_pid" 2>/dev/null || fail "the application ended during a drag"
    sleep 0.5
}

# The target sits below the field and the button and is one line high, so the height is tried
# down the column until the application hears a drop.
found=""
for y in $(seq 40 10 340); do
    drag "$y" drop
    if grep -q 'input-check: dropped = ' "$host_log"; then
        found="$y"
        break
    fi
done
[[ -n "$found" ]] || fail "files dropped on the window did not reach the application"

[[ "$(grep -c 'input-check: dropped = ' "$host_log")" -eq 1 ]] || fail "one drop was heard more than once"
grep -q 'input-check: files entered' "$host_log" || fail "the files were dropped without having come over the target"
# The paths are apart by a zero byte. macOS gives a name in decomposed form, so the names are
# compared composed.
heard="$(sed -n 's/.*input-check: dropped = //p' "$host_log" | tr -d '\r' | tr '\0' '\n' |
    perl -CSD -MUnicode::Normalize -ne 'chomp; s{.*[/\\]}{}; print NFC($_), "\n"')"
[[ "$heard" == "$(printf 'dropped file.txt\n두 번째.txt')" ]] ||
    fail "the paths heard are not the two files dropped, in their order" "heard: $heard"
echo "ok    two files dropped at 80,$found arrived as two paths in one event"

before="$(wc -l <"$host_log")"
drag "$found" leave
after="$(tail -n "+$((before + 1))" "$host_log" | tr -d '\r' | grep 'input-check: ' || true)"
[[ "$after" == "$(printf 'input-check: files entered\ninput-check: files left')" ]] ||
    fail "files that came over the target and went away were not told as one entry and one leave" "heard: $after"
echo "ok    files that went away again were told as an entry and a leave, with no drop"
