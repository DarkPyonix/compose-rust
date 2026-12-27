"""How long a macOS application takes from its start to its first frame, on this Mac.

    uv run scripts/bench/macos-start.py path/to/Some.app

A program this Mac has never run starts more slowly than one it has: macOS checks the new file,
and the graphics driver has no shaders kept for it. Both are kept by file and by the application's
identifier, so the first starts here are of copies with an identifier of their own.

It opens the application's window 20 times, so run it while nobody is using the Mac. The copies
and what macOS kept for them are removed at the end.
"""

import pathlib
import plistlib
import shutil
import statistics
import subprocess
import sys
import tempfile
import threading
import time

COPIES = 5
LATER_STARTS = 3
FIRST_LIMIT_MS = 1500
LATER_LIMIT_MS = 300
IDENTIFIER = "dev.darkpyonix.composerust.start"


def run(*command: str) -> str:
    return subprocess.run(command, check=True, capture_output=True, text=True).stdout.strip()


def until_first_frame(program: pathlib.Path) -> float:
    """Starts the program, waits for the renderer's first-frame line, and ends the program."""
    start = time.monotonic()
    process = subprocess.Popen([program], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace")
    stop = threading.Timer(20, process.kill)
    stop.start()
    drawn = None
    for line in process.stdout:
        if "first frame drawn" in line:
            drawn = (time.monotonic() - start) * 1000
            break
    stop.cancel()
    time.sleep(0.5)
    process.terminate()
    try:
        process.wait(5)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait()
    if drawn is None:
        sys.exit(f"{program} ended or ran for 20 s without drawing a frame")
    time.sleep(0.4)
    return drawn


def sign(path: pathlib.Path, identifier: str) -> None:
    run("codesign", "--force", "--sign", "-", "--identifier", identifier, str(path))


def fresh_copy(app: pathlib.Path, into: pathlib.Path, number: int) -> pathlib.Path:
    copy = into / f"{number}.app"
    shutil.copytree(app, copy, symlinks=True)
    plist = copy / "Contents/Info.plist"
    info = plistlib.loads(plist.read_bytes())
    info["CFBundleIdentifier"] = f"{IDENTIFIER}{number}"
    plist.write_bytes(plistlib.dumps(info))
    sign(copy, f"{IDENTIFIER}{number}")
    return copy / "Contents/MacOS" / info["CFBundleExecutable"]


def idle_program(size: int, into: pathlib.Path) -> list[float]:
    """First starts of a program as large as the application's that does nothing."""
    (into / "fill").write_bytes(bytes(size))
    (into / "idle.c").write_text(
        '__asm__(".section __TEXT,__fill\\n.incbin \\"fill\\"\\n");\nint main(void) { return 0; }\n'
    )
    subprocess.run(["clang", "idle.c", "-o", "idle"], cwd=into, check=True)
    times = []
    for number in range(COPIES):
        copy = into / f"idle{number}"
        shutil.copy(into / "idle", copy)
        sign(copy, f"{IDENTIFIER}.idle{number}")
        start = time.monotonic()
        subprocess.run([copy], check=True)
        times.append((time.monotonic() - start) * 1000)
    return times


def line(name: str, times: list[float], limit: int | None = None) -> bool:
    middle = statistics.median(times)
    held = limit is None or middle <= limit
    verdict = "" if limit is None else f", limit {limit} ms: {'ok' if held else 'OVER'}"
    print(f"{name}: median {middle:.0f} ms, {min(times):.0f} to {max(times):.0f}, {len(times)} starts{verdict}")
    return held


def main() -> None:
    if len(sys.argv) != 2 or not (pathlib.Path(sys.argv[1]) / "Contents/Info.plist").is_file():
        sys.exit(__doc__)
    app = pathlib.Path(sys.argv[1]).resolve()
    print(f"{run('sysctl', '-n', 'machdep.cpu.brand_string')}, macOS {run('sw_vers', '-productVersion')}, {run('uptime').split('load')[-1]}")
    first, later = [], []
    with tempfile.TemporaryDirectory(prefix="macos-start-") as folder:
        into = pathlib.Path(folder)
        for number in range(COPIES):
            program = fresh_copy(app, into, number)
            first.append(until_first_frame(program))
            later += [until_first_frame(program) for _ in range(LATER_STARTS)]
        idle = idle_program(program.stat().st_size, into)
    kept = pathlib.Path(run("getconf", "DARWIN_USER_CACHE_DIR"))
    for number in range(COPIES):
        shutil.rmtree(kept / f"{IDENTIFIER}{number}", ignore_errors=True)
    held = line("first start", first, FIRST_LIMIT_MS)
    held &= line("later start", later, LATER_LIMIT_MS)
    line("first start of a program this size that does nothing", idle)
    sys.exit(0 if held else 1)


if __name__ == "__main__":
    main()
