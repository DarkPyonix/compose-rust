#!/usr/bin/env bash
# renderer/scripts/fork-dev-version.sh: a pin past the fork's release names <release>-dev in
# build-compose.sh, and the fetched module files, which name the release, are made to say -dev
# before they are published, so a build of such a pin never lands on the released coordinates
# in a local repository every checkout shares. Documentation and tests are left alone, a second
# run changes nothing, and a release version changes nothing at all.
set -euo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
failures=0
fail() { echo "  FAIL: $1" >&2; failures=$((failures + 1)); }

echo "fork dev version"

mkdir -p "$repo/.scratch"
work="$(mktemp -d "$repo/.scratch/fork-dev-version-test.XXXXXX")"
trap 'rm -rf "$work"' EXIT

# shellcheck source=../../renderer/scripts/fork-dev-version.sh
source "$repo/renderer/scripts/fork-dev-version.sh"

fork_is_dev_version 1.13.0-rc01-ext.1-dev || fail "1.13.0-rc01-ext.1-dev is not taken for a -dev version"
fork_is_dev_version 1.13.0-rc01-ext.1 && fail "1.13.0-rc01-ext.1 is taken for a -dev version"
[[ "$(fork_release_version 1.13.0-rc01-ext.1-dev)" == 1.13.0-rc01-ext.1 ]] ||
    fail "the release of 1.13.0-rc01-ext.1-dev is $(fork_release_version 1.13.0-rc01-ext.1-dev)"
[[ "$(fork_release_version 1.13.0-rc01-ext.1)" == 1.13.0-rc01-ext.1 ]] ||
    fail "the release of 1.13.0-rc01-ext.1 is $(fork_release_version 1.13.0-rc01-ext.1)"

window="$work/extended/window"
mkdir -p "$window/native/linux/test" "$window/tests" "$window/common"
module='product:
  publishing:
    version: 1.13.0-rc01-ext.1
dependencies:
  - org.thisisthepy.compose.ui:ui-linuxx64:1.13.0-rc01-ext.1
  - org.thisisthepy.compose.window:common:1.13.0-rc01-ext.1-dev
'
printf '%s' "$module" > "$window/native/linux/module.yaml"
printf 'version: 1.13.0-rc01-ext.1\n' > "$window/common/module.yaml"
printf 'Published as 1.13.0-rc01-ext.1.\n' > "$window/README.md"
printf 'check 1.13.0-rc01-ext.1\n' > "$window/native/linux/test/VersionTest.kt"
printf 'check 1.13.0-rc01-ext.1\n' > "$window/tests/version.test.sh"

# A release version changes nothing.
fork_dev_version_apply "$window" 1.13.0-rc01-ext.1
[[ "$(cat "$window/native/linux/module.yaml")" == "$module" ]] || fail "a release version rewrote a module file"

fork_dev_version_apply "$window" 1.13.0-rc01-ext.1-dev
expected='product:
  publishing:
    version: 1.13.0-rc01-ext.1-dev
dependencies:
  - org.thisisthepy.compose.ui:ui-linuxx64:1.13.0-rc01-ext.1-dev
  - org.thisisthepy.compose.window:common:1.13.0-rc01-ext.1-dev
'
[[ "$(cat "$window/native/linux/module.yaml")" == "$expected" ]] ||
    fail "native/linux/module.yaml does not name -dev everywhere: $(cat "$window/native/linux/module.yaml")"
grep -qx 'version: 1.13.0-rc01-ext.1-dev' "$window/common/module.yaml" || fail "common/module.yaml was not rewritten"
grep -q 'ext.1-dev' "$window/README.md" && fail "documentation was rewritten"
grep -q 'ext.1-dev' "$window/native/linux/test/VersionTest.kt" && fail "a test source was rewritten"
grep -q 'ext.1-dev' "$window/tests/version.test.sh" && fail "a test script was rewritten"

# A second run changes nothing: a version that already says -dev stays as it is.
fork_dev_version_apply "$window" 1.13.0-rc01-ext.1-dev
[[ "$(cat "$window/native/linux/module.yaml")" == "$expected" ]] || fail "a second run changed the module again"

# The pin files agree with themselves: a -dev Compose line has the window and skiko-awt on it too.
script="$repo/renderer/scripts/build-compose.sh"
compose_as="$(sed -n 's/^COMPOSE_AS="\([^"]*\)"$/\1/p' "$script")"
material3_as="$(sed -n 's/^MATERIAL3_AS="\([^"]*\)"$/\1/p' "$script")"
skiko_as="$(sed -n 's/^SKIKO_AWT_AS="\([^"]*\)"$/\1/p' "$script")"
if fork_is_dev_version "$compose_as"; then
    fork_is_dev_version "$material3_as" || fail "COMPOSE_AS is $compose_as but MATERIAL3_AS is $material3_as"
    fork_is_dev_version "$skiko_as" || fail "COMPOSE_AS is $compose_as but SKIKO_AWT_AS is $skiko_as"
    grep -q 'Pextended.publication.dev=true' "$script" ||
        fail "build-compose.sh does not ask the fork's Compose build for -dev"
fi
for user in renderer/scripts/publish-window.sh renderer/scripts/publish-window-mobile.sh scripts/publish-skiko-awt.sh; do
    grep -q 'fork_dev_version_apply' "$repo/$user" || fail "$user does not apply the -dev version to what it publishes"
done

if [ "$failures" -eq 0 ]; then echo "  ok"; else exit 1; fi
