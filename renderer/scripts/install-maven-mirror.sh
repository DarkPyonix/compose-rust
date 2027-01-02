#!/usr/bin/env bash
# Installs maven-central-mirror.gradle into the Gradle user home's init.d, so every Gradle
# build that runs afterwards reads a Maven Central mirror before Maven Central.
#
# On a CI runner Maven Central answers shared addresses "429 Too Many Requests" for minutes
# at a time, and no retry outlasts it. Any Gradle build is exposed, not only the fork's
# Compose build, so CI installs this right after checkout (.github/actions/maven-mirror)
# and build-compose.sh installs it again for a local run.
#
# Usage: install-maven-mirror.sh [--github-env]
#
# DXC_MAVEN_CENTRAL_MIRROR  the mirror to use, or "off" for none. Unset, it is Google's
#                           Maven Central mirror on a GitHub runner (GITHUB_ACTIONS=true)
#                           and none anywhere else.
# GRADLE_USER_HOME          where init.d is (default ~/.gradle).
#
# Prints the shell lines that export what later builds read, for `eval`:
# COMPOSE_MAVEN_MIRROR names the mirror to the fork's own repository lists, which an init
# script cannot reach (a buildscript block of a script applied with `apply from:`). It is
# written without a trailing slash, as the fork's own workflows write it: the fork's skiko
# scripts append "/org/..." to it, and Google's mirror answers a "//" in the path with 404.
# KOTLIN_DEFAULT_MAVEN_CENTRAL_URL is where Amper (`./kotlin`) takes Maven Central from, for
# its own Kotlin build tools as well as the project's dependencies. Amper reads no Maven
# settings.xml mirror, and without this it asks repo1.maven.org directly.
# With --github-env it also appends those and DXC_MAVEN_CENTRAL_MIRROR to
# $GITHUB_ENV, so every later step of the job sees them. Progress goes to stderr.
set -euo pipefail

github_env=0
case "${1:-}" in
    "") ;;
    --github-env) github_env=1 ;;
    *) echo "usage: install-maven-mirror.sh [--github-env]" >&2; exit 2 ;;
esac

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
mirror="${DXC_MAVEN_CENTRAL_MIRROR:-}"
if [[ -z "$mirror" && "${GITHUB_ACTIONS:-}" == true ]]; then
    mirror="https://maven-central.storage-download.googleapis.com/maven2/"
fi

if [[ $github_env -eq 1 ]]; then
    [[ -n "${GITHUB_ENV:-}" ]] || { echo "error: --github-env needs GITHUB_ENV to name a file" >&2; exit 2; }
fi

if [[ -z "$mirror" || "$mirror" == off ]]; then
    if [[ $github_env -eq 1 && -n "$mirror" ]]; then
        echo "DXC_MAVEN_CENTRAL_MIRROR=$mirror" >> "$GITHUB_ENV"
    fi
    exit 0
fi

init_d="${GRADLE_USER_HOME:-$HOME/.gradle}/init.d"
mkdir -p "$init_d"
sed "s#@MIRROR@#$mirror#" "$script_dir/maven-central-mirror.gradle" \
    > "$init_d/dxc-maven-central-mirror.gradle"
echo "==> Gradle reads Maven Central through $mirror first" >&2

printf 'export COMPOSE_MAVEN_MIRROR=%q\n' "${mirror%/}"
printf 'export KOTLIN_DEFAULT_MAVEN_CENTRAL_URL=%q\n' "${mirror%/}"
if [[ $github_env -eq 1 ]]; then
    {
        echo "COMPOSE_MAVEN_MIRROR=${mirror%/}"
        echo "DXC_MAVEN_CENTRAL_MIRROR=$mirror"
        echo "KOTLIN_DEFAULT_MAVEN_CENTRAL_URL=${mirror%/}"
    } >> "$GITHUB_ENV"
fi
