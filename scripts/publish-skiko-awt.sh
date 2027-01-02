#!/usr/bin/env bash
# Builds the fork's patched skiko-awt and publishes it to the local Maven repository as
# SKIKO_AWT_AS (renderer/scripts/build-compose.sh).
#
# Usage: ./scripts/publish-skiko-awt.sh <work-dir>
#
# The fork's extended/skiko/build-skiko-awt.sh, at the pinned commit, builds skiko-awt with the
# AWT switch and publishes it as org.thisisthepy.compose.skiko:skiko-awt on the fork's version, with its natives still
# named at JetBrains' 0.156.1. Under JetBrains' own 0.156.1, a resolver that already holds
# JetBrains' jar (Amper's cache does) would never look at the local repository, and the
# renderer's JVM tests and development shell would run on an unpatched skiko-awt. This checks that what the fork
# published is the version the renderer's desktop module names.
set -euo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
script="$repo/renderer/scripts/build-compose.sh"
version="$(sed -n 's/^SKIKO_AWT_AS="\([^"]*\)"$/\1/p' "$script")"
[[ -n "$version" ]] || { echo "error: $script has no SKIKO_AWT_AS" >&2; exit 1; }
[[ $# -eq 1 ]] || { echo "usage: publish-skiko-awt.sh <work-dir>" >&2; exit 1; }
# The commit fetch-fork-skiko.sh takes. Recorded at the end, once the jar is there.
revision="$(sed -n 's/^WINDOW_REVISION="\([0-9a-f]\{40\}\)"$/\1/p' "$script")"
[[ -n "$revision" ]] || { echo "error: $script names no 40 character WINDOW_REVISION" >&2; exit 1; }
"$repo/renderer/scripts/fork-revision.sh" clear skiko-awt

fork="$("$repo/scripts/fetch-fork-skiko.sh")"
published="$(sed -n 's/^PUBLISHED_AS="\([^"]*\)"$/\1/p' "$fork/extended/skiko/build-skiko-awt.sh")"
[[ "$published" == "$version" ]] || {
    echo "error: the fork's build-skiko-awt.sh publishes skiko-awt as '$published', and the renderer asks for $version" >&2
    echo "       Pin a fork commit that publishes $version, or set SKIKO_AWT_AS and renderer/desktop/module.yaml to '$published'." >&2
    exit 1
}
"$fork/extended/skiko/build-skiko-awt.sh" "$1"

# Up to 1.11.1-ext.3 the fork's metadata listed JetBrains' skiko-awt as a second capability of every
# variant, so Gradle kept one of the two; since 1.11.1-ext.4 it lists its own only (fork #167), and
# this leaves such metadata as it is. Amper takes a variant only when its capabilities are exactly its own
# coordinate, so with the second one it finds no variant and stops with "Platform is not supported
# by the library". The renderer is resolved by Amper alone and filters JetBrains' skiko-awt off
# its class path itself, so the extra capability is dropped from the published copy.
module="$HOME/.m2/repository/$(tr . / <<< "org.thisisthepy.compose.skiko")/skiko-awt/$version/skiko-awt-$version.module"
[[ -f "$module" ]] || { echo "error: no $module after the build" >&2; exit 1; }
python3 - "$module" <<'PY'
import json, sys
path = sys.argv[1]
metadata = json.load(open(path, encoding="utf-8"))
for variant in metadata.get("variants", []):
    if "capabilities" in variant:
        variant["capabilities"] = variant["capabilities"][:1]
json.dump(metadata, open(path, "w", encoding="utf-8"), indent=2)
PY

jar="$HOME/.m2/repository/org/thisisthepy/compose/skiko/skiko-awt/$version/skiko-awt-$version.jar"
[[ -f "$jar" ]] || { echo "error: no $jar after the build" >&2; exit 1; }
"$repo/renderer/scripts/fork-revision.sh" write skiko-awt "$revision"
echo "published $jar"
