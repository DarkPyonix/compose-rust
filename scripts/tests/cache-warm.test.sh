#!/usr/bin/env bash
# cache-warm.yml fills on main the caches the CI jobs restore, because a run reads only its own
# branch's caches and main's. It is only worth anything if it saves under the very keys those
# jobs restore, and if it runs on main: on a push there and by hand, never on a schedule.
#
# Each key cache-warm.yml saves is compared with the keys the other workflows restore, after
# the parts that name the target (a matrix value, a step output, or the literal value in a job
# that builds one target) are put in one form. A key with no counterpart fails.
#
# Read line by line with the standard library only, as cache-pr-restore-only.test.sh does.
set -uo pipefail
repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
command -v python3 >/dev/null || { echo "FAIL - python3 is needed to read the workflows"; exit 1; }
python3 -I - "$repo_root" <<'PY'
import glob, re, sys

root = sys.argv[1]
failures = 0
def check(ok, msg):
    global failures
    print(("ok   - " if ok else "FAIL - ") + msg)
    if not ok: failures += 1

warm_path = root + "/.github/workflows/cache-warm.yml"
warm = open(warm_path).read()

# Triggers: the top-level `on:` block.
on = re.search(r"^on:\n((?:[ #].*\n|\n)*?)(?=^\S)", warm, re.M)
on = on.group(1) if on else ""
check(re.search(r"^  push:\n    branches: \[main\]\s*$", on, re.M) is not None, "it runs on a push to main")
check(re.search(r"^  workflow_dispatch:", on, re.M) is not None, "it can be dispatched by hand")
check("schedule" not in on, "it has no schedule")
check(re.search(r"^  (pull_request|pull_request_target):", on, re.M) is None, "it does not run on pull requests")
check(re.search(r"runs-on:.*windows|runner: windows|mingwx64", warm, re.I) is None, "it warms nothing on Windows")

def steps(text):
    """(uses, with-lines, id) for every step."""
    out = []
    for block in re.split(r"\n(?=      - )", text):
        uses = re.search(r"^(?:      - |        )uses: (\S+)", block, re.M)
        sid = re.search(r"^(?:      - |        )id: (\S+)", block, re.M)
        key = re.search(r"^          key: (.+)$", block, re.M)
        out.append((uses.group(1) if uses else "", key.group(1).strip() if key else "", sid.group(1) if sid else ""))
    return out

def norm(key, target_vars):
    for v in target_vars:
        key = key.replace(v, "<target>")
    key = re.sub(r"^(compose|gradle-downloads)-(linux|macosarm64)-", r"\1-<target>-", key)
    return key

target_vars = ["${{ matrix.compose_key }}", "${{ steps.target.outputs.compose_key }}"]

train = set()
for path in sorted(glob.glob(root + "/.github/workflows/*.yml")):
    if path == warm_path: continue
    for uses, key, _ in steps(open(path).read()):
        if uses.startswith("actions/cache/restore@") and key:
            train.add(norm(key, target_vars))

warm_steps = steps(warm)
restored = {sid: key for uses, key, sid in warm_steps if uses.startswith("actions/cache/restore@")}
saved = 0
for uses, key, _ in warm_steps:
    if not uses.startswith("actions/cache/save@"): continue
    m = re.search(r"steps\.([\w-]+)\.outputs\.cache-primary-key", key)
    if not m or m.group(1) not in restored:
        check(False, f"a save does not use a restore step's primary key: {key}"); continue
    saved += 1
    k = norm(restored[m.group(1)], target_vars)
    check(k in train, f"the key it saves, {k}, is one a CI job restores")
check(saved == 2, f"{saved} saves found: the patched Compose and its Gradle downloads")
check("amper-cache" not in warm, "it does not warm Amper's cache, which the Maven Central mirror makes unnecessary")

targets = set(re.findall(r"^            compose_key: (\S+)$", warm, re.M))
check(targets and targets <= {"linux", "macosarm64"}, f"it warms Compose for targets the jobs use: {sorted(targets)}")
sys.exit(1 if failures else 0)
PY
