# Sourced by build-windows.sh, which builds the renderer kit, and test-windows.sh, which links
# the renderer's tests beside it. Both compile the `windows` module with the Kotlin toolchain
# and then hand its klibs to konanc themselves, because the toolchain can only link with MinGW
# and Skia is MSVC. What the two have to agree on is here, once: how a path is written for a
# native tool, which Python runs the object rewrite, where a compile left its klib, which klibs
# it resolved, and which compiler it used.
#
# Needs PROJECT_DIR, the renderer/ directory. Sets nothing but `host`.

die() {
    echo "error: $1" >&2
    shift
    local line
    for line in "$@"; do echo "       $line" >&2; done
    exit 1
}

case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*) host=windows ;;
    Darwin) host=macos ;;
    Linux) host=linux ;;
    *) die "this script does not know the host $(uname -s)" ;;
esac

# What a native Windows tool is handed: a path it can open. Forward slashes, because the
# compiler's argument files read a backslash as an escape.
tool_path() {
    if [[ "$host" == windows ]]; then cygpath -m "$1"; else echo "$1"; fi
}

# Prints the Python fix-mingw-objects.py runs with.
#
# Windows puts an app execution alias named python3 on PATH when no interpreter is
# installed, which opens the Store rather than running anything: `command -v` finds it,
# and it answers to `--version` with nothing useful and exit code 0, so a plain existence
# check is not enough. A real interpreter is the one that prints its own version.
find_python() {
    local candidate found
    for candidate in python3 python; do
        found="$(command -v "$candidate" || true)"
        if [[ -n "$found" ]] && "$found" --version >/dev/null 2>&1; then
            echo "$found"
            return 0
        fi
    done
    die "no working python3 on PATH" \
        "fix-mingw-objects.py rewrites the renderer object with it." \
        "A python3 found on PATH that does nothing useful is the Store's app execution" \
        "alias; install Python and put it ahead of that alias."
}

# Prints the output directories of the toolchain's task $1, whatever case it wrote the name
# in, for the reason build-linux.sh gives.
task_dirs() {
    [[ -d "$PROJECT_DIR/build/tasks" ]] || return 0
    find "$PROJECT_DIR/build/tasks" -mindepth 1 -maxdepth 1 -type d -iname "$1"
}

# Removes what the task $1 left, so that it runs again: an up-to-date task logs no arguments,
# and its arguments are where the klib list comes from.
forget_task() {
    local stale
    while IFS= read -r stale; do rm -rf "$stale"; done < <(task_dirs "$1")
}

# Prints the path of the klib $2 the task $1 wrote. Exactly one is an answer: none means the
# compile did not run, and picking one of two would be a guess. $3 is the build's log.
task_klib() {
    local task="$1" name="$2" log="$3" dir klibs count
    klibs="$(while IFS= read -r dir; do
        if [[ -f "$dir/$name" ]]; then echo "$dir/$name"; fi
    done < <(task_dirs "$task"))"
    count="$(printf '%s' "$klibs" | grep -c . || true)"
    [[ "$count" -eq 1 ]] || die \
        "expected one $name in a build/tasks directory named $task (any case), found $count" \
        "Found: ${klibs:-nothing}" \
        "Directories under $PROJECT_DIR/build/tasks: $(ls "$PROJECT_DIR/build/tasks" 2>/dev/null | tr '\n' ' ')" \
        "Full log: $log"
    echo "$klibs"
}

# Writes to $3 every klib the compiles for the target $2 resolved, one a line, read out of the
# debug log $1. The link step has to be handed exactly what the compile used, not a list kept
# by hand.
#
# The arguments are logged as one block per compile, and the block names its target, as
# build-linux.sh reads it. A log written on Windows ends its lines with a carriage return,
# which is taken off first, and names the project's own outputs with either slash. Those are
# left out here, and the caller adds the ones it wants by the path they have on disk.
resolved_klibs() {
    local log="$1" target="$2" out="$3"
    tr -d '\r' <"$log" | awk -v target="-target=$target" '
        /^[A-Z]+ / {
            if (wanted) { for (i = 1; i <= count; i++) print libraries[i] }
            wanted = 0; count = 0
            collecting = /Native metadata compilation args/
            next
        }
        collecting && $0 == target { wanted = 1 }
        collecting && /^-library=/ { libraries[++count] = substr($0, 10) }
        END { if (wanted) { for (i = 1; i <= count; i++) print libraries[i] } }
    ' | grep -vE '[/\\]build[/\\]tasks[/\\]' | sort -u > "$out" || true
    [[ -s "$out" ]] || die "could not read the resolved klib list for $target out of $log" \
        "The Kotlin Toolchain changed its debug output; update the awk block in windows-konan.sh."
}

# Prints a -library line for a konanc argument file for each klib listed in $1.
library_arguments() {
    local line
    while IFS= read -r line; do
        [[ "$host" == windows ]] && line="$(cygpath -m "$line")"
        echo "\"-library=$line\""
    done < "$1"
}

# Prints the konanc the toolchain wrapper unpacked, for whichever machine this is.
find_konanc() {
    local cache candidate konan_home=""
    case "$host" in
        macos) cache="$HOME/Library/Caches/JetBrains/Kotlin/extract.cache" ;;
        linux) cache="$HOME/.cache/JetBrains/Kotlin/extract.cache" ;;
        windows) cache="$(cygpath -u "${LOCALAPPDATA:-$HOME/AppData/Local}")/JetBrains/Kotlin/extract.cache" ;;
    esac
    for candidate in "$cache"/*kotlin-native-prebuilt-*.d; do
        if [[ -f "$candidate/bin/konanc" || -f "$candidate/bin/konanc.bat" ]]; then konan_home="$candidate"; fi
    done
    [[ -n "$konan_home" ]] || die "no Kotlin/Native compiler in the toolchain cache ($cache)" \
        "It is unpacked by the first 'kotlin build' of a native module."
    if [[ "$host" == windows ]]; then echo "$konan_home/bin/konanc.bat"; else echo "$konan_home/bin/konanc"; fi
}
