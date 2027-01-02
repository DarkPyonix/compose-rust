#!/usr/bin/env bash
# The Linux renderer names every Host function it calls, so that the application's link
# resolves them.
#
# The renderer is a static archive inside the application, so it refers to the Host's functions
# at link time through the generated cinterop definition, linux/cinterop/host.def. A name
# missing there is looked up at run time instead, in an executable that exports nothing it was
# not asked to, and the renderer dies calling it after the window has started to come up.
#
# Nothing here needs Linux. Three lists have to agree and all three are in the tree: what the
# definition references, what the Host defines, and what the renderer looks up.
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$repo_root"

references=renderer/linux/cinterop/host.def
host=compose-rust/src/boundary.rs
renderer=renderer/linux/src/IosHostConnection.kt

for file in "$references" "$host" "$renderer"; do
    [[ -f "$file" ]] || { echo "fail  $file is missing" >&2; exit 1; }
done

referenced="$(grep -oE '^extern void compose_rust_host_[a-z_]+\(' "$references" |
    sed 's/^extern void //; s/($//' | sort -u)"
defined="$(grep -oE 'fn compose_rust_host_[a-z_]+' "$host" | sed 's/fn //' | sort -u)"
called="$(grep -oE 'lookup<[A-Za-z]+>\("compose_rust_host_[a-z_]+"\)' "$renderer" |
    sed 's/.*("//; s/")//' | sort -u)"

failures=0
compare() {
    local what="$1" left="$2" right="$3" left_name="$4" right_name="$5"
    local only_left only_right
    only_left="$(comm -23 <(echo "$left") <(echo "$right"))"
    only_right="$(comm -13 <(echo "$left") <(echo "$right"))"
    if [[ -n "$only_left" || -n "$only_right" ]]; then
        echo "fail  $what" >&2
        [[ -z "$only_left" ]] || echo "      only in $left_name: $(echo $only_left)" >&2
        [[ -z "$only_right" ]] || echo "      only in $right_name: $(echo $only_right)" >&2
        failures=$((failures + 1))
    fi
}

[[ -n "$referenced" ]] || {
    echo "fail  $references references no Host function" >&2
    echo "      The renderer could then not call back into the application." >&2
    exit 1
}

compare "the renderer calls a different set than the definition references" \
    "$called" "$referenced" "$renderer" "$references"
compare "the Host defines a different set than the definition references" \
    "$defined" "$referenced" "the Host" "$references"

# No library travels beside the executable to make it export them: an application that names one
# is not one executable.
if grep -q 'compose_rust_host_exports' compose-rust/build.rs compose-rust/src/boundary.rs; then
    echo "fail  the Host still links libcompose_rust_host_exports.so" >&2
    echo "      An application that needs a library beside it is not one executable." >&2
    failures=$((failures + 1))
fi

if [[ "$failures" -gt 0 ]]; then
    echo "a Host function missing here is one the renderer cannot call on Linux" >&2
    exit 1
fi
echo "ok    $(echo "$referenced" | wc -l | tr -d ' ') host functions are referenced, called and defined alike"
