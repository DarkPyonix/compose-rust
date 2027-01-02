#!/usr/bin/env bash
# Amper fetches its Kotlin CLI, the JRE that runs it and the Kotlin build tools from Maven
# Central and JetBrains' repository only, so no Gradle mirror reaches them, and Central
# answered both linux-arm64 static renderer jobs of run 48726437673 with 429 until they failed.
# Every job that runs Amper (`./kotlin`, `kotlin.bat`, publish-window.sh, or a renderer build
# script, which runs both) therefore restores Amper's download directory before its first such
# step, and saves it afterwards, so a warm run asks Central for nothing. That cache is the only
# one that holds the directory: a second cache over it stored the same files twice, and the
# restore that came last decided which copy a job got.
#
# windows-static.yml is the one exception: a toolchain cache there never hit on a dispatched
# run, and windows-static-toolchain-cache.test.sh keeps it out.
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

action = open(root + "/.github/actions/amper-cache/action.yml").read()
check("kotlin_cli_version=" in action and "renderer/kotlin" in action,
      "the cache key takes the Amper version from the renderer/kotlin wrapper")
for os_name, where in (("Linux", "$HOME/.cache/JetBrains/Kotlin"),
                       ("macOS", "$HOME/Library/Caches/JetBrains/Kotlin"),
                       ("Windows", '"$LOCALAPPDATA")/JetBrains/Kotlin')):
    check(where in action, f"the cache directory on {os_name} is {where}")
check("$RUNNER_OS-$RUNNER_ARCH" in action, "the cache key names the runner's OS and architecture")
wrapper = open(root + "/renderer/kotlin").read()
check('"$HOME/.cache/JetBrains/Kotlin/cli"' in wrapper and
      '"$HOME/Library/Caches/JetBrains/Kotlin/cli"' in wrapper,
      "the wrapper still bootstraps into <cache directory>/cli")

# The two that measure memory build nothing.
amper_call = re.compile(r"\./kotlin\b|kotlin\.bat|publish-window\.sh"
                        r"|renderer/desktop/scripts/(?!measure-memory|windows-graphics-cost)|build-sample-pages\.sh")
exempt = {("windows-static.yml", "renderer")}

def steps_of(lines):
    job, current = None, None
    for line in lines + ["x:"]:
        m = re.match(r"^  ([A-Za-z0-9_-]+):\s*$", line)
        if m:
            if current: yield job, current
            job, current = m.group(1), None
            continue
        if re.match(r"^      -( |$)", line):
            if current: yield job, current
            current = [line]
        elif current is not None:
            if line.strip() and not line.startswith("        ") and not line.lstrip().startswith("#"):
                yield job, current
                current = None
            else:
                current.append(line)
    if current: yield job, current

jobs_checked = 0
for path in sorted(glob.glob(root + "/.github/workflows/*.yml")):
    name = path.split("/")[-1]
    per_job = {}
    for job, step in steps_of(open(path).read().split("\n")):
        per_job.setdefault(job, []).append(step)
    for job, steps in per_job.items():
        def runs_amper(step):
            text = "\n".join(l for l in step if not l.lstrip().startswith("#"))
            text = re.sub(r"scripts/tests/\S+", "", text)
            return "run:" in text and bool(amper_call.search(text))
        first = next((i for i, s in enumerate(steps) if runs_amper(s)), None)
        if first is None or (name, job) in exempt: continue
        jobs_checked += 1
        joined = ["\n".join(s) for s in steps]
        key = next((i for i, s in enumerate(joined) if "uses: ./.github/actions/amper-cache" in s), None)
        restore = next((i for i, s in enumerate(joined) if "actions/cache/restore@" in s
                        and "steps.amper.outputs.dir" in s and "steps.amper.outputs.key" in s), None)
        save = next((i for i, s in enumerate(joined) if "actions/cache/save@" in s
                     and "steps.amper.outputs.dir" in s), None)
        where = f"{name}:{job}"
        check(key is not None and restore is not None and key < restore < first,
              f"{where} restores Amper's downloads before its first Amper call")
        check(save is not None and save > first, f"{where} saves Amper's downloads after it")
kotlin_dir = re.compile(r"JetBrains/Kotlin|outputs\.toolchain\b|matrix\.toolchain")
for path in sorted(glob.glob(root + "/.github/workflows/*.yml")):
    name = path.split("/")[-1]
    for job, step in steps_of(open(path).read().split("\n")):
        text = "\n".join(step)
        if re.search(r"uses: actions/cache(/restore|/save)?@", text) and kotlin_dir.search(text):
            check(False, f"{name}:{job} caches Amper's directory outside the amper-cache steps")
check(jobs_checked >= 10, f"{jobs_checked} jobs that run Amper were found")
sys.exit(1 if failures else 0)
PY
