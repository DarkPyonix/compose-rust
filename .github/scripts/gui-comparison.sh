#!/usr/bin/env bash
# The comparison of GUI libraries (compose-rust/benches/gui-comparison), for a CI job.
#
# Usage: gui-comparison.sh build
#          Builds each library's program in its own folder, as that library's SETTINGS.md says.
#          One that does not build does not stop the others, and the exit code is 1 at the end.
#        gui-comparison.sh measure <out> [measure.py options]
#          Measures every one of them, the ones that did not build included: those are failed
#          rows of the table. On Linux it runs under a display without a window manager (Xvfb)
#          and brings its own, because no window is the active one without a manager.
#
# The built programs stay on the machine that built them: README.md says why.
set -uo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$root" || exit 1
folder="compose-rust/benches/gui-comparison"
libraries=(compose-rust egui iced slint gpui tauri)
tauri_cli=2.13.1

build_one() { # library
    cd "$folder/$1" || return 1
    if [[ "$1" == tauri ]]; then
        # Only its own tool applies removeUnusedCommands, which the size depends on.
        cargo install tauri-cli --version "$tauri_cli" --locked &&
            cargo tauri build --no-bundle -- --locked
    elif [[ "$1" == egui ]]; then
        # The OpenGL row is a program of its own. One that fails does not keep the other away.
        local code=0
        cargo build --release --locked --features glow --bin compare-egui-glow || code=1
        cargo build --release --locked || code=1
        return "$code"
    else
        cargo build --release --locked
    fi
}

case "${1:-}" in
    build)
        failed=()
        for library in "${libraries[@]}"; do
            echo "== $library"
            (build_one "$library") || { failed+=("$library"); echo "::error title=$library did not build::see the log above"; }
        done
        if ((${#failed[@]} > 0)); then
            echo "did not build: ${failed[*]}" >&2
            exit 1
        fi
        ;;
    measure)
        out="${2:?usage: $0 measure <out> [options]}"
        shift 2
        exe=""
        [[ "${OSTYPE:-}" == msys* || "${OSTYPE:-}" == cygwin* ]] && exe=.exe
        programs=()
        for library in "${libraries[@]}"; do
            programs+=(--program "$library=$folder/$library/target/release/compare-$library$exe")
        done
        manager=""
        if [[ "$(uname -s)" == Linux ]]; then
            openbox &
            manager=$!
            for _ in $(seq 50); do
                [[ "$(xprop -root _NET_SUPPORTING_WM_CHECK 2>/dev/null)" == *'#'* ]] && break
                sleep 0.2
            done
        fi
        python -I "$folder/measure/measure.py" "${programs[@]}" --out "$out" "$@"
        code=$?
        [[ -z "$manager" ]] || kill "$manager"
        exit "$code"
        ;;
    *)
        echo "usage: $0 build | measure <out> [options]" >&2
        exit 2
        ;;
esac
