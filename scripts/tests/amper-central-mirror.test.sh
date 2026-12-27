#!/usr/bin/env bash
# On a CI runner Maven Central answers the shared address "429 Too Many Requests" for minutes,
# and every Kotlin toolchain (Amper) run then failed: run 48227684342 lost the linux-x64 static
# renderer to "Unable to resolve dependencies for org.jetbrains.kotlin:kotlin-build-tools-impl"
# after a 429 on kotlin-stdlib-2.4.10.pom.sha512 from repo1.maven.org, and run 47448307725 lost
# the Kotlin/Native distribution the same way ("Task 'commonizeNativeDistribution' failed").
#
# The modules list Google's mirror of Central, but the toolchain fetches its own artifacts (the
# Kotlin compiler, kotlin-build-tools-impl, the compiler plugins, kotlin-native-prebuilt) from
# one Maven Central URL, and adds the same URL to every module as the default "mavenCentral"
# repository. It reads that URL from the environment variable KOTLIN_DEFAULT_MAVEN_CENTRAL_URL
# and falls back to repo1.maven.org without it. So every workflow that runs the toolchain sets
# the variable to the mirror at the top level, where every job and step of that file sees it.
# A reusable workflow does not inherit its caller's env, so each file sets it for itself.
#
# This fails if a workflow runs the toolchain (./kotlin, kotlin.bat, or a script that runs it)
# without that setting, or if anything in a workflow sets the variable to another value. The
# check itself is tested against two fixture workflows first, so a pattern that stops matching
# cannot pass quietly.
set -uo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
mirror="https://maven-central.storage-download.googleapis.com/maven2"
failures=0
check() { if [ "$1" -eq 0 ]; then echo "ok   - $2"; else echo "FAIL - $2"; failures=$((failures + 1)); fi; }

# What runs the toolchain: the wrapper itself, and the scripts that run it (the renderer's build,
# smoke and web scripts, the fork window publish, and the repository checks that build samples).
runs_toolchain='(^|[[:space:]/;&|(])\./kotlin([[:space:]]|$)|kotlin\.bat|renderer/desktop/scripts/|renderer/web/scripts/|renderer/scripts/publish-window\.sh|scripts/check\.sh|scripts/build-sample-pages\.sh|scripts/sample-shots\.sh'

# Prints the workflow's lines that run the toolchain, comments left out.
toolchain_lines() {
    grep -vE '^[[:space:]]*#' "$1" | grep -E "$runs_toolchain"
}

# Succeeds when the workflow's top-level env sets the variable to the mirror.
top_level_mirror() {
    awk -v want="  KOTLIN_DEFAULT_MAVEN_CENTRAL_URL: $mirror" '
        /^env:[[:space:]]*$/ { in_env = 1; next }
        in_env && /^[^[:space:]#]/ { in_env = 0 }
        in_env && $0 == want { found = 1 }
        END { exit !found }
    ' "$1"
}

# Succeeds when nothing in the workflow sets the variable to anything but the mirror.
no_other_value() {
    ! grep -E 'KOTLIN_DEFAULT_MAVEN_CENTRAL_URL[[:space:]]*[:=]' "$1" |
        grep >/dev/null -vcE "KOTLIN_DEFAULT_MAVEN_CENTRAL_URL: $mirror\$"
}

mkdir -p "$repo/.scratch"
work="$(mktemp -d "$repo/.scratch/amper-central-mirror-test.XXXXXX")"
trap 'rm -rf "$work"' EXIT

cat > "$work/without.yml" <<'YAML'
name: Fixture
on: workflow_dispatch
jobs:
  build:
    runs-on: ubuntu-latest
    env:
      KOTLIN_DEFAULT_MAVEN_CENTRAL_URL: https://maven-central.storage-download.googleapis.com/maven2
    steps:
      - working-directory: renderer
        run: ./scripts/retry-resolution.sh ./kotlin build -p jvm
YAML
toolchain_lines "$work/without.yml" >/dev/null
check $? "the check sees a step that runs ./kotlin"
! top_level_mirror "$work/without.yml"
check $? "the check rejects a workflow that sets the mirror for one job only"

cat > "$work/with.yml" <<'YAML'
name: Fixture
on: workflow_dispatch
env:
  KOTLIN_DEFAULT_MAVEN_CENTRAL_URL: https://maven-central.storage-download.googleapis.com/maven2
jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - run: ./renderer/desktop/scripts/build-linux.sh --release
        env:
          KOTLIN_DEFAULT_MAVEN_CENTRAL_URL: https://repo1.maven.org/maven2
YAML
top_level_mirror "$work/with.yml"
check $? "the check accepts a workflow that sets the mirror at the top level"
! no_other_value "$work/with.yml"
check $? "the check rejects a step that points the variable back at repo1"

checked=0
for workflow in "$repo"/.github/workflows/*.yml; do
    name="${workflow#"$repo/"}"
    if toolchain_lines "$workflow" >/dev/null; then
        checked=$((checked + 1))
        top_level_mirror "$workflow"
        check $? "$name runs the Kotlin toolchain and sets KOTLIN_DEFAULT_MAVEN_CENTRAL_URL to the mirror for the whole file"
    fi
    no_other_value "$workflow"
    check $? "$name sets KOTLIN_DEFAULT_MAVEN_CENTRAL_URL to nothing but the mirror"
done
[ "$checked" -gt 0 ]
check $? "at least one workflow runs the Kotlin toolchain (found $checked); a pattern that matches none checks nothing"

if [ "$failures" -gt 0 ]; then
    echo "$failures check(s) failed" >&2
    exit 1
fi
echo "all checks passed"
