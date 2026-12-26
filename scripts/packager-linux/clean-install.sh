#!/usr/bin/env bash
# Installs /packages/calculator.<deb|rpm> in a bare container, as a reader of the package
# would, and starts the calculator. Run by .github/workflows/packager-linux.yml.
set -euo pipefail

format="${1:?deb or rpm}"
program=/usr/bin/sample-calculator

case "$format" in
    deb)
        export DEBIAN_FRONTEND=noninteractive
        apt-get update -q
        apt-get install -y --no-install-recommends /packages/calculator.deb
        ;;
    rpm)
        dnf install -y --setopt=install_weak_deps=False /packages/calculator.rpm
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
    deb) apt-get install -y --no-install-recommends xvfb x11-utils ;;
    rpm) dnf install -y --setopt=install_weak_deps=False xorg-x11-server-Xvfb xwininfo ;;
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
    if xwininfo -root -tree | grep -q '"Calculator"'; then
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
