#!/usr/bin/env bash
# The Android sample job runs the Gradle build dx generates for each sample. Run 48628686873
# lost it to Maven Central: 576 of 1152 requests to repo.maven.apache.org answered 429, and the
# buildscript classpath (kotlin-gradle-plugin, asm, slf4j) never resolved, because that job's
# Gradle had no mirror. This fails if the job stops installing the mirror init script into the
# Gradle user home before it builds, or if the init script stops covering the buildscript and
# plugin repositories, or stops keeping Central as the fallback.
set -uo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
workflow="$repo/.github/workflows/test-samples.yml"
script="$repo/renderer/scripts/maven-central-mirror.gradle"
failures=0
check() { if [ "$1" -eq 0 ]; then echo "ok   - $2"; else echo "FAIL - $2"; failures=$((failures + 1)); fi; }

# The android job's lines, from its key to the next job.
job="$(awk '/^  android:[[:space:]]*$/ { on = 1; print; next } on && /^  [A-Za-z0-9_-]+:[[:space:]]*$/ { exit } on { print }' "$workflow")"
code="$(printf '%s\n' "$job" | grep -vE '^[[:space:]]*#')"

install_line="$(printf '%s\n' "$code" | grep -n 'init.d/dxc-maven-central-mirror.gradle' | head -1 | cut -d: -f1)"
build_line="$(printf '%s\n' "$code" | grep -n 'build-sample-apks.sh' | head -1 | cut -d: -f1)"

[ -n "$install_line" ]; check $? "the Android sample job installs the mirror init script"
printf '%s\n' "$code" | grep >/dev/null -c 'renderer/scripts/maven-central-mirror.gradle'
check $? "it installs the repository's renderer/scripts/maven-central-mirror.gradle"
printf '%s\n' "$code" | grep >/dev/null -cE 's#@MIRROR@#https://maven-central\.storage-download\.googleapis\.com/maven2/?#'
check $? "it fills in Google's mirror of Maven Central"
[ -n "$install_line" ] && [ -n "$build_line" ] && [ "$install_line" -lt "$build_line" ]
check $? "it installs the init script before the APKs are built"

grep -qE 'mirrorCentral\(settings\.buildscript\.repositories\)' "$script"
check $? "the init script mirrors the settings buildscript repositories"
grep -qE 'mirrorCentral\(settings\.pluginManagement\.repositories\)' "$script"
check $? "the init script mirrors the pluginManagement repositories"
grep -qE 'mirrorCentral\(project\.buildscript\.repositories\)' "$script"
check $? "the init script mirrors each project's buildscript repositories"
grep -qE "url = 'https://repo\.maven\.apache\.org/maven2/'" "$script"
check $? "the init script keeps Maven Central as the fallback"

if [ "$failures" -ne 0 ]; then echo "$failures check(s) failed"; exit 1; fi
echo "all checks passed"
