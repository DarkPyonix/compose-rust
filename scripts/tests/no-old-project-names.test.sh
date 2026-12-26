#!/usr/bin/env bash
# Fails if something from before the project was split in two is still here.
#
# The Dioxus adapter and its baseline went to dioxus-compose, and the design systems to the
# Compose fork. Two of the adapter's files came back through a merge from a branch written
# before the move, where nothing compiled them and nobody noticed. The variables that had
# the project's old name were read for one release after the rename and no longer are: a
# second name for the same setting is one more path that nothing tests.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$repo_root"
self=scripts/tests/no-old-project-names.test.sh
failures=0

moved="$(git ls-files -- adapters bench design-systems)"
if [[ -n "$moved" ]]; then
    echo "error: these folders moved to other repositories, so nothing belongs in them here" >&2
    echo "$moved" >&2
    failures=$((failures + 1))
else
    echo "ok    no file in a folder that moved away"
fi

# The changelog says what the old names were, and the planning documents record the past.
old="$(git grep -n -I -e 'DIOXUS_COMPOSE_' -e 'libdioxus_compose_renderer' -- \
    ':!CHANGELOG.md' ':!PROJECT.md' ':(exclude,glob)docs/*.md' ":!$self" || true)"
if [[ -n "$old" ]]; then
    echo "error: these still use a name from before the project was called compose-rust" >&2
    echo "$old" >&2
    failures=$((failures + 1))
else
    echo "ok    no variable or library under the project's old name"
fi

[[ $failures -eq 0 ]]
