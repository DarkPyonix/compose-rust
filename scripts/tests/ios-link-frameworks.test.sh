#!/usr/bin/env bash
# The iOS smoke host and the iOS samples link the same renderer archive, so they need the same
# system frameworks. When only one list gets a new one, the other stops linking.
set -euo pipefail

root="$(cd "$(dirname "$0")/../.." && pwd)"

frameworks() {
    grep -v '^ *#' "$1" | grep -oE -- '-framework +[A-Za-z0-9]+' | awk '{print $2}' | sort -u
}

smoke="$(frameworks "$root/renderer/desktop/scripts/ios-smoke-test.sh")"
sample="$(frameworks "$root/renderer/desktop/scripts/build-sample-ios.sh")"

[ -n "$smoke" ] && [ -n "$sample" ] || { echo "FAIL  no frameworks found in one of the scripts"; exit 1; }

if ! difference="$(diff <(echo "$smoke") <(echo "$sample"))"; then
    echo "FAIL  ios-smoke-test.sh (<) and build-sample-ios.sh (>) link different frameworks:"
    echo "$difference" | grep '^[<>]'
    exit 1
fi
echo "ok    the iOS smoke host and the samples link the same frameworks"
