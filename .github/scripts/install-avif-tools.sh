#!/usr/bin/env bash
# Installs what renderer/scripts/build-avif.sh builds the renderer's AVIF decoder with:
# meson and ninja (dav1d), cmake (libavif), and nasm (dav1d's x86-64 assembly).
#
# Every tool comes from a pinned release, checked against a sha256 written here, for each
# CI OS: Linux x64 and arm64, macOS arm64 and x64, Windows x64. Nothing comes from apt, brew
# or choco, whose versions move under the runner image, so the decoder is built by the same
# tools on every machine and a release that changed under its tag fails here.
# The tools go to .scratch/avif/tools/bin, which build-avif.sh puts first on PATH, and on
# CI into $GITHUB_PATH as well.
#
# Then it fetches dav1d and libavif at their pinned tags and checks those tarballs too,
# before any build starts.
set -euo pipefail

repo_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
tools="$repo_dir/.scratch/avif/tools"
bin="$tools/bin"
dl="$tools/download"
mkdir -p "$bin" "$dl"

MESON_VERSION="1.6.1"
MESON_URL="https://github.com/mesonbuild/meson/releases/download/$MESON_VERSION/meson-$MESON_VERSION.tar.gz"
MESON_SHA256="1eca49eb6c26d58bbee67fd3337d8ef557c0804e30a6d16bfdf269db997464de"

NINJA_VERSION="v1.12.1"
NINJA_BASE="https://github.com/ninja-build/ninja/releases/download/$NINJA_VERSION"
NINJA_LINUX_X64_SHA256="6f98805688d19672bd699fbbfa2c2cf0fc054ac3df1f0e6a47664d963d530255"
NINJA_LINUX_ARM64_SHA256="5c25c6570b0155e95fce5918cb95f1ad9870df5768653afe128db822301a05a1"
NINJA_MACOS_SHA256="89a287444b5b3e98f88a945afa50ce937b8ffd1dcc59c555ad9b1baf855298c9"
NINJA_WINDOWS_X64_SHA256="f550fec705b6d6ff58f2db3c374c2277a37691678d6aba463adcbb129108467a"

CMAKE_VERSION="3.31.6"
CMAKE_BASE="https://github.com/Kitware/CMake/releases/download/v$CMAKE_VERSION"
CMAKE_LINUX_X64_SHA256="5a1133ff103c71eb5120e2cc3de922733e7d8a26a98ae716397e8676adb367bf"
CMAKE_LINUX_ARM64_SHA256="b4cc788d63112b2749b40627e719eb5d3b8ed8f00c36d77189f4019cfe64bc9e"
CMAKE_MACOS_SHA256="330b9514f5112e5ed4fb08b8b05803b776fd9b539a6ae12927d14dcc0ee2ba8d"
CMAKE_WINDOWS_X64_SHA256="d163cd3ab4959b0a53fa8988f2ddbd2e6c501658201e6a154386bad9dbe4f836"

# nasm publishes binaries for Windows and macOS. For Linux it publishes only the source, which
# builds in seconds with the runner's C compiler. Only x86-64 hosts need nasm at all.
NASM_VERSION="2.16.03"
NASM_BASE="https://www.nasm.us/pub/nasm/releasebuilds/$NASM_VERSION"
NASM_SOURCE_SHA256="1412a1c760bbd05db026b6c0d1657affd6631cd0a63cddb6f73cc6d4aa616148"
NASM_MACOS_SHA256="0d29bcd8a5fc617333f4549c7c1f93d1866a4a0915c40359e0a8585bb1a5aa75"
NASM_WINDOWS_X64_SHA256="3ee4782247bcb874378d02f7eab4e294a84d3d15f3f6ee2de2f47a46aa7226e6"

die() { echo "error: $1" >&2; exit 1; }

sha256_of() {
    if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi
}

# Downloads <url> to download/<file> once and refuses it unless its sha256 is <sha>.
fetch() {
    local url="$1" sha="$2" file="$dl/$(basename "$1")"
    [[ -f "$file" ]] || curl -fsSL --retry 3 -o "$file" "$url" || die "could not download $url"
    local actual
    actual="$(sha256_of "$file")"
    if [[ "$actual" != "$sha" ]]; then
        rm -f "$file"
        die "$url does not have the pinned sha256 (expected $sha, got $actual)"
    fi
    echo "$file"
}

unpack() {
    case "$1" in
        *.zip)
            if command -v unzip >/dev/null 2>&1; then
                unzip -q -o "$1" -d "$2"
            else
                # A Windows runner's shell has no unzip; the tar Windows ships reads zip.
                local system_tar="${SYSTEMROOT:-C:\\Windows}\\System32\\tar.exe"
                "$system_tar" -xf "$(cygpath -w "$1")" -C "$(cygpath -w "$2")" ||
                    die "could not unpack $1: no unzip, and $system_tar did not read it"
            fi
            ;;
        *) tar -xf "$1" -C "$2" ;;
    esac
}

case "$(uname -s)" in
    Linux) os=linux ;;
    Darwin) os=macos ;;
    MINGW*|MSYS*|CYGWIN*) os=windows ;;
    *) die "no pinned AVIF build tools for $(uname -s)" ;;
esac
case "$(uname -m)" in
    x86_64|amd64|AMD64) arch=x64 ;;
    aarch64|arm64) arch=arm64 ;;
    *) die "no pinned AVIF build tools for $(uname -m)" ;;
esac
exe=""; [[ "$os" == windows ]] && exe=".exe"

# meson: pure Python, one tarball for every OS, run through a wrapper.
if [[ ! -f "$tools/meson-$MESON_VERSION/meson.py" ]]; then
    unpack "$(fetch "$MESON_URL" "$MESON_SHA256")" "$tools"
fi
{
    echo '#!/usr/bin/env bash'
    echo 'py="$(command -v python3 || command -v python)" || { echo "meson needs Python 3" >&2; exit 1; }'
    echo "exec \"\$py\" \"$tools/meson-$MESON_VERSION/meson.py\" \"\$@\""
} >"$bin/meson"
chmod +x "$bin/meson"

# ninja
if [[ ! -x "$bin/ninja$exe" ]]; then
    case "$os-$arch" in
        linux-x64) f="$(fetch "$NINJA_BASE/ninja-linux.zip" "$NINJA_LINUX_X64_SHA256")" ;;
        linux-arm64) f="$(fetch "$NINJA_BASE/ninja-linux-aarch64.zip" "$NINJA_LINUX_ARM64_SHA256")" ;;
        macos-*) f="$(fetch "$NINJA_BASE/ninja-mac.zip" "$NINJA_MACOS_SHA256")" ;;
        windows-x64) f="$(fetch "$NINJA_BASE/ninja-win.zip" "$NINJA_WINDOWS_X64_SHA256")" ;;
        *) die "no pinned ninja for $os-$arch" ;;
    esac
    unpack "$f" "$bin"
    chmod +x "$bin/ninja$exe"
fi

# cmake: the bin folder stays beside its share folder, which cmake needs, and is linked in.
case "$os-$arch" in
    linux-x64) name="cmake-$CMAKE_VERSION-linux-x86_64"; sha="$CMAKE_LINUX_X64_SHA256"; ext=tar.gz; cbin="bin" ;;
    linux-arm64) name="cmake-$CMAKE_VERSION-linux-aarch64"; sha="$CMAKE_LINUX_ARM64_SHA256"; ext=tar.gz; cbin="bin" ;;
    macos-*) name="cmake-$CMAKE_VERSION-macos-universal"; sha="$CMAKE_MACOS_SHA256"; ext=tar.gz; cbin="CMake.app/Contents/bin" ;;
    windows-x64) name="cmake-$CMAKE_VERSION-windows-x86_64"; sha="$CMAKE_WINDOWS_X64_SHA256"; ext=zip; cbin="bin" ;;
    *) die "no pinned cmake for $os-$arch" ;;
esac
if [[ ! -d "$tools/$name" ]]; then
    unpack "$(fetch "$CMAKE_BASE/$name.$ext" "$sha")" "$tools"
fi
cmake_bin="$tools/$name/$cbin"

# nasm, for x86-64 hosts only.
if [[ "$arch" == x64 && ! -x "$bin/nasm$exe" ]]; then
    case "$os" in
        linux)
            f="$(fetch "$NASM_BASE/nasm-$NASM_VERSION.tar.xz" "$NASM_SOURCE_SHA256")"
            rm -rf "$tools/nasm-$NASM_VERSION"
            unpack "$f" "$tools"
            (cd "$tools/nasm-$NASM_VERSION" && ./configure -q && make -s -j2 nasm) >"$tools/nasm-build.log" 2>&1 \
                || die "nasm $NASM_VERSION did not build; see $tools/nasm-build.log"
            cp "$tools/nasm-$NASM_VERSION/nasm" "$bin/nasm" ;;
        macos)
            unpack "$(fetch "$NASM_BASE/macosx/nasm-$NASM_VERSION-macosx.zip" "$NASM_MACOS_SHA256")" "$tools"
            cp "$tools/nasm-$NASM_VERSION/nasm" "$bin/nasm" ;;
        windows)
            unpack "$(fetch "$NASM_BASE/win64/nasm-$NASM_VERSION-win64.zip" "$NASM_WINDOWS_X64_SHA256")" "$tools"
            cp "$tools/nasm-$NASM_VERSION/nasm.exe" "$bin/nasm.exe" ;;
    esac
    chmod +x "$bin/nasm$exe"
fi

# build-avif.sh reads this to put the pinned cmake first on PATH.
echo "$cmake_bin" >"$tools/cmake-bin-path"
export PATH="$bin:$cmake_bin:$PATH"
if [[ -n "${GITHUB_PATH:-}" ]]; then
    if [[ "$os" == windows ]] && command -v cygpath >/dev/null; then
        cygpath -w "$cmake_bin" >>"$GITHUB_PATH"
        cygpath -w "$bin" >>"$GITHUB_PATH"
    else
        echo "$cmake_bin" >>"$GITHUB_PATH"
        echo "$bin" >>"$GITHUB_PATH"
    fi
fi
echo "meson $(meson --version), ninja $(ninja --version), $(cmake --version | head -1)$([[ "$arch" == x64 ]] && echo ", $(nasm -v)")"

bash "$repo_dir/renderer/scripts/build-avif.sh" --fetch-only
