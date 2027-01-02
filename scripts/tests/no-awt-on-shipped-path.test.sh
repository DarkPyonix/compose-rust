#!/usr/bin/env bash
# The renderer that ships opens its own window on every desktop and draws with Skia, so
# nothing it runs needs the Java toolkit: no java.awt window, no Swing, no toolkit peers.
#
# The sources split in two. renderer/desktop/src/devshell is the development shell that runs
# on a JVM with the toolkit's window, and is allowed to name the toolkit. Everything else
# under renderer/desktop/src is shared with the shipped renderers and is not. This test fails
# when a shared source imports or names a toolkit type.
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$repo_root"
desktop="renderer/desktop"
status=0
fail() { echo "FAIL: $1"; status=1; }

# Comments are not uses: a line has to name a toolkit package as code,
# with a capitalised type or a package segment after it.
pattern='(^|[^"[:alnum:]_.])(java\.awt|javax\.swing|sun\.awt|sun\.lwawt|com\.apple\.eawt|com\.apple\.laf|javax\.accessibility)\.[A-Za-z]|awtTransferable|toAwtImage|kotlinx\.coroutines\.swing'
while IFS= read -r file; do
    hits="$(grep -nE "$pattern" "$file" | grep -vE '^[0-9]+:[[:space:]]*(//|\*|/\*)' || true)"
    if [[ -n "$hits" ]]; then
        fail "$file names the Java toolkit on the shipped path:
$hits"
    fi
done < <(find "$desktop/src" -name '*.kt' -not -path "$desktop/src/devshell/*" | sort)

[[ $status -eq 0 ]] && echo "the shipped path names no Java toolkit: ok"
exit $status
