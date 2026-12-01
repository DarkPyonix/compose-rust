#!/usr/bin/env bash
# Usage: ./scripts/tests/android-maven-mirror.test.sh
#
# Every Gradle build that scripts/build-sample-apks.sh starts resolves Maven Central through
# a mirror, with Central after it, and retries a 429 or a 5xx.
#
# The Android emulator job failed before its emulator started: the Gradle project dx
# generates got 429 Too Many Requests from repo.maven.apache.org for the Kotlin Gradle plugin,
# because Central rate-limits addresses that hosted runners share.
#
# This runs build-sample-apks.sh against a fake dx in a scratch copy of the repository, so it
# builds nothing. The fake dx records what a Gradle build it started would see: the init
# script in the Gradle user home's init.d and the retry settings in GRADLE_OPTS. It also
# checks that the init script is gone once the script exits, and that every workflow that
# runs build-sample-apks.sh caches the Gradle home it fills.
set -uo pipefail

repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
init="$repo/scripts/android/maven-mirror.init.gradle"

failures=0
fail() { failures=$((failures + 1)); printf 'FAIL  %s\n' "$1" >&2; }

work="$repo/.scratch/android-maven-mirror-test"
rm -rf -- "${work:?}"
mkdir -p "$work"
trap 'rm -rf -- "${work:?}"' EXIT

# The init script itself.
[[ -f "$init" ]] || fail "scripts/android/maven-mirror.init.gradle is missing"
grep -q 'maven-central.storage-download.googleapis.com/maven2/' "$init" ||
    fail "the init script does not name Google's Maven Central mirror"
grep -q 'MavenCentralAfterMirror' "$init" || fail "the init script does not keep Central after the mirror"
for scope in pluginManagement.repositories settings.buildscript.repositories \
    dependencyResolutionManagement.repositories project.buildscript.repositories project.repositories; do
    grep -qF "$scope" "$init" || fail "the init script does not rewrite $scope"
done
for prop in org.gradle.internal.repository.max.retries org.gradle.internal.repository.initial.backoff \
    org.gradle.internal.http.connectionTimeout org.gradle.internal.http.socketTimeout; do
    grep -qF "$prop" "$init" || fail "the init script does not set $prop"
done

# A run against a fake dx.
root="$work/repo"
mkdir -p "$root/scripts/android" "$root/samples/demo/src" "$work/bin"
cp "$repo/scripts/build-sample-apks.sh" "$root/scripts/"
cp "$init" "$root/scripts/android/"
printf '[package]\nname = "sample-demo"\n' > "$root/samples/demo/Cargo.toml"
printf 'fn main() {}\n' > "$root/samples/demo/src/main.rs"
cat > "$work/bin/dx" <<'DX'
#!/usr/bin/env bash
ls "$GRADLE_USER_HOME/init.d" > "$PROBE/init.d.txt"
printf '%s\n' "$GRADLE_OPTS" > "$PROBE/gradle-opts.txt"
exit 1
DX
chmod +x "$work/bin/dx"
mkdir -p "$work/probe"
env -u JAVA_HOME GRADLE_USER_HOME="$work/gradle-home" PROBE="$work/probe" PATH="$work/bin:$PATH" \
    GRADLE_OPTS="-Dkeep.me=1" bash "$root/scripts/build-sample-apks.sh" "$work/out" > "$work/output.txt" 2>&1

grep -qx 'compose-rust-maven-mirror.init.gradle' "$work/probe/init.d.txt" 2>/dev/null ||
    fail "dx ran without the mirror init script in \$GRADLE_USER_HOME/init.d"
opts="$(cat "$work/probe/gradle-opts.txt" 2>/dev/null)"
for want in -Dkeep.me=1 -Dorg.gradle.internal.repository.max.retries= -Dorg.gradle.internal.repository.initial.backoff= \
    -Dorg.gradle.internal.http.connectionTimeout= -Dorg.gradle.internal.http.socketTimeout=; do
    [[ "$opts" == *"$want"* ]] || fail "GRADLE_OPTS given to dx lacks $want (was: $opts)"
done
[[ ! -e "$work/gradle-home/init.d/compose-rust-maven-mirror.init.gradle" ]] ||
    fail "the init script stayed in the Gradle user home after the script exited"

# Every workflow that builds sample APKs caches the Gradle home.
callers=()
while IFS= read -r wf; do callers+=("$wf"); done < <(grep -l 'build-sample-apks\.sh' "$repo"/.github/workflows/*.yml)
[[ ${#callers[@]} -gt 0 ]] || fail "no workflow runs build-sample-apks.sh"
for wf in "${callers[@]}"; do
    grep -q '~/.gradle/caches' "$wf" || fail "$(basename "$wf") runs build-sample-apks.sh without caching ~/.gradle/caches"
    grep -q '~/.gradle/wrapper' "$wf" || fail "$(basename "$wf") runs build-sample-apks.sh without caching ~/.gradle/wrapper"
    # Nothing in a workflow may point Gradle elsewhere and so skip the installed init script.
    grep -q 'GRADLE_USER_HOME' "$wf" && fail "$(basename "$wf") sets GRADLE_USER_HOME, so the cached ~/.gradle is not the one used"
done

if [[ $failures -gt 0 ]]; then
    cat "$work/output.txt" >&2
    echo "$failures failure(s)" >&2
    exit 1
fi
echo "ok  android Maven Central mirror and retries"
