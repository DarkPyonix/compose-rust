#!/usr/bin/env bash
# A Maven repository that answers "not found" for a moment fails a whole CI job: run
# 44692946847 lost the linux renderer test to "Could not find
# com.google.protobuf:protobuf-java:3.25.5" in the fork's Compose build, and a rerun passed.
# renderer/scripts/retry-resolution.sh runs a Gradle or Amper build again when, and only when,
# it failed resolving or downloading a dependency. This pins how it behaves, with a stub build
# in place of Gradle, and that every dependency-resolving build CI runs goes through it: the
# fork's Gradle publish (and the Windows skiko build) in build-compose.sh, and the Amper
# wasmJs builds in test.yml.
set -uo pipefail
repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
retry="$repo/renderer/scripts/retry-resolution.sh"
failures=0
check() { if [ "$1" -eq 0 ]; then echo "ok   - $2"; else echo "FAIL - $2"; failures=$((failures + 1)); fi; }

mkdir -p "$repo/.scratch"
work="$(mktemp -d "$repo/.scratch/dependency-download-retries-test.XXXXXX")"
trap 'rm -rf "$work"' EXIT

# A stub build: fails the first $1 runs with the message $2, then succeeds. Counts its runs.
cat > "$work/stub-build" <<'SH'
#!/usr/bin/env bash
count_file="$STUB_DIR/count"
n=$(( $(cat "$count_file" 2>/dev/null || echo 0) + 1 ))
echo "$n" > "$count_file"
if [ "$n" -le "$1" ]; then
    echo "FAILURE: Build failed with an exception." >&2
    echo "$2" >&2
    exit 1
fi
echo "BUILD SUCCESSFUL"
SH
chmod +x "$work/stub-build"

# A sleep that only writes down how long it was asked to wait, so the backoff is checked
# without waiting it out.
mkdir -p "$work/bin"
printf '#!/usr/bin/env bash\necho "$1" >> "$STUB_DIR/waits"\n' > "$work/bin/sleep"
chmod +x "$work/bin/sleep"

run() { # fails_before_success message -> sets status, runs and waits
    rm -f "$work/count" "$work/waits"
    PATH="$work/bin:$PATH" STUB_DIR="$work" DXC_RETRY_LOG="$work/retry.log" \
        "$retry" "$work/stub-build" "$1" "$2" >"$work/out" 2>&1
    status=$?
    runs=$(cat "$work/count" 2>/dev/null || echo 0)
    waits=$(paste -sd' ' "$work/waits" 2>/dev/null || true)
}

test -x "$retry"; check $? "renderer/scripts/retry-resolution.sh exists and is executable"

run 1 "> Could not resolve all artifacts for configuration 'classpath'.
   > Could not find com.google.protobuf:protobuf-java:3.25.5."
[ "$status" -eq 0 ] && [ "$runs" -eq 2 ]
check $? "a build that fails once resolving a dependency is run again and passes (status $status, runs $runs)"

run 1 "Plugin [id: 'org.jetbrains.kotlin.jvm'] was not found in any of the following sources:"
[ "$status" -eq 0 ] && [ "$runs" -eq 2 ]
check $? "a plugin that could not be resolved is retried (status $status, runs $runs)"

run 1 "Could not GET 'https://repo.maven.apache.org/maven2/x.pom'. Received status code 502"
[ "$status" -eq 0 ] && [ "$runs" -eq 2 ]
check $? "a failed download is retried (status $status, runs $runs)"

run 1 "Unable to resolve dependency org.jetbrains.skiko:skiko:0.9"
[ "$status" -eq 0 ] && [ "$runs" -eq 2 ]
check $? "an Amper dependency that could not be resolved is retried (status $status, runs $runs)"

run 9 "> Could not find com.google.protobuf:protobuf-java:3.25.5."
[ "$status" -ne 0 ] && [ "$runs" -eq 3 ]
check $? "a resolution failure that persists stops after three attempts and fails (status $status, runs $runs)"
[ "$waits" = "15 30" ]
check $? "a resolution failure waits 15s, then 30s (waited: $waits)"

run 9 "> Could not GET 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/2.0.21/kotlin-stdlib-2.0.21.pom'. Received status code 429 from server: Too Many Requests"
[ "$status" -ne 0 ] && [ "$runs" -eq 4 ] && [ "$waits" = "60 120 240" ]
check $? "a 429 from the repository is retried four times in all, waiting 60s, 120s, 240s (status $status, runs $runs, waited: $waits)"

run 2 "> Could not GET 'https://repo.maven.apache.org/maven2/x.pom'. Received status code 429 from server: Too Many Requests"
[ "$status" -eq 0 ] && [ "$runs" -eq 3 ]
check $? "a rate limit that lifts lets the build pass (status $status, runs $runs)"

run 1 "e: file:///x/Main.kt:3:5 Unresolved reference 'foo'."
[ "$status" -ne 0 ] && [ "$runs" -eq 1 ]
check $? "a compile error is not retried (status $status, runs $runs)"

run 0 ""
[ "$status" -eq 0 ] && [ "$runs" -eq 1 ] && grep -q "BUILD SUCCESSFUL" "$work/out"
check $? "a passing build runs once and its output still reaches the log (status $status, runs $runs)"

run 2 "WARN  https://repo1.maven.org/maven2: Failed to download https://repo1.maven.org/maven2/x.pom.sha512: java.io.IOException: Unexpected response code for https://repo1.maven.org/maven2/x.pom.sha512. Expected: 200, actual: 429
ERROR: Unable to resolve dependency org.jetbrains.kotlin:kotlin-compiler-embeddable:2.4.10"
[ "$status" -eq 0 ] && [ "$runs" -eq 3 ] && [ "$waits" = "60 120" ]
check $? "an Amper 429 waits like a Gradle one (status $status, runs $runs, waited: $waits)"

run 2 "curl: (22) The requested URL returned error: 429"
[ "$status" -eq 0 ] && [ "$runs" -eq 3 ] && [ "$waits" = "60 120" ]
check $? "a curl download answered 429 waits like a Gradle one (status $status, runs $runs, waited: $waits)"

run 1 "curl: (22) The requested URL returned error: 503"
[ "$status" -eq 0 ] && [ "$runs" -eq 2 ]
check $? "a curl download answered 5xx is retried (status $status, runs $runs)"

run 1 "curl: (22) The requested URL returned error: 404"
[ "$status" -ne 0 ] && [ "$runs" -eq 1 ]
check $? "a curl download answered 404 is not retried (status $status, runs $runs)"

run 1 "ERROR: Unable to reach URL https://repo1.maven.org/maven2/org/jetbrains/skiko/skiko-awt/0.144.6/skiko-awt-0.144.6.pom"
[ "$status" -eq 0 ] && [ "$runs" -eq 2 ]
check $? "an Amper download that could not reach its repository is retried (status $status, runs $runs)"

run 1 "WARN  Unable to download checksums of file skiko-awt-0.144.6.pom"
[ "$status" -eq 0 ] && [ "$runs" -eq 2 ]
check $? "an Amper checksum download that failed is retried (status $status, runs $runs)"

run 1 "e: Test failed: SampleScreenshotTest > calculator FAILED"
[ "$status" -ne 0 ] && [ "$runs" -eq 1 ]
check $? "a failing test is not retried (status $status, runs $runs)"

# Amper replays a failed resolution kept in build/incremental.state, so the retry clears the
# state files that record one, from the project it runs in, and leaves the others.
project="$work/project"
mkdir -p "$project/build/incremental.state"
printf 'x diagnostics.UnableToDownloadChecksums skiko-awt-0.144.6.pom\n' > "$project/build/incremental.state/failed"
printf 'x resolved org.jetbrains.skiko:skiko-awt:0.144.6\n' > "$project/build/incremental.state/resolved"
rm -f "$work/count" "$work/waits"
(cd "$project" && PATH="$work/bin:$PATH" STUB_DIR="$work" DXC_RETRY_LOG="$work/retry.log" \
    "$retry" "$work/stub-build" 1 "Unable to resolve dependency org.jetbrains.skiko:skiko-awt:0.144.6") >"$work/out" 2>&1
status=$?
[ "$status" -eq 0 ] && [ ! -e "$project/build/incremental.state/failed" ] && [ -e "$project/build/incremental.state/resolved" ]
check $? "a retry removes the cached resolution failure and keeps the other state (status $status)"

# The Maven Central mirror: on a GitHub runner build-compose.sh installs the init script into
# the Gradle user home before it builds anything, and installs nothing elsewhere. The bogus
# target stops it right after that, so nothing is fetched or built.
mirror_init="$repo/renderer/scripts/maven-central-mirror.gradle"
grep -q "@MIRROR@" "$mirror_init" && grep -q "repo.maven.apache.org" "$mirror_init"
check $? "maven-central-mirror.gradle points Maven Central at @MIRROR@ and keeps Central behind it"
# Where Central goes: Gradle gives up on a 429 rather than asking the next repository, so
# Central behind the mirror has to come after every other repository. Run 45488752618 lost
# the fork build to it: the plugin portal's develocity-gradle-plugin and Google's
# com.android.settings.gradle.plugin are not on the mirror, and Central, asked before the
# portal and Google, answered 429. A real Gradle applies the init script to a probe and prints
# each repository list; nothing is resolved. Gradle comes from DXC_GRADLE or PATH.
gradle_bin="${DXC_GRADLE:-$(command -v gradle || true)}"
if [ -n "$gradle_bin" ]; then
    probe="$work/mirror-probe"
    mkdir -p "$probe"
    sed "s#@MIRROR@#https://mirror.example/m2/#" "$mirror_init" > "$work/mirror-init.gradle"
    cat > "$probe/settings.gradle" <<'GRADLE'
pluginManagement { repositories { mavenCentral(); google(); gradlePluginPortal() } }
buildscript { repositories { mavenLocal(); mavenCentral(); google(); gradlePluginPortal() } }
rootProject.name = 'mirror-probe'
def show(String label, repos) {
    println(label + ': ' + repos.collect { it instanceof MavenArtifactRepository ? it.url.toString().replaceAll('/+$', '') : it.name }.join(' '))
}
show('pluginManagement', settings.pluginManagement.repositories)
show('settings-buildscript', settings.buildscript.repositories)
gradle.beforeProject { p ->
    p.repositories { mavenLocal(); mavenCentral(); google(); gradlePluginPortal(); maven { url = 'https://repo1.maven.org/maven2/' } }
}
gradle.afterProject { p -> show('project', p.repositories) }
GRADLE
    "$gradle_bin" -q --offline --no-daemon --gradle-user-home "$work/probe-home" \
        -I "$work/mirror-init.gradle" -p "$probe" help > "$work/probe.out" 2>&1
    probe_status=$?
    line() { grep "^$1: " "$work/probe.out" | sed "s/^$1: //" | sed 's#file:[^ ]*#local#g'; }
    central=https://repo.maven.apache.org/maven2
    m=https://mirror.example/m2
    google=https://dl.google.com/dl/android/maven2
    portal=https://plugins.gradle.org/m2
    [ "$probe_status" -eq 0 ] && [ "$(line pluginManagement)" = "$m $google $portal $central" ]
    check $? "plugin repositories read the mirror first and Central last ($(line pluginManagement); status $probe_status)"
    [ "$(line settings-buildscript)" = "local $m $google $portal $central" ]
    check $? "the settings classpath asks Google and the plugin portal before Central ($(line settings-buildscript))"
    [ "$(line project)" = "local $m $google $portal $m $central" ]
    check $? "a project's repositories keep their order with Central once, at the end ($(line project))"
    [ "$probe_status" -eq 0 ] || sed 's/^/    /' "$work/probe.out"
else
    echo "skip - no Gradle on PATH or in DXC_GRADLE, so the repository order is not run"
fi

compose_at() { # env... -> runs build-compose.sh up to its argument check
    env -u GITHUB_ACTIONS -u DXC_MAVEN_CENTRAL_MIRROR "$@" GRADLE_USER_HOME="$work/gh" \
        DXC_COMPOSE_BUILD="$work/compose-build" \
        "$repo/renderer/scripts/build-compose.sh" --bogus >/dev/null 2>&1
}
rm -rf "$work/gh"; compose_at GITHUB_ACTIONS=true
installed="$work/gh/init.d/dxc-maven-central-mirror.gradle"
grep -q "def mirror = 'https://maven-central.storage-download.googleapis.com/maven2/'" "$installed" 2>/dev/null
check $? "on a GitHub runner build-compose.sh installs the Google Maven Central mirror into init.d"
awk '/MAVEN_CENTRAL_MIRROR" != off/{on=1} on && /export COMPOSE_MAVEN_MIRROR="\$MAVEN_CENTRAL_MIRROR"/{found=1} on && /^fi/{on=0} END{exit !found}' "$repo/renderer/scripts/build-compose.sh"
check $? "build-compose.sh names the mirror to the fork's own repository lists (COMPOSE_MAVEN_MIRROR) only when it installs it"
rm -rf "$work/gh"; compose_at GITHUB_ACTIONS=true DXC_MAVEN_CENTRAL_MIRROR=https://mirror.example/m2/
grep -q "def mirror = 'https://mirror.example/m2/'" "$installed" 2>/dev/null
check $? "DXC_MAVEN_CENTRAL_MIRROR names another mirror"
rm -rf "$work/gh"; compose_at GITHUB_ACTIONS=true DXC_MAVEN_CENTRAL_MIRROR=off
[ ! -e "$installed" ]
check $? "DXC_MAVEN_CENTRAL_MIRROR=off installs no mirror"
rm -rf "$work/gh"; compose_at
[ ! -e "$installed" ]
check $? "off CI build-compose.sh leaves the Gradle user home alone"

# The Gradle downloads of the fork build are kept between runs in every job that builds the
# fork's Compose without setup-gradle (which keeps the Gradle home itself), restored from an
# older key when build-compose.sh changed, and saved only off pull requests.
for wf in test-kn-desktop-renderer.yml static-renderer.yml windows-static.yml test-windows-resize-metrics.yml; do
    f="$repo/.github/workflows/$wf"
    n_build=$(grep -c 'run: ./renderer/scripts/build-compose.sh' "$f")
    n_restore=$(grep -c 'id: gradle-downloads' "$f")
    [ "$n_restore" -ge 1 ] && [ "$n_restore" -le "$n_build" ] &&
        grep -q 'key: gradle-downloads-.*hashFiles(.renderer/scripts/build-compose.sh.' "$f" &&
        grep -q 'gradle-downloads-.*-$' "$f" &&
        grep -q '~/.gradle/caches/modules-2' "$f" &&
        grep -q 'key: ${{ steps.gradle-downloads.outputs.cache-primary-key }}' "$f"
    check $? "$wf keeps the fork build's Gradle downloads between runs"
done

# Wiring: every dependency-resolving build CI runs goes through the wrapper.
build_compose="$repo/renderer/scripts/build-compose.sh"
grep -Eq '^[[:space:]]*"\$RETRY"[[:space:]]+"\$publish"' "$build_compose"
check $? "build-compose.sh runs the fork's Gradle publish through the retry wrapper"
grep -Eq '^[[:space:]]*"\$RETRY"[[:space:]]+bash[[:space:]]+"\$skiko_script"' "$build_compose"
check $? "build-compose.sh runs the Windows skiko Gradle build through the retry wrapper"
! grep -Eq '^[[:space:]]*("\$publish"|bash[[:space:]]+"\$skiko_script")' "$build_compose"
check $? "build-compose.sh has no unwrapped Gradle invocation left"

test_yml="$repo/.github/workflows/test.yml"
grep -Eq 'run: \./scripts/retry-resolution\.sh \./kotlin task :web:buildWasmJsAppWasmJsDebug' "$test_yml"
check $? "test.yml builds the wasmJs app bundle through the retry wrapper"
grep -Eq 'run: \./scripts/retry-resolution\.sh \./kotlin build -p \$\{\{ matrix\.platform \}\}' "$test_yml"
check $? "test.yml runs the Amper build (wasmJs and the other platforms) through the retry wrapper"
grep -Eq '\./scripts/retry-resolution\.sh \./kotlin task :web:buildWasmJsAppWasmJsDebug' "$repo/scripts/build-sample-pages.sh"
check $? "build-sample-pages.sh builds the wasm module through the retry wrapper"
grep -Eq 'run: \./scripts/retry-resolution\.sh \./kotlin test -p \$\{\{ matrix\.platform \}\}' "$test_yml"
check $? "test.yml runs the Amper tests through the retry wrapper"
grep -q 'DXC_RETRY_LOG: ${{ runner.temp }}/' "$test_yml"
check $? "test.yml keeps the retry log in the runner's temp directory"

# Every Amper module declares the Google Maven Central mirror ahead of the implicit Central fallback.
for mod in "$repo"/renderer/*/module.yaml; do
    grep -q 'https://maven-central.storage-download.googleapis.com/maven2/' "$mod"
    check $? "$(basename "$(dirname "$mod")")/module.yaml reads Maven Central through Google's mirror"
done

# Every ./kotlin test step in CI workflows runs through retry-resolution.sh.
for wf in static-renderer.yml test-kn-desktop-renderer.yml test-native-renderer.yml test.yml; do
    ! grep -Eq 'run: (xvfb-run [^#]* )?\./kotlin test' "$repo/.github/workflows/$wf"
    check $? "$wf has no unwrapped ./kotlin test invocation"
done

# Every Amper run CI makes, in a workflow or in a script a workflow calls, goes through the retry:
# `./kotlin`, the wrapper by its path, or kotlin.bat, followed by a command that resolves
# dependencies. A line that only names one (a comment, a message, a "fix:" hint) is not a run.
python3 -I - "$repo" <<'PY' > "$work/kotlin-runs" 2>&1
import glob, os, re, sys
repo = sys.argv[1]
files = sorted(glob.glob(f"{repo}/.github/workflows/*.yml") + glob.glob(f"{repo}/.github/scripts/*.sh")
               + glob.glob(f"{repo}/renderer/scripts/*.sh") + glob.glob(f"{repo}/renderer/desktop/scripts/*.sh")
               + glob.glob(f"{repo}/scripts/*.sh") + glob.glob(f"{repo}/scripts/*/*.sh"))
run = re.compile(r'(?<![`\w/.-])(\./kotlin|"\$KOTLIN_WRAPPER"|kotlin\.bat)\s+(--log-level=\S+\s+)?(build|test|run|task|publish)\b')
wrapped = re.compile(r'retry-resolution\.sh|"\$retry"|"\$RETRY"')
message = re.compile(r'^\s*(echo|printf|die|warn|fail|ok|[A-Za-z_]+=")|"fix:|^\s*#')
for path in files:
    if "/scripts/tests/" in path:
        continue
    logical = []
    for line in open(path, encoding="utf-8"):
        line = line.rstrip("\n")
        if logical and logical[-1].endswith("\\"):
            logical[-1] = logical[-1][:-1] + " " + line.strip()
        else:
            logical.append(line)
    for n, line in enumerate(logical, 1):
        if message.search(line) or not run.search(line):
            continue
        if not wrapped.search(line):
            print(f"{os.path.relpath(path, repo)}: {line.strip()}")
PY
[ ! -s "$work/kotlin-runs" ]
check $? "every Amper run in CI and the scripts it calls goes through retry-resolution.sh$(sed 's/^/\n      unwrapped: /' "$work/kotlin-runs")"

ps1="$repo/renderer/desktop/scripts/build-native-windows.ps1"
grep -q "Join-Path \$ProjectDir \"scripts\\\\retry-resolution.sh\"" "$ps1" &&
    grep -q '\$ProbeText -notmatch \$ResolutionPattern' "$ps1" &&
    grep -q '\$ProbeText -match \$RateLimitPattern' "$ps1"
check $? "build-native-windows.ps1 retries its Amper run on the failures retry-resolution.sh names, and only those"
# The PowerShell retry reads both patterns out of the script by these two lines.
grep -Eq "^pattern='[^']+'$" "$retry" && grep -Eq "^rate_limited='[^']+'$" "$retry"
check $? "retry-resolution.sh keeps its patterns on single-quoted lines build-native-windows.ps1 can read"

# Every curl that fetches from Maven Central or JetBrains retries, with a wait long enough for
# a rate limit, and none is piped into tar, where a retried transfer would be appended.
python3 -I - "$repo" <<'PY' > "$work/curl-runs" 2>&1
import glob, os, re, sys
repo = sys.argv[1]
files = sorted(glob.glob(f"{repo}/.github/workflows/*.yml") + glob.glob(f"{repo}/.github/scripts/*.sh")
               + glob.glob(f"{repo}/renderer/scripts/*.sh") + glob.glob(f"{repo}/renderer/desktop/scripts/*.sh")
               + glob.glob(f"{repo}/scripts/*.sh") + glob.glob(f"{repo}/scripts/*/*.sh")
               + [f"{repo}/renderer/kotlin", f"{repo}/renderer/kotlin.bat"])
for path in files:
    if "/scripts/tests/" in path:
        continue
    text = open(path, encoding="utf-8").read()
    logical = re.sub(r"\\\n\s*", " ", text).split("\n")
    # prefetch-github-assets.sh downloads Maven Central's Kotlin/Native through "$url".
    remote = path.endswith("prefetch-github-assets.sh") or path.endswith("/renderer/kotlin") or path.endswith("kotlin.bat")
    for line in logical:
        if not re.search(r"(?<![\w-])curl(\.exe)?\s", line) or line.lstrip().startswith(("#", "@rem")):
            continue
        if re.search(r"command -v curl|Get-Command curl", line):
            continue
        if not (remote or re.search(r"maven|jetbrains|kotlin", line, re.I)):
            continue
        rel = os.path.relpath(path, repo)
        delay = re.search(r"--retry-delay\s+(\d+)", line)
        if "--retry " not in line or not delay or int(delay.group(1)) < 30:
            print(f"{rel}: no retry waiting out a rate limit: {line.strip()}")
        if re.search(r"curl[^|]*\|\s*tar", line):
            print(f"{rel}: piped into tar: {line.strip()}")
PY
[ ! -s "$work/curl-runs" ]
check $? "every Maven Central and JetBrains download retries with a wait for a rate limit$(sed 's/^/\n      /' "$work/curl-runs")"

# The Kotlin/Native toolchain, which Amper fetches from Maven Central and gives up on at the first
# 429, is fetched ahead by curl wherever a native module is built.
for f in build-macos.sh build-linux.sh build-windows.sh build-ios.sh; do
    grep -q 'DXC_PREFETCH_KOTLIN_NATIVE=1 DXC_RETRY_LOG=' "$repo/renderer/desktop/scripts/$f"
    check $? "$f fetches the Kotlin/Native toolchain ahead of its build"
done
grep -q 'DXC_PREFETCH_KOTLIN_NATIVE="$native_modules" "$script_dir/prefetch-github-assets.sh"' "$repo/renderer/scripts/publish-window.sh"
check $? "publish-window.sh fetches the Kotlin/Native toolchain ahead when it builds a native module"
for name in macos-aarch64.tar.gz linux-x86_64.tar.gz linux-aarch64.tar.gz windows-x86_64.zip; do
    grep -q "kotlin-native-prebuilt-2.4.10-$name|[0-9a-f]\{10\}-kotlin-native-prebuilt-2.4.10-$name\"" "$repo/renderer/scripts/prefetch-github-assets.sh"
    check $? "prefetch-github-assets.sh fetches kotlin-native-prebuilt-2.4.10-$name under Amper's name for it"
done

# The dx Android build: its Gradle resolution is retried, and Gradle's downloads are kept between
# runs, keyed on the dx version the job installs.
apks="$repo/scripts/build-sample-apks.sh"
samples_yml="$repo/.github/workflows/test-samples.yml"
grep -q 'renderer/scripts/retry-resolution.sh" \\$' "$apks" && grep -q '^        dx build --package' "$apks"
check $? "build-sample-apks.sh runs dx build through the retry wrapper"
dx_version="$(sed -n 's/.*cargo install dioxus-cli --version \([0-9.]*\) --locked.*/\1/p' "$samples_yml" | head -1)"
[ -n "$dx_version" ] && grep -q "key: gradle-android-dx-$dx_version-\${{ hashFiles(" "$samples_yml" &&
    grep -q '            ~/.gradle/caches$' "$samples_yml" && grep -q '            ~/.gradle/wrapper$' "$samples_yml" &&
    grep -q "            gradle-android-dx-$dx_version-$" "$samples_yml"
check $? "test-samples.yml keeps the Android build's Gradle caches, keyed on the dx it installs ($dx_version)"

# Every job that runs Amper restores the toolchain's own directory, where it keeps what it
# resolved (.m2.cache) and downloaded (download.cache): ~/Library/Caches/JetBrains/Kotlin on
# macOS, ~/.cache/JetBrains/Kotlin on Linux, %LOCALAPPDATA%\JetBrains\Kotlin on Windows. The
# Windows static renderer job is left out on purpose (windows-static-toolchain-cache.test.sh).
python3 -I - "$repo/.github/workflows" <<'PY' > "$work/cache-jobs" 2>&1
import glob, re, sys
amper = re.compile(r'\./kotlin\s+(build|test|run|task|publish)|build-(macos|linux|windows|ios|native|native-linux|sample-ios)\.sh|'
                   r'build-native-windows\.ps1|publish-window\.sh|build-sample-pages\.sh')
cached = re.compile(r'JetBrains/Kotlin|matrix\.toolchain|steps\.target\.outputs\.toolchain')
for path in sorted(glob.glob(sys.argv[1] + "/*.yml")):
    name = path.split("/")[-1]
    jobs, job, in_jobs = {}, None, False
    for line in open(path, encoding="utf-8"):
        if line.startswith("jobs:"):
            in_jobs = True; continue
        if not in_jobs: continue
        m = re.match(r"^  ([A-Za-z0-9_-]+):\s*$", line)
        if m:
            job = m.group(1); jobs[job] = []; continue
        if job: jobs[job].append(line)
    for job, lines in jobs.items():
        runs = [l for l in lines if re.match(r"^\s+(run:|\S.*)", l) and not l.lstrip().startswith("#")
                and amper.search(l) and "bash scripts/tests/" not in l]
        if not runs or (name, job) == ("windows-static.yml", "renderer"):
            continue
        body = "".join(lines)
        if not re.search(r"actions/cache/restore@", body) or not cached.search(body):
            print(f"{name}:{job} runs Amper but restores no JetBrains/Kotlin cache")
PY
[ ! -s "$work/cache-jobs" ]
check $? "every job that runs Amper restores the Kotlin toolchain's downloads$(sed 's/^/\n      /' "$work/cache-jobs")"

if [ "$failures" -ne 0 ]; then echo "$failures check(s) failed"; exit 1; fi
echo "ok    transient dependency downloads are retried in the fork Compose build and Amper builds"
