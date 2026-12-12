#!/usr/bin/env bash
# Maven Central answers GitHub's shared runner addresses "429 Too Many Requests" for minutes,
# so every Gradle build on CI has to read a mirror first. build-compose.sh used to install the
# mirror itself, which left any Gradle build that ran before it, or in a job without it, on
# Central. This checks that renderer/scripts/install-maven-mirror.sh installs the init script
# and honours "off", and that every workflow job that runs Gradle (directly, or through a
# script that ends up in Gradle) uses .github/actions/maven-mirror before its first such step.
#
# Usage: maven-mirror-early.test.sh [--list]   (--list prints the jobs that run Gradle)
set -uo pipefail
repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
install="$repo/renderer/scripts/install-maven-mirror.sh"
failures=0
check() { if [ "$1" -eq 0 ]; then echo "ok   - $2"; else echo "FAIL - $2"; failures=$((failures + 1)); fi; }

# What runs Gradle: Gradle and the Kotlin toolchain wrapper (Amper runs on Gradle's resolver),
# the fork's Compose and skiko builds, and every repository script that calls one of those.
gradle_re='(\./kotlin[[:space:]]|KOTLIN_WRAPPER|gradlew|(^|[[:space:]/])gradle[[:space:]]|build-compose\.sh([[:space:]]|$)|publish-window\.sh|publish-skiko-awt\.sh|build-(macos|linux|windows|ios|native|native-linux)\.sh|renderer_script|scripts/check\.sh|sample-shots\.sh|build-sample-pages\.sh|build-sample-apks\.sh|build-native-windows\.ps1|kotlin\.bat|test-boundary\.sh|web/scripts/serve\.sh)'
# Lines that name one of those without running it: cache keys, reading a pin, messages.
mention_re='(hashFiles|sed -n|echo |key:)'

# Only steps count: a matrix value naming a script runs nothing until a step uses it.
# Prints "<workflow> <job> <first Gradle line> <mirror line or 0>" for every job that runs Gradle.
gradle_jobs() {
    local wf
    for wf in "$repo"/.github/workflows/*.yml; do
        awk -v wf="$(basename "$wf")" -v g="$gradle_re" -v m="$mention_re" '
            function flush() { if (job != "" && first > 0) print wf, job, first, mirror }
            /^jobs:/ { injobs = 1; next }
            injobs && /^  [A-Za-z0-9_-]+:[[:space:]]*$/ {
                flush(); job = $1; sub(/:$/, "", job); first = 0; mirror = 0; insteps = 0; next
            }
            job == "" { next }
            /^    steps:/ { insteps = 1; next }
            !insteps { next }
            /^[[:space:]]*#/ { next }
            /uses:[[:space:]]*\.\/\.github\/actions\/maven-mirror/ { if (mirror == 0) mirror = NR; next }
            $0 ~ g && $0 !~ m { if (first == 0) first = NR }
            END { flush() }
        ' "$wf"
    done
}

if [ "${1:-}" = "--list" ]; then gradle_jobs; exit 0; fi

mkdir -p "$repo/.scratch"
work="$(mktemp -d "$repo/.scratch/maven-mirror-early-test.XXXXXX")"
trap 'rm -rf "$work"' EXIT
installed="$work/gh/init.d/dxc-maven-central-mirror.gradle"
run_install() { # env... -> runs the install script with a clean CI environment
    env -u GITHUB_ACTIONS -u GITHUB_ENV -u DXC_MAVEN_CENTRAL_MIRROR -u COMPOSE_MAVEN_MIRROR -u KOTLIN_DEFAULT_MAVEN_CENTRAL_URL \
        GRADLE_USER_HOME="$work/gh" "$@" "$install" ${INSTALL_ARGS:-} 2>/dev/null
}

echo "install-maven-mirror.sh installs the init script"
rm -rf "$work/gh"; out="$(run_install GITHUB_ACTIONS=true)"
grep -q "def mirror = 'https://maven-central.storage-download.googleapis.com/maven2/'" "$installed" 2>/dev/null
check $? "on a GitHub runner it installs Google's Maven Central mirror into init.d"
! grep -q '@MIRROR@' "$installed" 2>/dev/null && [ -s "$installed" ]
check $? "the installed script has no placeholder left"
(eval "$out"; [ "${COMPOSE_MAVEN_MIRROR:-}" = "https://maven-central.storage-download.googleapis.com/maven2/" ])
check $? "it prints the export of COMPOSE_MAVEN_MIRROR for eval"
(eval "$out"; [ "${KOTLIN_DEFAULT_MAVEN_CENTRAL_URL:-}" = "https://maven-central.storage-download.googleapis.com/maven2" ])
check $? "it points Amper at the same mirror (KOTLIN_DEFAULT_MAVEN_CENTRAL_URL)"

rm -rf "$work/gh"; run_install GITHUB_ACTIONS=true DXC_MAVEN_CENTRAL_MIRROR=https://mirror.example/m2/ >/dev/null
grep -q "def mirror = 'https://mirror.example/m2/'" "$installed" 2>/dev/null
check $? "DXC_MAVEN_CENTRAL_MIRROR names another mirror"

rm -rf "$work/gh"; out="$(run_install GITHUB_ACTIONS=true DXC_MAVEN_CENTRAL_MIRROR=off)"
[ ! -e "$installed" ] && [ -z "$out" ]
check $? "DXC_MAVEN_CENTRAL_MIRROR=off installs no mirror and exports nothing"

rm -rf "$work/gh"; out="$(run_install)"
[ ! -e "$installed" ] && [ -z "$out" ]
check $? "off a GitHub runner, with nothing named, it installs no mirror"

rm -rf "$work/gh"; : > "$work/github-env"
INSTALL_ARGS=--github-env run_install GITHUB_ACTIONS=true GITHUB_ENV="$work/github-env" >/dev/null
grep -qx 'COMPOSE_MAVEN_MIRROR=https://maven-central.storage-download.googleapis.com/maven2/' "$work/github-env" &&
    grep -qx 'DXC_MAVEN_CENTRAL_MIRROR=https://maven-central.storage-download.googleapis.com/maven2/' "$work/github-env" &&
    grep -qx 'KOTLIN_DEFAULT_MAVEN_CENTRAL_URL=https://maven-central.storage-download.googleapis.com/maven2' "$work/github-env"
check $? "--github-env exports COMPOSE_MAVEN_MIRROR and DXC_MAVEN_CENTRAL_MIRROR to later steps"

rm -rf "$work/gh"; : > "$work/github-env"
INSTALL_ARGS=--github-env run_install GITHUB_ACTIONS=true GITHUB_ENV="$work/github-env" DXC_MAVEN_CENTRAL_MIRROR=off >/dev/null
[ ! -e "$installed" ] && grep -qx 'DXC_MAVEN_CENTRAL_MIRROR=off' "$work/github-env" && ! grep -q "COMPOSE_MAVEN_MIRROR\|KOTLIN_DEFAULT_MAVEN_CENTRAL_URL" "$work/github-env"
check $? "--github-env with off keeps later steps off too"

grep -q 'install-maven-mirror\.sh' "$repo/renderer/scripts/build-compose.sh" &&
    ! grep -q '@MIRROR@' "$repo/renderer/scripts/build-compose.sh"
check $? "build-compose.sh installs the mirror through install-maven-mirror.sh, not a copy of it"

action="$repo/.github/actions/maven-mirror/action.yml"
grep -q 'using: composite' "$action" 2>/dev/null && grep -q 'install-maven-mirror\.sh" --github-env' "$action"
check $? "the maven-mirror action runs install-maven-mirror.sh --github-env"

echo "every workflow job that runs Gradle reads the mirror first"
jobs="$(gradle_jobs)"
[ -n "$jobs" ]
check $? "the workflows have jobs that run Gradle (the detector finds something)"
while read -r wf job first mirror; do
    [ -n "$wf" ] || continue
    [ "$mirror" -gt 0 ] && [ "$mirror" -lt "$first" ]
    check $? "$wf $job uses the maven-mirror action before its first Gradle step (line $first)"
done <<< "$jobs"

[ "$failures" -eq 0 ] || { echo "$failures failure(s)"; exit 1; }
echo "all passed"
