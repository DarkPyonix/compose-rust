#!/usr/bin/env bash
# Usage: ./scripts/tests/run-then-stop-emulator.test.sh
#
# The CI script that stops the Android emulator keeps the status of the cases, and ends within
# its limit when the emulator does not stop or the request to stop it hangs.
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
script="$repo_root/.github/scripts/run-then-stop-emulator.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
failures=0

# Stand-ins for the emulator: the file "up" is there while it runs.
mkdir "$work/bin"
cat > "$work/bin/adb" <<'FAKE'
#!/usr/bin/env bash
case "$FAKE_STOP" in
    clean) rm -f "$FAKE_DIR/up" ;;
    ignored) ;;
    hangs) exec sleep 30 ;;
esac
FAKE
printf '#!/usr/bin/env bash\n[[ -e "$FAKE_DIR/up" ]]\n' > "$work/bin/pgrep"
printf '#!/usr/bin/env bash\ntouch "$FAKE_DIR/killed"\nrm -f "$FAKE_DIR/up"\n' > "$work/bin/pkill"
chmod +x "$work/bin/"*

check() {
    local what="$1" stop="$2" exits="$3" killed="$4" status seen=no begun=$SECONDS
    rm -f "$work/killed"
    touch "$work/up"
    PATH="$work/bin:$PATH" FAKE_DIR="$work" FAKE_STOP="$stop" EMULATOR_STOP_SECONDS=2 \
        "$script" bash -c "exit $exits" >"$work/out" 2>&1
    status=$?
    [[ -e "$work/killed" ]] && seen=yes
    if [[ $status -eq $exits && $seen == "$killed" && ! -e "$work/up" && $((SECONDS - begun)) -lt 15 ]]; then
        echo "ok    $what"
    else
        echo "FAIL  $what: status $status, killed $seen, $((SECONDS - begun)) s"
        cat "$work/out"
        failures=1
    fi
}

check "cases that passed, an emulator that stops" clean 0 no
check "cases that failed keep their status" clean 7 no
check "an emulator that does not stop is killed" ignored 0 yes
check "a request that hangs does not hold the job" hangs 3 yes
exit $failures
