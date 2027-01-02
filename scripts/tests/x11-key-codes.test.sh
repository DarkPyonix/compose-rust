#!/usr/bin/env bash
# The X11 window reads the shared key table and the shared input method model.
#
# The table is the fork's common X11Keys.kt and the model its ImeComposition.kt; the code itself
# is checked there, by X11KeysTest and X11EventsTest. What is checked here, at the commit the
# renderer pins, is that the window asks the shared code and what the table answers.
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
source "$repo_root/scripts/tests/fork-window.sh"
fork_window_or_skip "$repo_root"
native_window="$fork_window/native/linux/src/X11Window.kt"
table="$fork_window/common/src/org/thisisthepy/compose/window/X11Keys.kt"
status=0
fail() { echo "FAIL: $1"; status=1; }

for file in "$native_window" "$table"; do
    [[ -f "$file" ]] || { echo "FAIL: missing $file"; exit 1; }
done

grep -q 'keyEventsFor(' "$native_window" \
    || fail "the X11 window does not decide a key's events with the shared rule"
grep -q 'fun x11KeyNumber(' "$table" || fail "the shared key table is gone from common"

# What the table answers: the shortcut
# letters on the shared board (zero is the A key, so an unknown key must not be zero), a digit,
# the named keys, and -1 for a key with no number.
# A table may sit on one line, and a sed range would then run on into the next table, so the
# lines are read up to the first closing parenthesis, the opening line included.
hex_list() { awk -v name="$1" 'index($0, "val " name " = intArrayOf(") && $0 ~ /^(private |internal )?val / { on = 1 }
        on { print } on && /\)/ { exit }' "$table" | tr -d '\n' |
    sed -E 's/.*intArrayOf\(//; s/\).*//' | tr ',' '\n' | sed -E 's/ //g' | grep . ; }
letters=($(hex_list APPKIT_LETTERS))
digits=($(hex_list APPKIT_DIGITS))
[[ ${#letters[@]} -eq 26 ]] || fail "the shared letter table has ${#letters[@]} entries, not 26"
[[ ${#digits[@]} -eq 10 ]] || fail "the shared digit table has ${#digits[@]} entries, not 10"
function_keys=($(hex_list APPKIT_FUNCTION_KEYS))
[[ ${#function_keys[@]} -eq 12 ]] || fail "the shared function key table has ${#function_keys[@]} entries, not 12 (F1 to F12)"
[[ "${function_keys[0]:-}" == 0x7A ]] || fail "F1 is not key 122 in the shared table"
grep -Eq 'XK_MENU -> 0x6E' "$table" || fail "the Menu key is not key 110 in the shared table"
letter() { printf '%d' "${letters[$(( $(printf '%d' "'$1") - 97 ))]}"; }
got="c $(letter c)
v $(letter v)
x $(letter x)
z $(letter z)
a $(letter a)
5 $(printf '%d' "${digits[5]}")"
expected="c 8
v 9
x 7
z 6
a 0
5 23"
[[ "$got" == "$expected" ]] || fail "the shared key table answers differently from the shared board: $(diff <(echo "$expected") <(echo "$got") | tr '\n' ' ')"
grep -Eq 'XK_RETURN, XK_KP_ENTER -> 0x24' "$table" || fail "Return is not key 36 in the shared table"
grep -Eq 'XK_INSERT -> 0x72' "$table" || fail "Insert is not key 114 in the shared table"
grep -Eq 'else -> NO_KEY' "$table" || fail "a key the table does not know does not answer NO_KEY"
grep -Eq 'const val NO_KEY = -1' "$table" || fail "NO_KEY is not -1, and zero is the A key"

[[ $status -eq 0 ]] && echo "the X11 window reads the shared key table: ok"
exit $status
