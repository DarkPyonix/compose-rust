#!/usr/bin/env bash
# Installs what renderer/scripts/build-avif.sh builds the renderer's AVIF decoder with:
# meson and ninja (dav1d), cmake (libavif), and nasm (dav1d's x86-64 assembly).
#
# Run by CI before a renderer build script. A runner image that already has a tool keeps it.
set -euo pipefail

missing=()
for tool in meson ninja cmake nasm; do
    command -v "$tool" >/dev/null || missing+=("$tool")
done
[[ ${#missing[@]} -eq 0 ]] && exit 0
echo "installing ${missing[*]}"

case "$(uname -s)" in
    Linux)
        sudo apt-get update -qq
        sudo apt-get install -y -qq meson ninja-build cmake nasm ;;
    Darwin)
        brew install meson ninja cmake nasm ;;
    MINGW*|MSYS*|CYGWIN*)
        choco install -y --no-progress ninja nasm cmake
        # meson has no package there that is current; uv installs it as a tool.
        command -v meson >/dev/null || uv tool install meson ;;
    *)
        echo "no way to install ${missing[*]} on $(uname -s)" >&2
        exit 1 ;;
esac
