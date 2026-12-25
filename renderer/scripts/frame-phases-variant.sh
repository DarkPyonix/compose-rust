# Sourced by the renderer build scripts. Chooses whether the renderer being built records
# frame phases, which a renderer build asks for with COMPOSE_RUST_FRAME_PHASES=1 and an
# application reads with the Cargo feature `frame-phases`.
#
# The switch is one build constant, `FRAME_PHASES` in
# desktop/src/renderer/FramePhasesBuild.kt, which every renderer module shares through a
# symlink. A renderer built with it false has no clock read and no branch of the
# instrumentation: the compiler drops every `if (FRAME_PHASES)` block. A build with it on
# turns the constant true for the length of the build and puts the file back when the build
# ends, however it ends.
#
# The output directory records which build it holds in `renderer.features`, one feature a
# line, so the Host's build and a release can tell the two apart.

FRAME_PHASES_VARIANT_FILE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/desktop/src/renderer/FramePhasesBuild.kt"
FRAME_PHASES_VARIANT_OFF='internal const val FRAME_PHASES = false'
FRAME_PHASES_VARIANT_ON='internal const val FRAME_PHASES = true'

# Whether this build records frame phases.
frame_phases_variant_on() {
    [[ "${COMPOSE_RUST_FRAME_PHASES:-0}" == "1" ]]
}

# Turns the constant on when it is asked for, and arranges for it to be put back on exit,
# after whatever the calling script already does on exit.
frame_phases_variant_begin() {
    frame_phases_variant_on || return 0
    local file="$FRAME_PHASES_VARIANT_FILE"
    if ! grep -qxF "$FRAME_PHASES_VARIANT_OFF" "$file"; then
        echo "error: $file does not hold the line '$FRAME_PHASES_VARIANT_OFF', so the frame-phase build cannot turn it on" >&2
        exit 1
    fi
    local backup
    backup="$(cd "$(dirname "$file")/../../.." && pwd)/build/frame-phases-variant/FramePhasesBuild.kt"
    mkdir -p "$(dirname "$backup")"
    cp "$file" "$backup"
    FRAME_PHASES_VARIANT_BACKUP="$backup"
    # Written through the symlinks' target, so every module sees the same constant.
    sed -e "s/^$FRAME_PHASES_VARIANT_OFF\$/$FRAME_PHASES_VARIANT_ON/" "$backup" > "$file"
    local previous=""
    eval "set -- $(trap -p EXIT)"
    previous="${3:-}"
    trap "frame_phases_variant_end${previous:+; $previous}" EXIT
}

# Puts the constant back as it is checked in. Safe to call more than once.
frame_phases_variant_end() {
    [[ -n "${FRAME_PHASES_VARIANT_BACKUP:-}" ]] || return 0
    cp "$FRAME_PHASES_VARIANT_BACKUP" "$FRAME_PHASES_VARIANT_FILE"
    FRAME_PHASES_VARIANT_BACKUP=""
}

# Records in the output directory $1 whether this build records frame phases.
frame_phases_variant_mark() {
    local out="$1" features="$1/renderer.features"
    mkdir -p "$out"
    touch "$features"
    if frame_phases_variant_on; then
        grep -qx framePhases "$features" || printf 'framePhases\n' >> "$features"
    fi
}
