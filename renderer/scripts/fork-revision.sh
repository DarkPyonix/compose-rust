#!/usr/bin/env bash
# Says which commit of the Compose fork the artifacts in the local Maven repository are from.
#
# Usage: fork-revision.sh clear <target>
#        fork-revision.sh write <target> <commit>
#        fork-revision.sh read  <target>
#
# The fork's version (COMPOSE_AS in build-compose.sh) stays the same while the pinned commit
# moves, so artifacts of an older commit sit at exactly the coordinates the renderer asks for.
# Nothing in the published metadata names a commit. Whatever publishes a target therefore clears
# its record before it starts and writes it once everything is there: a publish that stops half
# way leaves no record. require-fork-artifacts.sh reads it.
#
# A target is one of the fork's Compose targets in lower case (macosarm64, desktop, linuxx64,
# linuxarm64, mingwx64), or skiko-awt.
#
# The record is a file beside the artifacts, so a CI cache or a build's upload of
# org/thisisthepy/compose carries it with them. Its name has no leading dot, because an upload
# leaves hidden files out unless it is told not to.
set -euo pipefail

usage() { echo "usage: fork-revision.sh clear|read <target> | write <target> <commit>" >&2; exit 2; }

mode="${1:-}"
target="${2:-}"
[[ "$target" =~ ^[a-z0-9-]+$ ]] || usage
record="$HOME/.m2/repository/org/thisisthepy/compose/fork-revision-$target.txt"

case "$mode" in
    clear) rm -f "$record" ;;
    write)
        commit="${3:-}"
        [[ "$commit" =~ ^[0-9a-f]{40}$ ]] || usage
        mkdir -p "$(dirname "$record")"
        echo "$commit" > "$record"
        ;;
    # Nothing, and success, when there is no record: the caller says what that means.
    read) [[ ! -f "$record" ]] || tr -d '[:space:]' < "$record" ;;
    *) usage ;;
esac
