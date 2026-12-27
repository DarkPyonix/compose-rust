#!/usr/bin/env bash
# The last step of every static renderer's build compiles the entry points by path, outside
# Amper. A source of the staticlib module that step is not handed still compiles in Amper's own
# build and is then missing from the archive, which shows only at the end of a renderer build.
# So the step has to be handed every source of its module, and every function the script then
# looks for in the archive has to be declared in one of them.
set -uo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
renderer="$repo/renderer"
red=0
fail() { echo "fail: $1"; red=1; }

check() { # <build script> <staticlib module>
    local script="$renderer/desktop/scripts/$1" module="$2" symbols symbol
    grep -qF "entry_sources=(\"\$PROJECT_DIR\"/$module/src/*.kt)" "$script" ||
        fail "$1 does not take every Kotlin source of $module as an entry point"
    if [[ "$(grep -cF '${entry_sources[@]}' "$script")" -lt 1 ]]; then
        fail "$1 collects the entry points and does not hand them to konanc"
    fi
    if grep -vE '^[[:space:]]*#' "$script" | grep -E '/src/[A-Za-z]+EntryPoints\.kt"?$' > /dev/null; then
        fail "$1 names one entry point file, so a second one is left out of the archive"
    fi
    # The names in the `for symbol in ...; do` list.
    symbols="$(awk '/^for symbol in /{on=1} on{print} on && /; do$/{exit}' "$script" |
        grep -oE 'compose_rust_[a-z_]+' || true)"
    [[ -n "$symbols" ]] || fail "$1 checks no exported function"
    for symbol in $symbols; do
        cat "$renderer/$module"/src/*.kt | grep -F "@CName(\"$symbol\")" > /dev/null ||
            fail "$1 looks for $symbol, which no source of $module declares"
    done
}

check build-linux.sh staticlib-linux
check build-macos.sh staticlib-macos
check build-windows.sh staticlib-windows
check build-ios.sh staticlib

(( red == 0 )) || exit 1
echo "ok"
