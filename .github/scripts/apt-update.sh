#!/usr/bin/env bash
# Refresh apt's package lists on a GitHub runner, without the Microsoft package source.
#
# The Ubuntu runner images ship a source for packages.microsoft.com. That repository's
# signature lapsed (apt answers 403 and "is no longer signed"), and apt-get update fails
# the whole job on it. Nothing this project installs comes from there, so the source is
# dropped rather than re-keyed: a key fetched at run time would trust whatever answered.
#
# APT_SOURCES_DIR and APT_GET exist so the test can run this without root or a runner.
set -euo pipefail

sources="${APT_SOURCES_DIR:-/etc/apt/sources.list.d}"
apt_get="${APT_GET:-sudo apt-get}"
sudo_rm="${APT_RM:-sudo rm -f}"

if [ -d "$sources" ]; then
    while IFS= read -r file; do
        echo "apt-update: dropping $file (packages.microsoft.com)"
        $sudo_rm "$file"
    done < <(grep -l 'packages\.microsoft\.com' "$sources"/*.list "$sources"/*.sources 2>/dev/null || true)
fi

$apt_get update "$@"
