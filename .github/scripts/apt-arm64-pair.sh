#!/usr/bin/env bash
# Lines up libicu74 for amd64 and arm64 so arm64 packages that need it can install.
#
# libicu74 is Multi-Arch: same, so its arm64 copy must be the exact version of the amd64
# one already installed. The runner image can ship a newer amd64 libicu74 than
# ports.ubuntu.com has published for arm64, and then every arm64 package that depends on
# it (libxml2:arm64, and through it the X11 and font libraries) is "not installable".
# When the versions differ, this moves amd64 to the version ports offers and installs the
# arm64 copy beside it.
#
# Run it after `apt-get update`, once the arm64 ports source is in place.
# Exit status:
#   0  the versions differed and the pin is installed
#   3  the versions already match, so the pin is no longer needed and should be removed
#   1  something is wrong, for example ports has no arm64 libicu74 at all
set -euo pipefail

pkg=libicu74
sudo_cmd=${SUDO-sudo}

field() { # field <package:arch> <Installed|Candidate>
    apt-cache policy "$1" | awk -v k="$2:" '$1 == k { print $2; exit }'
}

arm64="$(field "$pkg:arm64" Candidate)"
amd64="$(field "$pkg:amd64" Installed)"

if [[ -z "$arm64" || "$arm64" == "(none)" ]]; then
    echo "error: ports.ubuntu.com offers no $pkg:arm64 candidate, so arm64 packages that need it cannot install" >&2
    exit 1
fi

if [[ -n "$amd64" && "$amd64" != "(none)" && "$amd64" == "$arm64" ]]; then
    echo "$pkg pin no longer needed: amd64 and arm64 are both $arm64; remove .github/scripts/apt-arm64-pair.sh and its workflow step"
    exit 3
fi

echo "$pkg pin active: the runner has amd64 ${amd64:-(none)} but ports offers arm64 $arm64, and Multi-Arch: same needs one version; installing $arm64 for both. The pin goes away when the versions line up."
$sudo_cmd apt-get install -y --allow-downgrades "$pkg:amd64=$arm64" "$pkg:arm64=$arm64"
