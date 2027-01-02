#!/usr/bin/env bash
# Verifies that the workflow that builds the Compose fork's desktop modules configures
# Gradle repository transport retries/timeouts and retries build-compose.sh on transient
# plugin/dependency resolution failures.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"

wf="$ROOT/.github/workflows/fork-desktop-modules.yml"
name="$(basename "$wf")"
grep -q 'systemProp.org.gradle.internal.repository.max.retries=' "$wf" || { echo "FAIL: $name missing Gradle repository max.retries"; exit 1; }
grep -q 'systemProp.org.gradle.internal.repository.initial.backoff=' "$wf" || { echo "FAIL: $name missing Gradle repository initial.backoff"; exit 1; }
grep -q 'systemProp.org.gradle.internal.http.connectionTimeout=' "$wf" || { echo "FAIL: $name missing Gradle HTTP connectionTimeout"; exit 1; }
grep -q 'systemProp.org.gradle.internal.http.socketTimeout=' "$wf" || { echo "FAIL: $name missing Gradle HTTP socketTimeout"; exit 1; }
grep -q 'for attempt in 1 2 3; do' "$wf" || { echo "FAIL: $name missing build-compose.sh retry loop"; exit 1; }

echo "ok    the fork desktop-module workflow configures Gradle transport retries and a build-compose.sh retry loop"
