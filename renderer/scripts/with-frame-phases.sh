#!/usr/bin/env bash
# Runs a command (a Kotlin test run, as a rule) with the FRAME_PHASES build constant on when
# COMPOSE_RUST_FRAME_PHASES=1, and puts the constant back when it ends. The desktop tests run
# this way so the dev shell's frame-phase test sees a recording renderer, while every build
# script that makes a shipped renderer leaves the constant off.
#
# Usage: with-frame-phases.sh <command> [args...]
set -euo pipefail
[[ $# -ge 1 ]] || { echo "usage: $0 <command> [args...]" >&2; exit 2; }
source "$(dirname "${BASH_SOURCE[0]}")/frame-phases-variant.sh"
frame_phases_variant_begin
"$@"
