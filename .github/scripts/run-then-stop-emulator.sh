#!/usr/bin/env bash
# Usage: .github/scripts/run-then-stop-emulator.sh <command> [argument...]
#
# Runs a command against the Android emulator, then stops the emulator within a limit, and
# exits with the command's own status.
#
# The emulator runner action stops the emulator itself, with no limit. After one run whose
# cases had all passed the emulator did not go away, and the job sat there until its own limit
# cancelled it an hour and a half later. The action finds the emulator gone and carries on.
#
# EMULATOR_STOP_SECONDS  how long the emulator may take to stop by itself (default 60)
set -uo pipefail

[[ $# -gt 0 ]] || { echo "usage: $0 <command> [argument...]" >&2; exit 2; }
limit="${EMULATOR_STOP_SECONDS:-60}"

"$@"
status=$?

running() { pgrep -f 'qemu-system' >/dev/null 2>&1; }

# In the background, because asking can hang as well as the stopping.
adb emu kill >/dev/null 2>&1 &
asking=$!
for ((waited = 0; waited < limit; waited++)); do
    running || break
    sleep 1
done
if running; then
    echo "run-then-stop-emulator.sh: the emulator did not stop in $limit s, so it is killed" >&2
    pkill -KILL -f 'qemu-system' || true
fi
kill "$asking" 2>/dev/null || true
echo "run-then-stop-emulator.sh: the command ended with $status"
exit "$status"
