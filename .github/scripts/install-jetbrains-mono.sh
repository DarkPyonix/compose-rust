#!/usr/bin/env bash
# Install JetBrains Mono for the renderer tests, where Skia's FontMgr finds it.
#
# The code editor test that checks `->` stays two glyphs needs a font that joins it through
# `calt`. The font is not committed to the repository, so CI fetches one pinned release and
# checks it against a hard-coded SHA-256 before installing it. A changed archive fails the job
# instead of testing against a font nobody reviewed.
set -euo pipefail

version="2.304"
sha256="6f6376c6ed2960ea8a963cd7387ec9d76e3f629125bc33d1fdcd7eb7012f7bbf"
url="https://github.com/JetBrains/JetBrainsMono/releases/download/v${version}/JetBrainsMono-${version}.zip"

work="${RUNNER_TEMP:-$(mktemp -d)}/jetbrains-mono"
rm -rf "$work"
mkdir -p "$work"
curl --fail --silent --show-error --location --retry 3 -o "$work/font.zip" "$url"

if command -v sha256sum >/dev/null 2>&1; then
    actual="$(sha256sum "$work/font.zip" | cut -d' ' -f1)"
else
    actual="$(shasum -a 256 "$work/font.zip" | cut -d' ' -f1)"
fi
if [ "$actual" != "$sha256" ]; then
    echo "JetBrains Mono ${version}: expected SHA-256 $sha256, got $actual" >&2
    exit 1
fi

unzip -q -o "$work/font.zip" 'fonts/ttf/*.ttf' -d "$work"

case "$(uname -s)" in
    Linux)
        dest="$HOME/.local/share/fonts/JetBrainsMono"
        mkdir -p "$dest"
        cp "$work"/fonts/ttf/*.ttf "$dest/"
        fc-cache -f "$dest"
        fc-list | grep -q "JetBrains Mono" || { echo "fontconfig does not list JetBrains Mono" >&2; exit 1; }
        ;;
    Darwin)
        dest="$HOME/Library/Fonts"
        mkdir -p "$dest"
        cp "$work"/fonts/ttf/*.ttf "$dest/"
        ;;
    MINGW*|MSYS*|CYGWIN*)
        # Per-user fonts are found only when they are registered under HKCU.
        dest="$LOCALAPPDATA/Microsoft/Windows/Fonts"
        mkdir -p "$dest"
        for ttf in "$work"/fonts/ttf/*.ttf; do
            name="$(basename "$ttf")"
            cp "$ttf" "$dest/$name"
            reg add 'HKCU\Software\Microsoft\Windows NT\CurrentVersion\Fonts' \
                //v "${name%.ttf} (TrueType)" //t REG_SZ //d "$(cygpath -w "$dest/$name")" //f >/dev/null
        done
        ;;
    *)
        echo "no font install path for $(uname -s)" >&2
        exit 1
        ;;
esac
echo "installed JetBrains Mono ${version} into $dest"
