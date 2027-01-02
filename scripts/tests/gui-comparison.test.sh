#!/usr/bin/env bash
# The comparison with other GUI libraries (#1453), without building any of them.
#
#   - measure.py's own tests pass: what it parses, what it counts, and the whole path with small
#     programs written in Python;
#   - the workflow is called only by ci.yml, and measures on three systems with one action;
#   - every program is built from its lock file, one that fails does not stop the others, and the
#     build still ends red;
#   - no built program leaves the runner: nothing but the numbers and the logs is uploaded, and no
#     target/ folder is cached. The repository is public, and Slint for one asks for more once a
#     program made with it is given to others;
#   - PresentMon is downloaded by the Windows job alone, at one version, and used only after its
#     SHA-256 was checked. It is approved for that runner and nothing else, so it is in no other
#     file here; the check above keeps it out of artifacts and caches.
set -uo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
folder="$root/compose-rust/benches/gui-comparison"
workflow="$root/.github/workflows/test-gui-comparison.yml"
action="$root/.github/actions/gui-comparison/action.yml"
failures=0
ok() { echo "ok    $1"; }
fail() { echo "FAIL  $1" >&2; failures=$((failures + 1)); }

if said="$(python3 -B -I "$folder/measure/test_measure.py" 2>&1)"; then
    ok "measure.py's tests pass"
else
    fail "measure.py's tests: $said"
fi

on="$(sed -n '/^on:/,/^permissions:/p' "$workflow")"
grep -qE '^  workflow_call:' <<<"$on" && ! grep -qE '^  (push|pull_request|workflow_dispatch|schedule):' <<<"$on" &&
    ok "the comparison is only called, never started on its own" || fail "the comparison has a trigger of its own: $on"
[[ "$(grep -c 'uses: ./.github/actions/gui-comparison$' "$workflow")" == 3 ]] &&
    ok "the three systems are measured by the same steps" || fail "the three systems do not share the action"

python3 -I - "$workflow" "$action" <<'PY' || failures=$((failures + 1))
import re, sys
bad, uploads, caches = [], 0, 0
allowed = {"results.json", "table.md", "logs/"}
for path in sys.argv[1:]:
    for step in re.split(r"\n(?=\s+- )", open(path).read()):
        uses = re.search(r"uses: actions/(upload-artifact|cache)(/\w+)?@", step)
        if not uses:
            continue
        block = re.search(r"^( *)path: *(\|)?(.*)\n((?:\1 +.*\n?)*)", step, re.M)
        paths = [one.strip() for one in (block.group(4).splitlines() if block.group(2) else [block.group(3)])] if block else []
        if uses.group(1) == "upload-artifact":
            uploads += 1
            if not paths or any(one.split("/gui-comparison/")[-1] not in allowed for one in paths):
                bad.append(f"an upload takes more than the numbers and the logs: {paths}")
        else:
            caches += 1
            if not uses.group(2):
                bad.append("a step uses the combined actions/cache")
            if "save" in (uses.group(2) or "") and "github.event_name != 'pull_request'" not in step:
                bad.append("a cache can be saved by a pull request")
            if not paths or any(not one.startswith(("~/.cargo/registry/", "~/.cargo/git/")) for one in paths):
                bad.append(f"a cache holds more than the crates' sources: {paths}")
if uploads != 1 or caches != 2:
    bad.append(f"{uploads} uploads and {caches} cache steps found, so this check reads the wrong thing")
for one in bad:
    print("FAIL  " + one, file=sys.stderr)
if bad:
    sys.exit(1)
print("ok    no built program is uploaded or cached")
PY

python3 -I - "$root" "$workflow" "$action" <<'PY' || failures=$((failures + 1))
import pathlib, re, subprocess, sys
root = pathlib.Path(sys.argv[1])
workflow, action = (open(path).read() for path in sys.argv[2:])
bad = []
jobs = dict(re.findall(r"^  (\w+):\n((?:    .*\n|\n|  #.*\n)*)", workflow[workflow.index("\njobs:\n"):], re.M))
naming = [name for name, job in jobs.items() if "presentmon" in job.lower()]
if naming != ["windows"]:
    bad.append(f"PresentMon is named by the jobs {naming}, not by windows alone")
steps = [step for step in re.split(r"\n(?=      - )", jobs.get("windows", "")) if "PresentMon-" in step]
step = steps[0] if len(steps) == 1 else ""
if not re.search(r"^ +VERSION: 2\.6\.1$", step, re.M):
    bad.append("PresentMon's version is not pinned to 2.6.1")
if not re.search(r"^ +SHA256: 809c339627136cb618b1c702a330045614d90bed42a9a4c74f0d817d8142845a$", step, re.M):
    bad.append("PresentMon's SHA-256 is not the one that was approved")
order = [step.find(part) for part in ("set -euo pipefail", 'file="$RUNNER_TEMP/PresentMon-', "curl -f",
         'echo "$SHA256  $file" | sha256sum -c -', 'echo "PRESENTMON=')]
if -1 in order or order != sorted(order) or "continue-on-error" in step:
    bad.append("PresentMon is not checked between its download and its first use")
if "presentmon: ${{ env.PRESENTMON }}" not in jobs.get("windows", ""):
    bad.append("the Windows job does not hand PresentMon to the action")
scroll = [one for one in re.split(r"\n(?=    - )", action) if "--only wheel,scroll" in one]
if len(scroll) != 1 or '${PRESENTMON:+--presentmon "$PRESENTMON"}' not in scroll[0]:
    bad.append("the scroll step does not pass --presentmon")
listed = subprocess.run(["git", "-C", str(root), "ls-files", "-co", "--exclude-standard"],
                        capture_output=True, text=True, check=True).stdout.splitlines()
if kept := [name for name in listed if re.search(r"presentmon[^/]*\.(exe|msi|zip)$", name, re.I)]:
    bad.append(f"PresentMon is in the repository: {kept}")
fetching = [name for name in listed if name.startswith((".github/", "scripts/", "compose-rust/benches/"))
            and name != "scripts/tests/gui-comparison.test.sh" and (root / name).is_file()
            and b"PresentMon/releases/download" in (root / name).read_bytes()]
if fetching != [".github/workflows/test-gui-comparison.yml"]:
    bad.append(f"PresentMon is downloaded by {fetching}")
for one in bad:
    print("FAIL  " + one, file=sys.stderr)
if bad:
    sys.exit(1)
print("ok    PresentMon is pinned, checked before use, and on the Windows runner alone")
PY

# The real script with a cargo that only writes down what it was asked, and fails for iced.
mkdir -p "$root/.scratch"
work="$(mktemp -d "$root/.scratch/gui-comparison-test.XXXXXX")"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/bin"
cat > "$work/bin/cargo" <<'STUB'
#!/usr/bin/env bash
echo "$(basename "$PWD"): cargo $*" >> "$CARGO_LOG"
[[ "$(basename "$PWD")" != "${CARGO_FAIL_IN:-}" ]]
STUB
chmod +x "$work/bin/cargo"
build() { : > "$work/log"; CARGO_LOG="$work/log" CARGO_FAIL_IN="${1:-}" PATH="$work/bin:$PATH" "$root/.github/scripts/gui-comparison.sh" build >"$work/out" 2>&1; }
want='compose-rust: cargo build --release --locked
egui: cargo build --release --locked --features glow --bin compare-egui-glow
egui: cargo build --release --locked
iced: cargo build --release --locked
slint: cargo build --release --locked
gpui: cargo build --release --locked
tauri: cargo install tauri-cli --version 2.13.1 --locked
tauri: cargo tauri build --no-bundle -- --locked'
build && [[ "$(cat "$work/log")" == "$want" ]] && ok "every program is built from its lock file" ||
    fail "the build ran: $(cat "$work/log" "$work/out")"
if build iced; then
    fail "a build that failed passed"
else
    [[ "$(cat "$work/log")" == "$want" ]] && grep -qF 'did not build: iced' "$work/out" &&
        ok "one that does not build is named, and the others are built" || fail "after a failed build: $(cat "$work/log" "$work/out")"
fi
for library in compose-rust egui iced slint gpui tauri; do
    grep -qE "^name = \"compare-$library\"$" "$folder/$library/Cargo.toml" && [[ -f "$folder/$library/Cargo.lock" ]] ||
        fail "$library has no package compare-$library with a lock file"
done

if [[ "$failures" -gt 0 ]]; then
    echo "$failures problem(s) in the comparison" >&2
    exit 1
fi
echo "all passed"
