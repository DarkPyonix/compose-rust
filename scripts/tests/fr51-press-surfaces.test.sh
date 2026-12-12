#!/usr/bin/env bash
# Fails if the renderer lets Compose draw its own press indication anywhere.
#
# A `clickable`, `selectable`, `toggleable`, `triStateToggleable` or `combinedClickable`
# that names no indication gets Compose foundation's stand-in: a black rectangle over the
# node's bounds, which knows nothing of the shape the node is drawn in. Every such call in
# the renderer turns it off, and a surface that wants press feedback asks for it through
# `pressSurface` or `pressable`, which draw it inside the shape.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$repo_root"

fail=0
checked=0
while IFS= read -r file; do
    # The copy staged for Android is made from the same files and is checked through them.
    while IFS=: read -r line _; do
        checked=$((checked + 1))
        # The call's own arguments: from its line to the line that closes them, eight at most.
        if ! sed -n "${line},$((line + 8))p" "$file" | awk '
            { text = text $0 "\n" }
            END { exit (text ~ /indication[[:space:]]*=[[:space:]]*null/) ? 0 : 1 }'; then
            echo "error: $file:$line calls a press modifier without 'indication = null'" >&2
            fail=1
        fi
    done < <(grep -n -E '\.(clickable|selectable|toggleable|triStateToggleable|combinedClickable)[[:space:]]*(\(|\{)' "$file" || true)
done < <(git ls-files 'renderer/*/src/*.kt' 'renderer/*/src/**/*.kt' | sort -u)

if [[ "$checked" -eq 0 ]]; then
    echo "error: found no press modifier call at all; the search is broken" >&2
    exit 1
fi
if [[ "$fail" -ne 0 ]]; then
    echo "       use pressSurface (renderer/desktop/src/renderer/ModifierChain.kt) for a surface" >&2
    echo "       that should show a press, or pass 'indication = null' and draw the state yourself" >&2
    exit 1
fi
echo "ok    $checked press modifier calls, none draws Compose's default indication"
