#!/usr/bin/env bash
# Installs /packages/calculator.<deb|rpm> in a bare container, as a reader of the package
# would, and starts the calculator. Run by .github/workflows/packager-linux.yml.
#
# A file that could not be fetched ends it with status 75 and "Download failed"; anything else
# that goes wrong is the package's or the application's.
set -euo pipefail

format="${1:?deb or rpm}"
program=/usr/bin/sample-calculator

download_failed() {
    echo "::error title=Download failed::$1, so the package was not judged"
    exit 75
}

# install <package>...: resolved, then downloaded, then installed, to tell the three apart.
install_deb() {
    apt-get install -y --no-install-recommends --simulate "$@" >/dev/null
    apt-get install -y --no-install-recommends --download-only "$@" || download_failed "apt could not fetch $*"
    # Everything is in apt's cache by now, so nothing is fetched here. Not --no-download: apt
    # takes the path of a .deb given as a file when it fetches it, and without that it stops
    # at "Pathname to install is not absolute".
    apt-get install -y --no-install-recommends "$@"
}

install_rpm() {
    local said
    if ! said="$(dnf install -y --setopt=install_weak_deps=False --setopt=keepcache=1 --downloadonly "$@" 2>&1)"; then
        echo "$said"
        if grep -qiE "failed to resolve|nothing provides|no match for argument" <<<"$said"; then
            echo "the packages of $* cannot be installed" >&2
            exit 1
        fi
        download_failed "dnf could not fetch $*"
    fi
    dnf install -y --setopt=install_weak_deps=False --setopt=keepcache=1 --cacheonly "$@"
}

case "$format" in
    deb)
        export DEBIAN_FRONTEND=noninteractive
        apt-get update -q -o APT::Update::Error-Mode=any || download_failed "apt could not fetch its lists"
        install_deb /packages/calculator.deb
        ;;
    rpm)
        dnf makecache || download_failed "dnf could not fetch its lists"
        install_rpm /packages/calculator.rpm
        ;;
    *)
        echo "unknown package format: $format" >&2
        exit 2
        ;;
esac

libraries="$(ldd "$program")"
echo "$libraries"
if grep -q "not found" <<<"$libraries"; then
    echo "the installed package leaves libraries out" >&2
    exit 1
fi

case "$format" in
    deb) install_deb xvfb x11-utils ;;
    rpm) install_rpm xorg-x11-server-Xvfb xwininfo ;;
esac

export DISPLAY=:99
Xvfb "$DISPLAY" -screen 0 1280x800x24 &
for _ in $(seq 50); do
    xwininfo -root >/dev/null 2>&1 && break
    sleep 0.2
done
xwininfo -root >/dev/null

"$program" >/tmp/calculator.log 2>&1 &
app=$!
for _ in $(seq 60); do
    if ! kill -0 "$app" 2>/dev/null; then
        cat /tmp/calculator.log
        echo "the calculator exited before it opened a window" >&2
        exit 1
    fi
    if xwininfo -root -tree | grep >/dev/null -c '"Calculator"'; then
        cat /tmp/calculator.log
        echo "the calculator opened its window"
        exit 0
    fi
    sleep 0.5
done
cat /tmp/calculator.log
xwininfo -root -tree
echo "the calculator opened no window in 30 s" >&2
exit 1
