#!/usr/bin/env python3
"""Measures the programs of this folder from outside, one at a time, and writes the table.

    python -I measure.py --program egui=<path> --program compose-rust=<path> ... --out <directory>

Standard library only. Nothing here makes a number smaller: nothing is trimmed, emptied or given
back, and what could not be read is written as `unread`, never as 0.

Writes results.json (every reading), table.md and logs/ (what each program printed) into --out.
Exits 1 when a program failed a reading, after all the others have been measured.
"""

import argparse
import base64
import csv
import ctypes
import json
import math
import os
import platform
import re
import signal
import statistics
import struct
import subprocess
import sys
import threading
import time
from dataclasses import dataclass
from pathlib import Path

OURS = "compose-rust"
SCREENS = ("blank", "form", "list", "chat")
# What can be asked for with --only, and the screens each is read on.
#   wheel   the pictures Windows showed while a wheel was turned over the window (PresentMon)
#   scroll  the program's own `frames` with --scroll, and the memory after it, from one run
MEASURES = {
    "size": ("files",),
    "start": ("blank", "chat"),
    "wheel": ("list", "chat"),
    "scroll": ("list", "chat"),
    "memory": SCREENS,
    "cpu": ("blank", "chat"),
}
# The crates whose versions stand beside a library's numbers.
CRATES = {"egui": ("eframe",), "gpui": ("gpui", "gpui-component"), "tauri": ("tauri", "wry")}
# Where each program calls common::frame(), from its SETTINGS.md.
POINTS = {
    "compose-rust": "start of a frame, before layout, drawing and present",
    "egui": "before painting and present",
    "iced": "after present",
    "slint": "after drawing, before present",
    "gpui": "after present",
    "tauri": "requestAnimationFrame, before the paint",
}


@dataclass(frozen=True)
class Variant:
    """A library drawn another way than its documentation recommends: a row of its own, for the
    blank window at rest. Each is from its library's documentation or source, see SETTINGS.md."""

    library: str
    name: str
    setting: str  # what the table says was set
    environment: dict
    program: str = ""  # what the name of a program of its own ends with, where it needs one
    systems: tuple = ("win32", "darwin", "linux")

    def row(self):
        return f"{self.library}, {self.name}"


VARIANTS = (
    Variant("iced", "processor", "ICED_BACKEND=tiny-skia", {"ICED_BACKEND": "tiny-skia"}),
    Variant("slint", "processor", "SLINT_BACKEND=winit-software", {"SLINT_BACKEND": "winit-software"}),
    Variant("egui", "OpenGL", "eframe's glow renderer, which draws with the graphics card too; a program of "
            "its own, because it is a feature", {}, program="-glow"),
    Variant("tauri", "webview without the graphics card", "WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS=--disable-gpu, "
            "which Microsoft documents for development and not for a product",
            {"WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS": "--disable-gpu"}, systems=("win32",)),
)
# What has no row, and why, so that nobody looks for it.
NO_PROCESSOR_SETTING = {
    "compose-rust": "no such setting",
    "egui": "eframe has no processor renderer",
    "gpui": "no such setting; it takes a software adapter only where there is no other",
    "tauri": "documented for Windows only",
}


def variants_of(programs):
    """The other ways to draw that there are here."""
    return [one for one in VARIANTS if one.library in programs and sys.platform.startswith(one.systems)]


@dataclass(frozen=True)
class Waits:
    """Every wait of a run, in seconds, and how often a thing is repeated."""

    starts: int = 10
    first_frame: float = 60  # with neither a first frame nor a window by then it has failed
    window_alone: float = 5  # at rest: a window this long without a first frame reports none
    memory_at: tuple = (10, 300)  # after the first frame
    cpu_from: float = 120  # after the first frame: whatever a program does on starting is over
    cpu_for: float = 60
    scrolls: int = 3
    before_scroll: float = 2  # SCROLL_AFTER and SCROLL_FOR of common/src/lib.rs
    scroll_for: float = 10
    scroll_slack: float = 60
    after_scroll: float = 10
    close: float = 5  # how long a program that was asked to close may take
    look: float = 0.5  # how often its processes and its window are looked at


FULL = Waits()
QUICK = Waits(starts=2, window_alone=2, memory_at=(3, 10), cpu_from=4, cpu_for=5, scrolls=1, after_scroll=2)


class Failed(Exception):
    """A program did not do what was asked of it. Its cell says why; the others are measured."""


class NotCounted(Exception):
    """The program did its part and the reading still says nothing about it."""


# ---------------------------------------------------------------------------------------------
# The three systems. Each says which processes and windows there are, what they cost, and how to
# end one.


@dataclass(frozen=True)
class Process:
    pid: int
    parent: int
    started: int  # with the pid it names one process: a pid is used again. Larger is later
    name: str
    owner: int = 0  # the process the system counts this one under, where it is not the parent


@dataclass(frozen=True)
class Window:
    id: int
    x: int
    y: int
    width: int
    height: int

    def is_one(self):
        """Systems and libraries keep small helper windows, which nobody sees."""
        return self.width >= 100 and self.height >= 100


# The libraries of the system and of its graphics drivers that draw with a graphics API.
GRAPHICS = re.compile(
    r"(d3d(9|10|11|12)\w*|dxgi|opengl32|vulkan-1|vk_swiftshader|libegl|libglesv2|"
    r"nvoglv\w*|nvwgf2um\w*|nvd3dum\w*|amdxx\w*|atidxx\w*|atio6axx|amdvlk\w*|ig\w*icd\w*|igd\w*um\w*|igvk\w*)\.dll"
    r"|lib(GL|GLX|EGL|GLES|OpenGL|vulkan|gallium|nvidia)[\w.+-]*\.so[\w.]*|\w+_dri\.so", re.I)
# The ones of them that are a graphics card made of processor time and this process's memory.
SOFTWARE_DRIVER = re.compile(r"d3d10warp|swiftshader|vulkan_lvp|swrast|llvmpipe", re.I)


def graphics_libraries(names):
    """The graphics libraries among the files a process has loaded, given by name or by path."""
    found = {re.split(r"[\\/]", name.strip())[-1] for name in names}
    return sorted({name.lower() if name.lower().endswith(".dll") else name
                   for name in found if GRAPHICS.fullmatch(name)}, key=str.lower)


def parse_maps(text):
    """The files in /proc/<pid>/maps."""
    return {line.split(None, 5)[5] for line in text.splitlines() if len(line.split(None, 5)) == 6}


def run_text(*command, timeout=60):
    """What a command printed, or "" where it is missing, fails or hangs."""
    try:
        done = subprocess.run(
            command, capture_output=True, encoding="utf-8", errors="replace", timeout=timeout,
            stdin=subprocess.DEVNULL,
        )
    except (OSError, subprocess.TimeoutExpired):
        return ""
    return done.stdout if done.returncode == 0 else ""


def sudo_drops_cache(*command):
    """Runs a command that empties the file cache. None when it did, or why it did not."""
    try:
        done = subprocess.run(
            ("sudo", "-n", *command), capture_output=True, text=True, timeout=120,
            stdin=subprocess.DEVNULL,
        )
    except (OSError, subprocess.TimeoutExpired) as error:
        return f"not cold: the file cache could not be emptied: {error}"
    if done.returncode:
        return "not cold: the file cache could not be emptied: " + (done.stderr.strip() or "sudo failed")
    return None


class Unix:
    popen = {}
    becomes = False  # whether `command` starts something that turns into the program

    def now(self):
        return time.time_ns()

    def command(self, argv):
        return argv

    def ask_to_close(self, pid):
        self._signal(pid, signal.SIGTERM)

    def kill(self, pid):
        self._signal(pid, signal.SIGKILL)

    @staticmethod
    def _signal(pid, number):
        try:
            os.kill(pid, number)
        except ProcessLookupError:
            pass


class Linux(Unix):
    values = (("pss_kb", "PSS"), ("rss_kb", "RSS"), ("private_kb", "Private"))
    # A session of its own, so a process whose parent has ended is still known by its session.
    popen = {"start_new_session": True}

    def processes(self):
        found = []
        for entry in os.listdir("/proc"):
            if entry.isdigit():
                try:
                    one = parse_proc_stat(Path("/proc", entry, "stat").read_text(errors="replace"))
                except OSError:
                    continue
                if one:
                    found.append(one[0])
        return found

    def cpu(self, pid):
        try:
            one = parse_proc_stat(Path(f"/proc/{pid}/stat").read_text(errors="replace"))
        except OSError:
            return None
        return one[1] / os.sysconf("SC_CLK_TCK") if one else None

    def memory(self, pids):
        read = {}
        for pid in pids:
            try:
                read[pid] = parse_smaps_rollup(Path(f"/proc/{pid}/smaps_rollup").read_text())
            except OSError:
                read[pid] = {}
        return read

    def modules(self, pid):
        try:
            return parse_maps(Path(f"/proc/{pid}/maps").read_text(errors="replace"))
        except OSError:
            return None

    def windows(self, pids):
        if not run_text("xdotool", "getdisplaygeometry"):
            return None
        ids = []
        for pid in pids:
            ids += run_text("xdotool", "search", "--onlyvisible", "--pid", str(pid)).split()
        # A library need not say which process a window is of; every program here has this title.
        ids = ids or run_text("xdotool", "search", "--onlyvisible", "--name", "^compare-").split()
        found = []
        for one in dict.fromkeys(ids):
            shape = dict(re.findall(r"^(\w+)=(-?\d+)$", run_text("xdotool", "getwindowgeometry", "--shell", one), re.M))
            if {"X", "Y", "WIDTH", "HEIGHT"} <= set(shape):
                found.append(Window(int(one), *(int(shape[key]) for key in ("X", "Y", "WIDTH", "HEIGHT"))))
        return found

    def activate(self, pid, window):
        run_text("xdotool", "windowactivate", "--sync", str(window.id), timeout=5)

    def is_active(self, pids, windows):
        active = run_text("xdotool", "getactivewindow").strip()
        return active.isdigit() and int(active) in [one.id for one in windows]

    def drop_file_cache(self):
        return sudo_drops_cache("sh", "-c", "sync; echo 3 > /proc/sys/vm/drop_caches")

    def machine(self):
        release = Path("/etc/os-release")
        name = re.search(r'^PRETTY_NAME="?([^"\n]*)', release.read_text(), re.M) if release.exists() else None
        cpu = re.search(r"^model name\s*:\s*(.*)$", Path("/proc/cpuinfo").read_text(), re.M)
        memory = re.search(r"^MemTotal:\s*(\d+) kB", Path("/proc/meminfo").read_text(), re.M)
        cards = re.findall(r"OpenGL renderer string:\s*(.*)", run_text("glxinfo", "-B"))
        cards += re.findall(r"deviceName\s*=\s*(.*)", run_text("vulkaninfo", "--summary"))
        dpi = re.search(r"^Xft\.dpi:\s*([\d.]+)", run_text("xrdb", "-query"), re.M)
        return {
            "os": f"{name.group(1) if name else 'Linux'}, kernel {platform.release()}",
            "cpu": cpu.group(1) if cpu else None,
            "ram_kb": int(memory.group(1)) if memory else None,
            "graphics": list(dict.fromkeys(card.strip() for card in cards)),
            "refresh_hz": parse_xrandr(run_text("xrandr", "--current")),
            "scale": float(dpi.group(1)) / 96 if dpi else None,
        }


def parse_proc_stat(text):
    """(the process, its clock ticks) from /proc/<pid>/stat, or None for one that has ended."""
    # The name is in brackets and may hold spaces and brackets itself.
    head, _, tail = text.rpartition(")")
    pid, _, name = head.partition(" (")
    fields = tail.split()
    if len(fields) < 20 or fields[0] in "ZX":
        return None
    one = Process(int(pid), int(fields[1]), int(fields[19]), name, owner=int(fields[3]))
    return one, int(fields[11]) + int(fields[12])


def parse_smaps_rollup(text):
    kb = {key: int(value) for key, value in re.findall(r"^(\w+):\s+(\d+) kB$", text, re.M)}
    read = {}
    if "Pss" in kb:
        read["pss_kb"] = kb["Pss"]
    if "Rss" in kb:
        read["rss_kb"] = kb["Rss"]
    if "Private_Clean" in kb and "Private_Dirty" in kb:
        read["private_kb"] = kb["Private_Clean"] + kb["Private_Dirty"]
    return read


def parse_xrandr(text):
    """The refresh rate in use. A display that is not one (Xvfb) says 0.00, which is unread."""
    rate = re.search(r"([\d.]+)\s?\*", text)
    return (float(rate.group(1)) or None) if rate else None


class Mac(Unix):
    values = (("footprint_kb", "Footprint"), ("resident_kb", "Resident"))
    becomes = True

    def __init__(self):
        self.lib = ctypes.CDLL("/usr/lib/libSystem.dylib", use_errno=True)
        base = (ctypes.c_uint32 * 2)()
        self.lib.mach_timebase_info(base)
        self.tick = base[0] / base[1] / 1e9

        frameworks = "/System/Library/Frameworks/{0}.framework/{0}"
        self.cf = ctypes.CDLL(frameworks.format("CoreFoundation"))
        self.cg = ctypes.CDLL(frameworks.format("CoreGraphics"))
        pointer = ctypes.c_void_p
        for function, result, arguments in (
            (self.cf.CFArrayGetCount, ctypes.c_long, (pointer,)),
            (self.cf.CFArrayGetValueAtIndex, pointer, (pointer, ctypes.c_long)),
            (self.cf.CFDictionaryGetValue, pointer, (pointer, pointer)),
            (self.cf.CFNumberGetValue, ctypes.c_bool, (pointer, ctypes.c_long, pointer)),
            (self.cf.CFRelease, None, (pointer,)),
            (self.cg.CGWindowListCopyWindowInfo, pointer, (ctypes.c_uint32, ctypes.c_uint32)),
            (self.cg.CGRectMakeWithDictionaryRepresentation, ctypes.c_bool, (pointer, pointer)),
            (self.cg.CGDisplayCopyDisplayMode, pointer, (ctypes.c_uint32,)),
            (self.cg.CGDisplayModeGetRefreshRate, ctypes.c_double, (pointer,)),
            (self.cg.CGDisplayModeGetPixelWidth, ctypes.c_size_t, (pointer,)),
            (self.cg.CGDisplayModeGetWidth, ctypes.c_size_t, (pointer,)),
        ):
            function.restype, function.argtypes = result, arguments

    def command(self, argv):
        # WebKit's processes are started by the system and not by the program, so what ties them
        # to it is the process the system holds responsible. For a program started from a
        # terminal or a runner that is the terminal. `become` starts the program as the system
        # starts an application: responsible for itself.
        return [sys.executable, "-I", os.path.abspath(__file__), "--become", *argv]

    def processes(self):
        pids = (ctypes.c_int * (self.lib.proc_listallpids(None, 0) + 64))()
        count = self.lib.proc_listallpids(pids, ctypes.sizeof(pids))
        found = []
        info = ctypes.create_string_buffer(136)  # struct proc_bsdinfo
        for pid in pids[:count]:
            if self.lib.proc_pidinfo(pid, 3, ctypes.c_uint64(0), info, 136) != 136:
                continue
            status, _, _, parent = struct.unpack_from("<4I", info, 4)
            if status == 5:  # ended, and not yet collected
                continue
            seconds, micros = struct.unpack_from("<2Q", info, 120)
            name = info.raw[64:96].split(b"\0")[0] or info.raw[48:64].split(b"\0")[0]
            found.append(Process(
                pid, parent, seconds * 1_000_000 + micros, name.decode(errors="replace"),
                owner=self.lib.responsibility_get_pid_responsible_for_pid(pid),
            ))
        return found

    def _usage(self, pid):
        usage = ctypes.create_string_buffer(512)  # struct rusage_info_v4, with room to spare
        if self.lib.proc_pid_rusage(pid, 4, usage) != 0:
            return None
        return struct.unpack_from("<8Q", usage, 16)

    def cpu(self, pid):
        usage = self._usage(pid)
        return None if usage is None else (usage[0] + usage[1]) * self.tick

    def memory(self, pids):
        read = {}
        for pid in pids:
            usage = self._usage(pid)
            read[pid] = {} if usage is None else {
                "footprint_kb": round(usage[7] / 1024), "resident_kb": round(usage[6] / 1024),
            }
        return read

    def modules(self, pid):
        return None  # the system's frameworks are one shared file, which names none of them

    def windows(self, pids):
        def value(one, key):
            return self.cf.CFDictionaryGetValue(one, ctypes.c_void_p.in_dll(self.cg, key))

        def number(one, key):
            read = ctypes.c_int64()
            self.cf.CFNumberGetValue(value(one, key), 4, ctypes.byref(read))
            return read.value

        listed = self.cg.CGWindowListCopyWindowInfo(1 | 16, 0)  # on screen, without the desktop
        if not listed:
            return None
        found = []
        for index in range(self.cf.CFArrayGetCount(listed)):
            one = self.cf.CFArrayGetValueAtIndex(listed, index)
            if number(one, "kCGWindowOwnerPID") in pids and number(one, "kCGWindowLayer") == 0:
                shape = (ctypes.c_double * 4)()
                self.cg.CGRectMakeWithDictionaryRepresentation(value(one, "kCGWindowBounds"), shape)
                found.append(Window(number(one, "kCGWindowNumber"), *map(int, shape)))
        self.cf.CFRelease(listed)
        return found

    def activate(self, pid, window):
        objc = ctypes.CDLL("/usr/lib/libobjc.dylib")
        ctypes.CDLL("/System/Library/Frameworks/AppKit.framework/AppKit")
        pointer = ctypes.c_void_p
        objc.objc_getClass.restype = objc.sel_registerName.restype = pointer
        send = lambda result, *kinds: ctypes.CFUNCTYPE(result, pointer, pointer, *kinds)(("objc_msgSend", objc))
        selector = lambda name: pointer(objc.sel_registerName(name))
        application = send(pointer, ctypes.c_int)(
            pointer(objc.objc_getClass(b"NSRunningApplication")),
            selector(b"runningApplicationWithProcessIdentifier:"), pid)
        if application:
            # All its windows, over whatever else is active.
            send(ctypes.c_bool, ctypes.c_ulong)(application, selector(b"activateWithOptions:"), 3)

    def is_active(self, pids, windows):
        front = run_text("lsappinfo", "front").strip()
        pid = re.search(r'"pid"\s*=\s*(\d+)', run_text("lsappinfo", "info", "-only", "pid", front)) if front else None
        return bool(pid) and int(pid.group(1)) in pids

    def drop_file_cache(self):
        return sudo_drops_cache("purge")

    def machine(self):
        try:
            displays = json.loads(run_text("system_profiler", "SPDisplaysDataType", "-json"))
            cards = [card.get("sppci_model") or card.get("_name") for card in displays["SPDisplaysDataType"]]
        except (ValueError, KeyError):
            cards = []
        mode = self.cg.CGDisplayCopyDisplayMode(self.cg.CGMainDisplayID())
        width = self.cg.CGDisplayModeGetWidth(mode) if mode else 0
        memory = run_text("sysctl", "-n", "hw.memsize").strip()
        return {
            "os": f"macOS {platform.mac_ver()[0]}",
            "cpu": run_text("sysctl", "-n", "machdep.cpu.brand_string").strip() or None,
            "ram_kb": int(memory) // 1024 if memory else None,
            "graphics": [card for card in cards if card],
            "refresh_hz": (self.cg.CGDisplayModeGetRefreshRate(mode) or None) if mode else None,
            "scale": self.cg.CGDisplayModeGetPixelWidth(mode) / width if width else None,
        }


def become(argv):
    """macOS: turns this process into the program, responsible for itself."""
    lib = ctypes.CDLL("/usr/lib/libSystem.dylib")
    attributes = ctypes.c_void_p()
    lib.posix_spawnattr_init(ctypes.byref(attributes))
    lib.posix_spawnattr_setflags(ctypes.byref(attributes), ctypes.c_short(0x40))  # SETEXEC
    if lib.responsibility_spawnattrs_setdisclaim(ctypes.byref(attributes), 1):
        sys.exit("the program could not be made responsible for itself")
    arguments = [os.fsencode(one) for one in argv]
    environment = [key + b"=" + value for key, value in os.environb.items()]
    # Python's own start is not the program's.
    print(f"mark spawned {time.time_ns()}", flush=True)
    error = lib.posix_spawn(
        None, arguments[0], None, ctypes.byref(attributes),
        (ctypes.c_char_p * (len(arguments) + 1))(*arguments, None),
        (ctypes.c_char_p * (len(environment) + 1))(*environment, None),
    )
    sys.exit(f"{argv[0]} could not be started: {os.strerror(error)}")


# The six values are the ones renderer/desktop/scripts/measure-memory.ps1 reports, read from the
# same two counter classes, so one name has one meaning. That script itself cannot be used: it
# starts the program and counts from the start, and here the time runs from the first frame or the
# end of a scroll. ctypes would read other counters.
WINDOWS_MEMORY = r"""
$ErrorActionPreference = 'Stop'; $ProgressPreference = 'SilentlyContinue'
foreach ($row in @(Get-CimInstance -ClassName Win32_PerfRawData_PerfProc_Process)) {
    if ($row.Name -ne '_Total') {
        'process {0} {1} {2} {3}' -f [uint64]$row.IDProcess, [uint64]$row.WorkingSet, [uint64]$row.WorkingSetPrivate, [uint64]$row.PrivateBytes
    }
}
try {
    foreach ($row in @(Get-CimInstance -ClassName Win32_PerfRawData_GPUPerformanceCounters_GPUProcessMemory)) {
        if ($row.Name -match '^pid_(\d+)_') {
            'gpu {0} {1} {2}' -f $Matches[1], [uint64]$row.DedicatedUsage, [uint64]$row.SharedUsage
        }
    }
} catch { }
"""
WINDOWS_MACHINE = r"""
$ErrorActionPreference = 'SilentlyContinue'; $ProgressPreference = 'SilentlyContinue'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$system = Get-CimInstance Win32_OperatingSystem
'os ' + $system.Caption + ' ' + $system.Version
'cpu ' + @(Get-CimInstance Win32_Processor)[0].Name
'ram ' + [uint64](Get-CimInstance Win32_ComputerSystem).TotalPhysicalMemory
foreach ($card in @(Get-CimInstance Win32_VideoController)) { 'graphics ' + $card.Name }
"""


def parse_windows_memory(text, pids):
    """Each process's six values in kB, left out where the system did not give them."""
    read = {pid: {} for pid in pids}
    gpu = {}
    for line in text.splitlines():
        kind, *numbers = line.split() or [""]
        if kind not in ("process", "gpu"):
            continue
        numbers = [int(number) for number in numbers]
        if kind == "gpu":
            dedicated, shared = gpu.get(numbers[0], (0, 0))
            gpu[numbers[0]] = dedicated + numbers[1], shared + numbers[2]
        elif numbers[0] in read:
            whole, own, promised = (round(number / 1024) for number in numbers[1:])
            read[numbers[0]].update(
                working_set_kb=whole, private_working_set_kb=own,
                private_bytes_kb=promised, shared_kb=whole - own,
            )
    # A process with no row uses no graphics memory, where graphics memory is counted at all.
    if gpu:
        for pid in pids:
            dedicated, shared = gpu.get(pid, (0, 0))
            read[pid].update(
                gpu_dedicated_kb=round(dedicated / 1024), gpu_shared_kb=round(shared / 1024)
            )
    return read


class Windows:
    values = (
        ("working_set_kb", "Working set"),
        ("private_working_set_kb", "Private working set"),
        ("private_bytes_kb", "Private bytes"),
        ("shared_kb", "Shared"),
        ("gpu_dedicated_kb", "GPU dedicated"),
        ("gpu_shared_kb", "GPU shared"),
    )
    popen = {}
    becomes = False

    def __init__(self):
        from ctypes import wintypes

        handle, dword, pointer, boolean = wintypes.HANDLE, wintypes.DWORD, ctypes.c_void_p, wintypes.BOOL

        class Entry(ctypes.Structure):  # PROCESSENTRY32W
            _fields_ = [
                ("size", dword), ("usage", dword), ("pid", dword), ("heap", ctypes.c_size_t),
                ("module", dword), ("threads", dword), ("parent", dword),
                ("priority", ctypes.c_long), ("flags", dword), ("name", ctypes.c_wchar * 260),
            ]

        class Input(ctypes.Structure):  # INPUT, with the MOUSEINPUT of its union, its longest
            class Mouse(ctypes.Structure):
                _fields_ = [
                    ("dx", ctypes.c_long), ("dy", ctypes.c_long), ("data", ctypes.c_int32),
                    ("flags", dword), ("time", dword), ("extra", ctypes.c_size_t),
                ]

            _fields_ = [("type", dword), ("mouse", Mouse)]

        self.Entry, self.Input = Entry, Input
        self.Point, self.Rect = wintypes.POINT, wintypes.RECT
        self.Visit = ctypes.WINFUNCTYPE(boolean, handle, wintypes.LPARAM)
        self.kernel = ctypes.WinDLL("kernel32", use_last_error=True)
        self.user = ctypes.WinDLL("user32", use_last_error=True)
        for library, name, result, arguments in (
            (self.kernel, "CreateToolhelp32Snapshot", handle, (dword, dword)),
            (self.kernel, "Process32FirstW", boolean, (handle, pointer)),
            (self.kernel, "Process32NextW", boolean, (handle, pointer)),
            (self.kernel, "OpenProcess", handle, (dword, boolean, dword)),
            (self.kernel, "CloseHandle", boolean, (handle,)),
            (self.kernel, "GetProcessTimes", boolean, (handle, pointer, pointer, pointer, pointer)),
            (self.kernel, "GetExitCodeProcess", boolean, (handle, pointer)),
            (self.kernel, "K32EnumProcessModulesEx", boolean, (handle, pointer, dword, pointer, dword)),
            (self.kernel, "K32GetModuleBaseNameW", dword, (handle, pointer, pointer, dword)),
            (self.kernel, "TerminateProcess", boolean, (handle, wintypes.UINT)),
            (self.kernel, "GetSystemTimePreciseAsFileTime", None, (pointer,)),
            (self.kernel, "QueryPerformanceCounter", boolean, (pointer,)),
            (self.kernel, "QueryPerformanceFrequency", boolean, (pointer,)),
            (self.user, "EnumWindows", boolean, (self.Visit, wintypes.LPARAM)),
            (self.user, "GetWindowThreadProcessId", dword, (handle, pointer)),
            (self.user, "IsWindowVisible", boolean, (handle,)),
            (self.user, "IsIconic", boolean, (handle,)),
            (self.user, "GetWindowRect", boolean, (handle, pointer)),
            (self.user, "PostMessageW", boolean, (handle, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM)),
            (self.user, "GetForegroundWindow", handle, ()),
            (self.user, "SetForegroundWindow", boolean, (handle,)),
            (self.user, "keybd_event", None, (ctypes.c_ubyte, ctypes.c_ubyte, dword, ctypes.c_size_t)),
            (self.user, "SetCursorPos", boolean, (ctypes.c_int, ctypes.c_int)),
            (self.user, "WindowFromPoint", handle, (wintypes.POINT,)),
            (self.user, "GetAncestor", handle, (handle, wintypes.UINT)),
            (self.user, "SendInput", wintypes.UINT, (wintypes.UINT, pointer, ctypes.c_int)),
            (self.user, "EnumDisplaySettingsW", boolean, (pointer, dword, pointer)),
            (self.user, "GetDpiForSystem", wintypes.UINT, ()),
            (self.user, "SetProcessDpiAwarenessContext", boolean, (handle,)),
        ):
            function = getattr(library, name)
            function.restype, function.argtypes = result, arguments
        # Or Windows answers this process with a scale of 1 and places that are not the screen's.
        self.user.SetProcessDpiAwarenessContext(handle(-4))

    def now(self):
        # Python's own clock here moves in steps of 16 ms; the programs' marks do not.
        ticks = ctypes.c_uint64()
        self.kernel.GetSystemTimePreciseAsFileTime(ctypes.byref(ticks))
        return (ticks.value - 116_444_736_000_000_000) * 100

    def command(self, argv):
        return argv

    def _times(self, pid):
        """(when it was started, the time it has used in 100 ns), or None."""
        handle = self.kernel.OpenProcess(0x1000, False, pid)  # query limited information
        if not handle:
            return None
        try:
            code = ctypes.c_uint32()
            # 259 is "still running": one that has ended stays known while a handle is open.
            if self.kernel.GetExitCodeProcess(handle, ctypes.byref(code)) and code.value != 259:
                return None
            times = [ctypes.c_uint64() for _ in range(4)]
            if not self.kernel.GetProcessTimes(handle, *(ctypes.byref(one) for one in times)):
                return None
            return times[0].value, times[2].value + times[3].value
        finally:
            self.kernel.CloseHandle(handle)

    def processes(self):
        snapshot = self.kernel.CreateToolhelp32Snapshot(2, 0)
        if snapshot in (None, ctypes.c_void_p(-1).value):
            raise OSError("the processes could not be listed")
        found = []
        try:
            entry = self.Entry()
            entry.size = ctypes.sizeof(entry)
            more = self.kernel.Process32FirstW(snapshot, ctypes.byref(entry))
            while more:
                times = self._times(entry.pid) if entry.pid else None
                if times:
                    found.append(Process(entry.pid, entry.parent, times[0], entry.name))
                more = self.kernel.Process32NextW(snapshot, ctypes.byref(entry))
        finally:
            self.kernel.CloseHandle(snapshot)
        return found

    def cpu(self, pid):
        times = self._times(pid)
        return None if times is None else times[1] / 1e7

    @staticmethod
    def _powershell(script):
        encoded = base64.b64encode(script.encode("utf-16-le")).decode()
        return run_text("powershell", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded, timeout=120)

    def memory(self, pids):
        return parse_windows_memory(self._powershell(WINDOWS_MEMORY), pids)

    def modules(self, pid):
        handle = self.kernel.OpenProcess(0x0410, False, pid)  # query information and read
        if not handle:
            return None
        try:
            held, needed = (ctypes.c_void_p * 2048)(), ctypes.c_uint32()
            if not self.kernel.K32EnumProcessModulesEx(
                    handle, held, ctypes.sizeof(held), ctypes.byref(needed), 3):
                return None
            names, name = set(), ctypes.create_unicode_buffer(260)
            for module in held[:needed.value // ctypes.sizeof(ctypes.c_void_p)]:
                if self.kernel.K32GetModuleBaseNameW(handle, module, name, 260):
                    names.add(name.value)
            return names
        finally:
            self.kernel.CloseHandle(handle)

    def _pid_of(self, window):
        pid = ctypes.c_uint32()
        self.user.GetWindowThreadProcessId(window, ctypes.byref(pid))
        return pid.value

    def windows(self, pids):
        found = []

        def visit(window, _):
            if self._pid_of(window) in pids and self.user.IsWindowVisible(window) and not self.user.IsIconic(window):
                place = self.Rect()
                self.user.GetWindowRect(window, ctypes.byref(place))
                found.append(Window(window, place.left, place.top, place.right - place.left, place.bottom - place.top))
            return True

        self.user.EnumWindows(self.Visit(visit), 0)
        return found

    def ask_to_close(self, pid):
        for window in self.windows({pid}):
            self.user.PostMessageW(window.id, 0x0010, 0, 0)  # WM_CLOSE

    def kill(self, pid):
        handle = self.kernel.OpenProcess(1, False, pid)  # terminate
        if handle:
            self.kernel.TerminateProcess(handle, 1)
            self.kernel.CloseHandle(handle)

    def activate(self, pid, window):
        # Windows lets only the process that had the last input choose the active window. This Alt
        # goes to the window that is active now, which is not the one being measured.
        self.user.keybd_event(0x12, 0, 0, 0)
        self.user.keybd_event(0x12, 0, 2, 0)
        self.user.SetForegroundWindow(window.id)

    def is_active(self, pids, windows):
        front = self.user.GetForegroundWindow()
        return bool(front) and self._pid_of(front) in pids

    def point_at(self, window):
        """Puts the pointer over the middle of the window. False when another one is over it."""
        x, y = window.x + window.width // 2, window.y + window.height // 2
        self.user.SetCursorPos(x - 8, y)  # a move, for a library that looks at moves only
        self.user.SetCursorPos(x, y)
        under = self.user.WindowFromPoint(self.Point(x, y))
        return bool(under) and self.user.GetAncestor(under, 2) == window.id

    def turn_wheel(self, delta):
        one = self.Input(type=0)
        one.mouse.data, one.mouse.flags = delta, 0x0800
        return self.user.SendInput(1, ctypes.byref(one), ctypes.sizeof(one)) == 1

    def ticks(self):
        """The counter PresentMon writes its times in, and how many of its ticks make a second."""
        now, second = ctypes.c_int64(), ctypes.c_int64()
        self.kernel.QueryPerformanceCounter(ctypes.byref(now))
        self.kernel.QueryPerformanceFrequency(ctypes.byref(second))
        return now.value, second.value

    def drop_file_cache(self):
        return "not cold: Windows documents no way to empty the file cache"

    def machine(self):
        said = {}
        for line in self._powershell(WINDOWS_MACHINE).splitlines():
            key, _, value = line.partition(" ")
            if value.strip():
                said.setdefault(key, []).append(value.strip())
        mode = ctypes.create_string_buffer(220)  # DEVMODEW
        struct.pack_into("<H", mode, 68, 220)
        rate = 0
        if self.user.EnumDisplaySettingsW(None, 0xFFFFFFFF, mode):
            rate = struct.unpack_from("<I", mode, 184)[0]
        dpi = self.user.GetDpiForSystem()
        return {
            "os": said.get("os", [platform.platform()])[0],
            "cpu": said.get("cpu", [None])[0],
            "ram_kb": int(said["ram"][0]) // 1024 if "ram" in said else None,
            "graphics": said.get("graphics", []),
            # 0 and 1 stand for "the hardware's default", which says nothing.
            "refresh_hz": float(rate) if rate > 1 else None,
            "scale": dpi / 96 if dpi else None,
        }


def this_system():
    return {"win32": Windows, "darwin": Mac}.get(sys.platform, Linux)()


SOFTWARE = re.compile(
    r"llvmpipe|lavapipe|softpipe|swrast|swiftshader|software|\bwarp\b|basic (render|display)|"
    r"hyper-v|paravirtual|virtio|virgl|vmware|svga3d|virtualbox|\bqxl\b|remote display|citrix",
    re.I,
)


def software_adapter(names):
    """Whether pictures are drawn without a graphics card of the computer's own. None: unread."""
    return any(SOFTWARE.search(name) for name in names) if names else None


# ---------------------------------------------------------------------------------------------
# One program, from its start to its end.


class Family:
    """Every process of a program that has been seen, and the processor time each has used."""

    def __init__(self, system, root):
        self.system, self.root = system, root
        self.known = {}  # pid -> Process
        self.used = {}  # (pid, started) -> seconds, kept after it has ended. None: unread

    def look(self):
        """Finds the processes that have been started since, and returns the ones running."""
        running = {one.pid: one for one in self.system.processes()}
        if not self.known and self.root in running:
            self.known[self.root] = running[self.root]
        root = self.known.get(self.root)
        found = root is not None
        while found:
            found = False
            for one in running.values():
                before = self.known.get(one.pid)
                if before is not None and before.started == one.started:
                    continue
                parent = self.known.get(one.parent)
                mine = parent is not None and one.started >= parent.started
                mine = mine or (one.owner == self.root and one.started >= root.started)
                if mine and one.pid != self.root:
                    self.known[one.pid] = one
                    found = True
        alive = [one for one in running.values()
                 if one.pid in self.known and self.known[one.pid].started == one.started]
        for one in alive:
            seconds = self.system.cpu(one.pid)
            key = one.pid, one.started
            if seconds is not None or key not in self.used:
                self.used[key] = seconds
        return alive


def cpu_percent(before, after, seconds):
    """Percent of one core between two looks at `Family.used`, or None where one is unread."""
    if not after or None in after.values() or None in before.values() or seconds <= 0:
        return None
    return 100 * sum(used - before.get(key, 0) for key, used in after.items()) / seconds


class Program:
    def __init__(self, system, path, arguments, log, waits, environment=None):
        self.system, self.waits, self.log = system, waits, log
        self.marks = {}
        self.frames = None
        self.first_frame_at = self.window_at = None
        self.zero = None  # what the seconds of a reading are counted from
        self.windows = []
        self.watched = self.lost = None
        self.changed = threading.Condition()
        log.parent.mkdir(parents=True, exist_ok=True)
        self.errors = open(f"{log}.err.log", "wb")
        # The recommended row is the recommended one, whatever the caller has set.
        chosen = {key for variant in VARIANTS for key in variant.environment}
        environment = {key: value for key, value in os.environ.items() if key not in chosen} | (environment or {})
        spawned = system.now()
        try:
            self.process = subprocess.Popen(
                system.command([str(path), *arguments]), stdin=subprocess.DEVNULL,
                stdout=subprocess.PIPE, stderr=self.errors, cwd=Path(path).parent, env=environment, **system.popen,
            )
        except OSError as error:
            self.errors.close()
            raise Failed(f"could not be started: {error}") from error
        if not system.becomes:  # else the one that becomes the program says when
            self.marks["spawned"] = spawned
        self.family = Family(system, self.process.pid)
        self.reader = threading.Thread(target=self._read, daemon=True)
        self.reader.start()

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.close()

    def _read(self):
        with open(f"{self.log}.out.log", "wb") as kept:
            for raw in self.process.stdout:
                kept.write(raw)
                line = raw.decode(errors="replace").split()
                with self.changed:
                    if len(line) == 3 and line[0] == "mark" and line[2].isdigit():
                        self.marks.setdefault(line[1], int(line[2]))
                        if line[1] == "first-frame":
                            self.first_frame_at = time.monotonic()
                    elif line[:1] == ["frames"]:
                        self.frames = [int(one) for one in line[1:] if one.isdigit()]
                    self.changed.notify_all()

    def look(self):
        """Its processes, its windows, and whether it is still the active one while that counts."""
        if "spawned" not in self.marks:
            return
        pids = {one.pid for one in self.family.look()}
        if self.window_at is None or self.watched:
            self.windows = [one for one in self.system.windows(pids) or [] if one.is_one()]
            if self.windows and self.window_at is None:
                self.window_at = time.monotonic()
        if self.watched and not self.lost and not self.system.is_active(pids, self.windows):
            self.lost = "its window did not stay the active one"

    def wait(self, done, seconds, look=None):
        """Waits until `done()`. False when the time is up first, Failed when the program ends."""
        end = time.monotonic() + seconds
        while True:
            left = end - time.monotonic()
            with self.changed:
                if done():
                    return True
                if left > 0:
                    self.changed.wait(min(left, look or self.waits.look))
            code = self.process.poll()
            if code is not None:
                self.reader.join(1)  # what it printed last may still be on its way
                if done():
                    return True
                raise Failed(f"ended by itself with code {code}")
            self.look()
            if left <= 0:
                return done()

    def ready(self, patience):
        """ms from its start to its first frame, or None for a library that cannot report one.

        Such a program shows its window and says nothing for `patience` seconds; its time is then
        counted from the window."""
        def silent():
            return self.window_at is not None and time.monotonic() - self.window_at >= patience

        self.wait(lambda: "first-frame" in self.marks or silent(), self.waits.first_frame)
        if "first-frame" in self.marks:
            # A library without a display may draw into nothing and report it all the same.
            can_see = self.system.windows({self.process.pid}) is not None
            if can_see and not self.wait(lambda: self.window_at is not None, 10):
                raise Failed("reported a first frame and has no visible window")
            self.zero = self.first_frame_at
            return (self.marks["first-frame"] - self.marks["spawned"]) / 1e6
        if self.window_at is None:
            raise Failed(f"neither a first frame nor a visible window within {self.waits.first_frame:g} s")
        self.zero = self.window_at
        return None

    def rest_until(self, seconds):
        """Waits until `seconds` after the first frame, or after the window where there is none."""
        left = self.zero + seconds - time.monotonic()
        if left > 0:
            self.wait(lambda: False, left, look=min(2, max(self.waits.look, left / 20)))

    def come_to_front(self):
        """Makes its window the active one, and has every look from here on check that it stays."""
        pids = {one.pid for one in self.family.look()}
        end = time.monotonic() + 1.5
        while True:
            self.windows = [one for one in self.system.windows(pids) or [] if one.is_one()]
            if not self.windows:
                raise NotCounted("its window could not be found to make it the active one")
            if self.system.is_active(pids, self.windows):
                break
            if time.monotonic() > end:
                raise NotCounted("its window could not be made the active one")
            self.system.activate(self.process.pid, self.windows[0])
            time.sleep(0.1)
        if "scroll-start" in self.marks:
            raise NotCounted("its window became the active one only after the scroll had begun")
        self.watched = True

    def stayed_in_front(self):
        self.look()
        self.watched = None
        if self.lost:
            raise NotCounted(self.lost)

    def read_memory(self):
        at = time.monotonic() - self.zero
        alive = self.family.look()
        read = self.system.memory([one.pid for one in alive])
        if self.process.poll() is not None:
            raise Failed(f"ended by itself with code {self.process.returncode}")
        keys = [key for key, _ in self.system.values]
        processes = [
            {"pid": one.pid, "name": one.name, **{key: read[one.pid].get(key) for key in keys}}
            for one in sorted(alive, key=lambda one: one.pid)
        ]
        return {
            "at_s": round(at, 1),
            "from": "first frame" if self.first_frame_at == self.zero else "window",
            "values": {key: add_up([one[key] for one in processes]) for key in keys},
            "processes": processes,
            **self.drawn_with([one.pid for one in alive]),
        }

    def drawn_with(self, pids):
        """The graphics libraries its processes have loaded, and how many could not be asked."""
        loaded = [self.system.modules(pid) for pid in pids]
        asked = [names for names in loaded if names is not None]
        return {
            "graphics": graphics_libraries(set().union(*asked)) if asked else None,
            "graphics_unread": len(loaded) - len(asked),
        }

    def cpu_over(self, seconds):
        self.family.look()
        before, start = dict(self.family.used), time.monotonic()
        self.wait(lambda: False, seconds, look=min(2, seconds / 5))
        self.family.look()
        return cpu_percent(before, self.family.used, time.monotonic() - start)

    def said(self):
        """The end of what it printed, for a cell that failed."""
        text = Path(f"{self.log}.err.log").read_text(encoding="utf-8", errors="replace").strip()
        return "\n".join(text.splitlines()[-40:])[-4000:]

    def close(self):
        """Asks it to close, then ends what is left of it, by process id and nothing else."""
        self.family.look()
        if self.process.poll() is None:
            self.system.ask_to_close(self.process.pid)
            try:
                self.process.wait(self.waits.close)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait()
        end = time.monotonic() + min(2, self.waits.close)
        while (left := self.family.look()) and time.monotonic() < end:
            time.sleep(0.05)
        for one in left:
            self.system.kill(one.pid)
        self.reader.join(2)
        self.errors.close()


# ---------------------------------------------------------------------------------------------
# A wheel turned over the window, and the pictures Windows showed meanwhile.

# 120 is one notch. A wheel that sends a notch at a time gives a library without an animation of
# its own only as many pictures as there are notches, which says nothing about the library. These
# are the small steps of a high resolution wheel: something new for every refresh up to 120 Hz, and
# 20 notches a second together.
WHEEL_STEP = 20
WHEEL_RATE = 120


def wheel_events(seconds):
    """(when in seconds, which way) for every event: down, and after half the time up."""
    count = round(seconds * WHEEL_RATE)
    return [(one / WHEEL_RATE, -WHEEL_STEP if one < count // 2 else WHEEL_STEP) for one in range(count)]


def presentmon_command(path, output, seconds):
    # Every process is recorded and the program's own picked afterwards: --process_id takes one,
    # and a webview presents from a process of its own.
    return [
        str(path), "--output_file", str(output), "--no_console_stats", "--qpc_time",
        "--session_name", "gui-comparison", "--stop_existing_session",
        "--timed", str(math.ceil(seconds)), "--terminate_after_timed",
    ]


def parse_presentmon(text, pids, second, start, end):
    """What the program showed between two ticks of the counter.

    Returns (ns from `start` of every picture shown, what PresentMon said of them), from the swap
    chain that showed the most, or (None, why not)."""
    rows_ = csv.DictReader(text.lstrip("\ufeff").splitlines())
    needed = ("ProcessID", "SwapChainAddress", "PresentRuntime", "PresentMode", "TimeInQPC", "MsUntilDisplayed")
    if missing := [name for name in needed if name not in (rows_.fieldnames or ())]:
        raise Failed(f"PresentMon's file has no {', '.join(missing)}")
    chains, presented = {}, 0
    for row in rows_:
        if int(row["ProcessID"]) not in pids:
            continue
        presented += 1
        if row["MsUntilDisplayed"] == "NA":  # presented and never shown
            continue
        shown = int(row["TimeInQPC"]) + float(row["MsUntilDisplayed"]) / 1000 * second
        if start <= shown <= end:
            chain = chains.setdefault((row["ProcessID"], row["SwapChainAddress"]), {"at": [], "how": set()})
            chain["at"].append(round((shown - start) * 1e9 / second))
            chain["how"].add(f"{row['PresentRuntime']}, {row['PresentMode']}")
    if not chains:
        why = f"{presented} presents and none reported as shown" if presented else "no present reported"
        return None, f"not readable: {why}"
    most = max(chains.values(), key=lambda chain: len(chain["at"]))
    return sorted(most["at"]), "; ".join(sorted(most["how"]))


# ---------------------------------------------------------------------------------------------
# What the readings come to.


def add_up(values):
    """The sum, or None where one is unread: leaving a process out is less than the truth."""
    return None if not values or None in values else sum(values)


def percentile(values, percent):
    """The nearest rank: a value that was measured, not one between two."""
    ordered = sorted(values)
    return ordered[max(0, math.ceil(len(ordered) * percent / 100) - 1)] if ordered else None


def frame_numbers(frames, scrolled_ns, refresh_hz):
    """What a scroll's pictures come to, in ms. `frames` are the times since it started, in ns."""
    between = [later - earlier for earlier, later in zip(frames, frames[1:])]
    # The waits before the first picture and after the last are no time between two pictures,
    # but a program that stood still in them missed refreshes all the same.
    last = frames[-1] if frames else 0
    gaps = [*frames[:1], *between, max(0, scrolled_ns - last)]
    numbers = {f"p{p}_ms": percentile(between, p) for p in (50, 95, 99)}
    numbers = {key: None if value is None else value / 1e6 for key, value in numbers.items()}
    numbers["worst_ms"] = max(gaps) / 1e6
    numbers["pictures"] = len(frames)
    numbers["dropped"] = None
    if refresh_hz:
        interval = 1e9 / refresh_hz
        numbers["dropped"] = sum(round(gap / interval) - 1 for gap in gaps if gap > 1.5 * interval)
    return numbers


def median(values):
    there = [value for value in values if value is not None]
    return statistics.median(there) if there else None


def largest(values):
    """(key, value) of the largest that was read."""
    there = [(value, key) for key, value in values.items() if value is not None]
    return (max(there)[1], max(there)[0]) if there else (None, None)


def files_of(paths):
    """Every file an application ships, with its size."""
    found = []
    for path in map(Path, paths):
        inside = sorted(one for one in path.rglob("*") if one.is_file()) if path.is_dir() else [path]
        for one in inside:
            name = one.relative_to(path.parent).as_posix() if path.is_dir() else one.name
            found.append({"name": name, "bytes": one.stat().st_size})
    return found


# ---------------------------------------------------------------------------------------------
# The runs. A cell holds its readings, and where it has none also `failed` (the program did not do
# its part) or `absent` (it did, and there is no number for it all the same).

NO_FIRST_FRAME = "not readable: the library reports no first frame here"


class Session:
    def __init__(self, system, programs, ships, waits, out, results, cold=False, presentmon=None):
        self.system, self.programs, self.ships = system, programs, ships
        self.waits, self.out, self.results = waits, out, results
        self.cold, self.presentmon = cold, presentmon
        self.variants = {one.row(): one for one in variants_of(programs)}
        self.failed = False

    def put(self, library, measure, screen, **cell):
        """One cell of the table. A failed one keeps what was read before it failed."""
        cell = {"library": library, "measure": measure, "screen": screen, **cell}
        cells = self.results["cells"]
        cells[:] = [one for one in cells
                    if (one["library"], one["measure"], one["screen"]) != (library, measure, screen)]
        cells.append(cell)
        if "failed" in cell:
            self.failed = True
            print(f"  FAILED {library} {measure} {screen}: {cell['failed']}", flush=True)
        self.save()  # a job that is stopped keeps what it has

    def save(self):
        text = json.dumps(self.results, ensure_ascii=False, indent=1)
        (self.out / "results.json").write_text(text, encoding="utf-8")
        (self.out / "table.md").write_text(table(self.results), encoding="utf-8")

    def run(self, library, arguments, name, steps, patience=None):
        """Starts a program, calls steps(program, ms to its first frame), ends it.

        Returns {}, or what its cell holds instead of a reading."""
        variant = self.variants.get(library)
        path = self.programs[variant.library if variant else library]
        if variant and variant.program:
            path = path.with_name(path.stem + variant.program + path.suffix)
        print(f"{library} {' '.join(arguments)} ({name})", flush=True)
        try:
            if not path.is_file():
                raise Failed("not built: there is no such file")
            label = re.sub(r"[^\w.-]+", "-", library)
            log = self.out / "logs" / f"{label}-{'-'.join(arguments).replace('--', '')}-{name}"
            with Program(self.system, path, arguments, log, self.waits,
                         variant.environment if variant else None) as program:
                try:
                    steps(program, program.ready(patience or self.waits.window_alone))
                    if variant and "falling back" in program.said():
                        raise Failed("the library did not take the setting")
                except Failed as failure:
                    return {"failed": str(failure), "printed": program.said()}
        except Failed as failure:
            return {"failed": str(failure), "printed": ""}
        except NotCounted as why:
            return {"absent": f"not counted: {why}"}
        return {}

    def in_turn(self, count):
        """Every library once in each round, each round beginning with another one, so that a
        computer that slows down or speeds up does so for all of them."""
        names = list(self.programs)
        for turn in range(count):
            first = turn % len(names)
            for library in names[first:] + names[:first]:
                yield turn, library

    def sizes(self):
        for library, path in self.programs.items():
            try:
                files = files_of(self.ships.get(library) or [path])
                self.put(library, "size", "files", files=files, bytes=sum(one["bytes"] for one in files))
            except OSError as error:
                self.put(library, "size", "files", failed=f"not built: {error.strerror}", printed="")

    def start(self, screens):
        """The first start after the build, then the warm ones, then the cold ones."""
        kinds, refused = ["warm"], "not cold: not asked for (--cold)"
        if self.cold:
            refused = self.system.drop_file_cache()
            kinds += [] if refused else ["cold"]
        self.results["cold"] = refused

        ended = {}  # a library that failed or reports no first frame is not asked ten times more

        def once(library, screen, name, took):
            def steps(_, ms_):
                if ms_ is None:
                    raise NotCounted(NO_FIRST_FRAME)
                took.append(ms_)

            # The whole wait: a slow first frame is not the same as none.
            return self.run(library, [screen], name, steps, patience=self.waits.first_frame)

        for _, library in self.in_turn(1):
            took = []
            ended[library, screens[0]] = why = once(library, screens[0], "first", took)
            self.put(library, "start", "first", ms=took, **why)
        for kind in kinds:
            for screen in screens:
                took = {library: [] for library in self.programs}
                for turn, library in self.in_turn(self.waits.starts):
                    if ended.get((library, screen)):
                        continue
                    if kind == "cold" and (why := self.system.drop_file_cache()):
                        ended[library, screen] = {"failed": why, "printed": ""}
                        continue
                    ended[library, screen] = once(library, screen, f"{kind}-{turn + 1}", took[library])
                for library in self.programs:
                    self.put(library, "start", f"{screen} {kind}", ms=took[library], **ended[library, screen])

    def wheel(self, screens):
        """The pictures the system showed, from outside, with the same wheel for every library."""
        if not isinstance(self.system, Windows):
            self.results["wheel"] = "not measured: PresentMon reads Windows only"
        elif self.presentmon is None:
            self.results["wheel"] = "not measured: no --presentmon was given"
        else:
            self.results["wheel"] = None
            self._scrolls(screens, "wheel", self._wheel_once)

    def _wheel_once(self, library, screen, turn, cell):
        waits = self.waits

        def steps(program, _):
            program.come_to_front()
            window = program.windows[0]
            seconds = waits.before_scroll + waits.scroll_for + 1
            output = self.out / "logs" / f"{library}-{screen}-presentmon-{turn + 1}.csv"
            output.unlink(missing_ok=True)
            with open(output.with_suffix(".log"), "wb") as log:
                monitor = subprocess.Popen(
                    presentmon_command(self.presentmon, output, seconds), stdin=subprocess.DEVNULL,
                    stdout=log, stderr=subprocess.STDOUT)
            try:
                program.rest_until(time.monotonic() - program.zero + waits.before_scroll)
                if not self.system.point_at(window):
                    raise NotCounted("another window was over the middle of its window")
                start, second = self.system.ticks()
                began = time.perf_counter()
                for at, delta in wheel_events(waits.scroll_for):
                    time.sleep(max(0, began + at - time.perf_counter()))
                    if not self.system.turn_wheel(delta):
                        raise NotCounted("the system refused the wheel's input")
                time.sleep(max(0, began + waits.scroll_for - time.perf_counter()))
                end, _ = self.system.ticks()
                program.stayed_in_front()
                pids = set(program.family.known)
                try:
                    code = monitor.wait(30)
                except subprocess.TimeoutExpired:
                    raise Failed("PresentMon did not end") from None
                if code or not output.exists():
                    raise Failed(f"PresentMon ended with code {code}, see {output.stem}.log")
            finally:
                if monitor.poll() is None:
                    monitor.kill()
                    monitor.wait()
            times, how = parse_presentmon(
                output.read_text(encoding="utf-8", errors="replace"), pids, second, start, end)
            if times is None:
                cell["absent"] = how
                return
            cell["how"] = how
            self._count(cell, times, round((end - start) * 1e9 / second))

        return self.run(library, [screen], f"wheel-{turn + 1}", steps)

    def scroll(self, screens):
        self._scrolls(screens, "frames", self._scroll_once)

    def _scroll_once(self, library, screen, turn, cell):
        waits = self.waits

        def steps(program, _):
            uncounted = None
            try:
                program.come_to_front()
            except NotCounted as why:
                uncounted = str(why)
            limit = waits.before_scroll + waits.scroll_for + waits.scroll_slack
            if not program.wait(lambda: "scroll-end" in program.marks, limit):
                raise Failed(f"the scroll did not end within {limit:g} s")
            ended = time.monotonic() - program.zero
            if uncounted is None:
                try:
                    program.stayed_in_front()
                except NotCounted as why:
                    uncounted = str(why)
            program.rest_until(ended + waits.after_scroll)
            cell["memory"].append(program.read_memory())
            if program.frames is None:
                cell["absent"] = "not readable: the library tells an application nothing about its pictures here"
            elif uncounted:
                cell["absent"] = f"not counted: {uncounted}"
            else:
                self._count(cell, program.frames, program.marks["scroll-end"] - program.marks["scroll-start"])

        return self.run(library, [screen, "--scroll"], f"{turn + 1}", steps)

    def _count(self, cell, frames, scrolled_ns):
        cell["frames_ns"].append(frames)
        cell["runs"].append(frame_numbers(frames, scrolled_ns, self.results["machine"]["refresh_hz"]))

    def _scrolls(self, screens, measure, once):
        for screen in screens:
            cells = {library: {"runs": [], "frames_ns": [], "memory": []} for library in self.programs}
            for turn, library in self.in_turn(self.waits.scrolls):
                if "failed" not in cells[library]:
                    cells[library].update(once(library, screen, turn, cells[library]))
            for library, cell in cells.items():
                memory = cell.pop("memory")
                self.put(library, measure, screen, **cell)
                if measure == "frames":
                    failure = {key: cell[key] for key in ("failed", "printed") if key in cell}
                    self.put_memory(library, f"{screen} after scroll", memory, failure)

    def rest(self, memory, cpu):
        """Memory and the processor at rest come from one run where both are asked for."""
        waits = self.waits
        for turn, screen in enumerate(one for one in SCREENS if one in memory or one in cpu):
            # The other ways to draw are measured with nothing else on the screen, and only there.
            names = [*self.programs, *(self.variants if screen == "blank" else ())]
            first = turn % len(names)
            for library in names[first:] + names[:first]:
                read, percent = {}, []

                def steps(program, _):
                    plan = [(at, "memory") for at in waits.memory_at] if screen in memory else []
                    plan += [(waits.cpu_from, "cpu")] if screen in cpu else []
                    for at, what in sorted(plan):
                        program.rest_until(at)
                        if what == "cpu":
                            percent.append(program.cpu_over(waits.cpu_for))
                        else:
                            read[at] = [program.read_memory()]

                failure = self.run(library, [screen], "rest", steps)
                if "failed" in failure and library in self.variants:
                    read, percent = {}, []  # what was read may be of the recommended setting
                if screen in memory:
                    for at in waits.memory_at:
                        self.put_memory(library, f"{screen} at {at:g} s", read.get(at, []), {} if at in read else failure)
                if screen in cpu:
                    self.put(library, "cpu", screen, percent=percent[0] if percent else None,
                             over_s=waits.cpu_for, **({} if percent else failure))

    def put_memory(self, library, screen, readings, failure):
        keys = [key for key, _ in self.system.values]
        values = {key: median([one["values"][key] for one in readings]) for key in keys}
        if not failure and largest(values)[0] is None:
            failure = {"failed": "no memory value could be read", "printed": ""}
        self.put(library, "memory", screen, values=values, readings=readings, **failure)


def estimate(selection, libraries, waits, cold, wheel, variants=0):
    """Seconds of measuring, from the waits; a start, a close and a look are taken as 4 s."""
    launch = 4
    each = beside = 0
    if "start" in selection:
        each += launch + len(selection["start"]) * waits.starts * launch * (2.5 if cold else 1)
    scroll = launch + waits.before_scroll + waits.scroll_for
    each += len(selection.get("scroll", ())) * waits.scrolls * (scroll + waits.after_scroll)
    if wheel:
        each += len(selection.get("wheel", ())) * waits.scrolls * (scroll + 2)
    for screen in SCREENS:
        ends = [max(waits.memory_at)] if screen in selection.get("memory", ()) else []
        ends += [waits.cpu_from + waits.cpu_for] if screen in selection.get("cpu", ()) else []
        rest = launch + max(ends) if ends else 0
        each += rest
        beside += rest if screen == "blank" else 0
    return each * libraries + beside * variants


# ---------------------------------------------------------------------------------------------
# The table.


def plain(text):
    """Text from outside that may stand in a cell."""
    return " ".join(str(text).replace("|", "/").replace("`", "'").replace("<", "(").replace(">", ")").split())


def mb(kb):
    return "unread" if kb is None else f"{kb / 1024:.1f}"


def ms(value):
    return "unread" if value is None else f"{value:.1f}"


def whole(value):
    return "unread" if value is None else f"{value:g}"


def rows(head, lines):
    return ["| " + " | ".join(head) + " |", "|" + "---|" * len(head),
            *("| " + " | ".join(line) + " |" for line in lines), ""]


FRAME_COLUMNS = (("p50_ms", "p50", ms), ("p95_ms", "p95", ms), ("p99_ms", "p99", ms),
                 ("worst_ms", "worst", ms), ("pictures", "pictures", whole), ("dropped", "missed refreshes", whole))


def judged(results):
    """Every number a place is given for: (what, unit, {library: value or None}). Less is better."""
    cells = {}
    for cell in results["cells"]:
        cells.setdefault((cell["measure"], cell["screen"]), {})[cell["library"]] = cell
    found = []
    groups = []
    for (measure, screen), there in cells.items():
        recommended = {library: cell for library, cell in there.items() if library not in results["variants"]}
        groups.append((measure, screen, "", recommended))
        if len(recommended) < len(there):
            # One recommended setting beside another, and then beside the best any setting gives.
            groups.append((measure, screen, ", any setting", there))
    for measure, screen, of, there in groups:
        def each(value, there=there):
            return {library: None if "failed" in cell or "absent" in cell else value(cell)
                    for library, cell in there.items()}

        if measure == "size":
            found.append(("Size", "MB", each(lambda cell: cell["bytes"] / 1024 / 1024)))
        elif measure == "start":
            found.append((f"Start, {screen}", "ms", each(lambda cell: median(cell["ms"]))))
        elif measure == "memory":
            found.append((f"Memory, {screen}{of}", "MB", each(lambda cell: largest(cell["values"])[1] / 1024)))
        elif measure == "cpu":
            found.append((f"CPU at rest, {screen}{of}", "% of a core", each(lambda cell: cell["percent"])))
        else:
            what = "Pictures shown" if measure == "wheel" else "Frames by the program"
            for key, name, show in FRAME_COLUMNS:
                if key != "pictures":  # fewer is not better
                    found.append((f"{what}, {screen}, {name}", "ms" if show is ms else "refreshes",
                                  each(lambda cell, key=key: median([run[key] for run in cell["runs"]]))))
    return found


def standing(results, ours=OURS):
    """Our place in each measure: the ones without a reading, then the ones we lose, then the rest."""
    places = []
    for what, unit, values in judged(results):
        read = {library: value for library, value in values.items() if value is not None}
        if ours not in values or not read:
            continue
        best = min(read, key=read.get)
        places.append({
            "what": what, "unit": unit, "of": len(read), "missing": sorted(set(values) - set(read)),
            "best": best, "best_value": read[best], "value": read.get(ours),
            "place": 1 + sum(value < read[ours] for value in read.values()) if ours in read else None,
        })

    def order(place):
        if place["place"] is None:
            return 0, 0
        times = place["value"] / place["best_value"] if place["best_value"] else math.inf
        return (1, -times) if place["place"] > 1 else (2, 0)

    return sorted(places, key=order)


def standing_rows(results):
    lines = []
    for place in standing(results):
        unit, value, best = place["unit"], place["value"], place["best_value"]
        digits = {"refreshes": 0, "% of a core": 2}.get(unit, 1)
        if value is None:
            ours, rank, far = "**no reading**", "none", ""
        else:
            ours, rank, far = f"{value:.{digits}f} {unit}", f"{place['place']} of {place['of']}", "the best"
            if place["place"] > 1:
                rank = f"**{rank}**"
                far = f"+{value - best:.{digits}f} {unit}" + (f", {value / best:.2f} times" if best else "")
        lines.append([place["what"], ours, rank, far, f"{place['best']}, {best:.{digits}f} {unit}",
                      ", ".join(place["missing"])])
    return rows(["Measure", OURS, "Place", "From the best", "The best", "No reading from"], lines)


def drawn(readings):
    """Which graphics libraries a program had loaded, as a cell."""
    last = readings[-1]
    if last["graphics"] is None:
        return "not readable here"
    said = ", ".join(plain(name) for name in last["graphics"]) or "none"
    if any(SOFTWARE_DRIVER.search(name) for name in last["graphics"]):
        said += " (**a software adapter is among them**)"
    if last["graphics_unread"]:
        said += f"; {last['graphics_unread']} processes unread"
    return said


CLAIM_MB = 10


def under_the_claim(there):
    """Which rows a number of about 10 MB is true of, and by which value."""
    by_value, by_largest = [], []
    for library, labelled in there.items():
        small = [f"{label} {value / 1024:.1f}" for label, value in labelled.items()
                 if value is not None and value <= CLAIM_MB * 1024]
        if small:
            by_value.append(f"{library} ({', '.join(small)})")
        read = [value for value in labelled.values() if value is not None]
        if read and max(read) <= CLAIM_MB * 1024:
            by_largest.append(library)
    return [f"At or under {CLAIM_MB} MB by its largest value: {', '.join(by_largest) or 'no row'}. "
            f"By a single value: {'; '.join(by_value) or 'no row'}. A single value leaves memory out.", ""]


def table(results):
    machine, waits = results["machine"], results["waits"]
    libraries = list(results["libraries"])
    variants = results["variants"]
    cells = {(one["measure"], one["screen"], one["library"]): one for one in results["cells"]}
    out = ["# compose-rust beside other Rust GUI libraries", ""]
    if results["quick"]:
        out += ["**quick, not for comparison**: the waits were cut short to try the script.", ""]
    if machine["software"] is not False:
        why = ("This computer draws without a graphics card of its own" if machine["software"]
               else "Which graphics adapter this computer has could not be read")
        out += [f"**{why}. These readings do not count as a target met.**", ""]
    rate = f"{machine['refresh_hz']:g} Hz" if machine["refresh_hz"] else "unread, so missed refreshes are too"
    out += [
        f"- System: {plain(machine['os'])}, {plain(machine['cpu'] or 'processor unread')}, "
        f"{mb(machine['ram_kb'])} MB of RAM",
        f"- Graphics: {plain(', '.join(machine['graphics']) or 'unread')}",
        f"- Display: refresh {rate}, scale {whole(machine['scale'])}",
        f"- Commit {plain(results['commit'] or 'unread')}, {plain(results['rustc'] or 'Rust version unread')}",
        "- " + ", ".join(f"{name} ({plain(version or 'version unread')})"
                         for name, version in results["libraries"].items()),
        "- Less is better everywhere. `unread` could not be read and is not 0. MB is 1024 kB.",
        "- What the numbers do not say is in README.md, and what each library was given in its SETTINGS.md.",
        "", f"## Where {OURS} stands", "",
    ]
    out += standing_rows(results) if OURS in libraries else [f"{OURS} was not measured.", ""]

    def line(measure, screen, library, show, width):
        cell = cells.get((measure, screen, library))
        if cell is None:
            said = "not measured"
        elif "failed" in cell:
            said = f"**failed**: {plain(cell['failed'])}"
        elif "absent" in cell:
            said = plain(cell["absent"])
        else:
            return show(cell)
        return [said] + [""] * (width - 1)

    def with_variants(measure, screens_):
        """Every library, and under it the other ways it was drawn, where this was measured."""
        found = []
        for library in libraries:
            found += [library, *(row for row, one in variants.items() if one["library"] == library
                                 and any((measure, screen, row) in cells for screen in screens_))]
        return found

    def screens(measure):
        return list(dict.fromkeys(one["screen"] for one in results["cells"] if one["measure"] == measure))

    def one_column_each(measure, show):
        there = screens(measure)
        return rows(["Library", *there], [
            [library, *(line(measure, screen, library, lambda cell: [show(cell)], 1)[0] for screen in there)]
            for library in with_variants(measure, there)])

    if there := screens("start"):
        def spread(cell):
            took = cell["ms"]
            return ms(median(took)) + (f" ({ms(min(took))} to {ms(max(took))})" if len(took) > 1 else "")

        out += ["## Start", "",
                f"Milliseconds from the start of the process to its first frame: the median of {waits['starts']} "
                "starts, with the lowest and highest. `first` is the one start right after the build.", ""]
        if results["cold"]:
            out += [f"{plain(results['cold'])}.", ""]
        out += one_column_each("start", spread)
        out += ["<details><summary>Every start, ms</summary>", ""]
        out += rows(["Library", *there], [
            [library, *(" ".join(ms(one) for one in cells.get(("start", screen, library), {}).get("ms", []))
                        for screen in there)] for library in libraries])
        out += ["</details>", ""]

    for screen in screens("memory"):
        def values(cell):
            key, most = largest(cell["values"])
            note = " (counted from its window: it reports no first frame)" if any(
                one["from"] == "window" for one in cell["readings"]) else ""
            return [*(mb(cell["values"][one]) for one in labels), f"**{mb(most)}**, {labels[key]}{note}",
                    "/".join(str(len(one["processes"])) for one in cell["readings"]), drawn(cell["readings"])]

        labels = results["memory_values"]
        there = with_variants("memory", [screen])
        out += [f"## Memory, {screen}", "",
                "MB, every process of the program added up. The largest value is the one judged.", ""]
        out += rows(["Library", *labels.values(), "Largest", "Processes", "Graphics libraries loaded"],
                    [[library, *line("memory", screen, library, values, len(labels) + 3)] for library in there])
        out += ["A library that is loaded is not always the one that drew.", ""]
        if machine["software"]:
            out += ["**There is no graphics card of its own here. A row that asks for one is drawn by a software "
                    "adapter (WARP on Windows, llvmpipe on Linux) inside the process, which adds to its private "
                    "memory, or by the library's own fallback: these rows do not say what the setting costs on a "
                    "computer with a card.**", ""]
        if screen.startswith("blank"):
            out += under_the_claim({
                row: {labels[key]: value for key, value in cells["memory", screen, row]["values"].items()}
                for row in there if (one := cells.get(("memory", screen, row))) and "failed" not in one})
            out += [f"- {row}: {plain(variants[row]['setting'])}." for row in there if row in variants]
            out += [f"- {library} drawn by the processor: {why}." for library, why in NO_PROCESSOR_SETTING.items()
                    if library in libraries and not (library == "tauri" and any(
                        one["library"] == "tauri" for one in variants.values()))]
            out += [""]

    def numbers(cell):
        return [show(median([run[key] for run in cell["runs"]])) for key, _, show in FRAME_COLUMNS]

    heads = [name.capitalize() if len(name) > 3 else name for _, name, _ in FRAME_COLUMNS]
    if results["wheel"]:
        out += ["## Pictures shown while a wheel turns", "", f"{plain(results['wheel'])}.", ""]
    for screen in screens("wheel"):
        out += [f"## Pictures shown while a wheel turns, {screen}", "",
                f"Milliseconds between two pictures the system showed, read by PresentMon, the median of "
                f"{waits['scrolls']} runs. Every library gets the same input: {WHEEL_RATE} wheel events a second of "
                f"{WHEEL_STEP}/120 of a notch for {waits['scroll_for']:g} s, down and then up. How far that moves "
                "a screen is each library's own choice, and no program reports it, so the distances are not "
                "known to be equal.", ""]
        out += rows(["Library", *heads, "Presented by"], [
            [library, *line("wheel", screen, library, lambda cell: [*numbers(cell), plain(cell["how"])], 7)]
            for library in libraries])
    for screen in screens("frames"):
        out += [f"## Frames by the program, {screen}", "",
                f"Milliseconds between two frames as the program counts them while it scrolls itself, the median of "
                f"{waits['scrolls']} runs. They are not taken at the same point: one taken before present does not "
                "show a picture that came late or never.", ""]
        out += rows(["Library", *heads, "Counted at"], [
            [library, *line("frames", screen, library, numbers, 6), POINTS.get(library, "not stated")]
            for library in libraries])

    if screens("cpu"):
        out += ["## CPU at rest", "", f"Percent of one core over {waits['cpu_for']:g} s, every process added up.", ""]
        out += one_column_each(
            "cpu", lambda cell: "unread" if cell["percent"] is None else f"{cell['percent']:.2f}")

    if screens("size"):
        def size(cell):
            return [f"{cell['bytes'] / 1024 / 1024:.1f}",
                    ", ".join(f"{plain(one['name'])} {one['bytes'] / 1024 / 1024:.1f}" for one in cell["files"])]

        out += ["## Size", "", "MB of the files an application ships.", ""]
        out += rows(["Library", "Together", "Files"],
                    [[library, *line("size", "files", library, size, 2)] for library in libraries])

    failures = [one for one in results["cells"] if "failed" in one]
    if failures:
        out += ["## What failed", ""]
        out += [f"- {one['library']}, {one['measure']}, {one['screen']}: {plain(one['failed'])}" for one in failures]
        out += [""]
        printed = {}
        for one in failures:
            if one.get("printed"):
                printed.setdefault((one["library"], one["printed"]), one)
        for (library, text), one in printed.items():
            out += [f"<details><summary>What {library} printed ({one['measure']}, {one['screen']})</summary>", "",
                    *("    " + part for part in text.splitlines()), "", "</details>", ""]
    return "\n".join(out).rstrip() + "\n"


# ---------------------------------------------------------------------------------------------


def select(only):
    """{measure: its screens} from --only, such as `start,memory:chat`."""
    if not only:
        return dict(MEASURES)
    chosen = {}
    for token in only.split(","):
        measure, _, screen = token.strip().partition(":")
        if measure not in MEASURES or (screen and screen not in MEASURES[measure]):
            raise ValueError(f"--only has no {token.strip()!r}; it takes {', '.join(MEASURES)}, "
                             "each alone or as measure:screen")
        wanted = {screen} if screen else set(MEASURES[measure])
        before = chosen.get(measure, ())
        chosen[measure] = tuple(one for one in MEASURES[measure] if one in wanted or one in before)
    return chosen


def library_version(library, folder):
    """The versions in the program's lock file, which are the ones it was built with."""
    try:
        text = (folder / library / "Cargo.lock").read_text(encoding="utf-8")
    except OSError:
        return None
    versions = dict(re.findall(r'^name = "([^"]+)"\r?\nversion = "([^"]+)"', text, re.M))
    found = [f"{crate} {versions[crate]}" for crate in CRATES.get(library, (library,)) if crate in versions]
    return ", ".join(found) or None


def pair(text):
    name, found, path = text.partition("=")
    if not found or not name or not path:
        raise argparse.ArgumentTypeError(f"{text!r} is not name=path")
    return name, Path(path).resolve()


def parser():
    found = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    found.add_argument("--program", type=pair, action="append", required=True, metavar="NAME=PATH",
                       help="a built program; one that is not there is a failed row, not a missing one")
    found.add_argument("--ships", type=pair, action="append", default=[], metavar="NAME=PATH",
                       help="a file or folder an application ships, once for each; without any, the program alone")
    found.add_argument("--out", type=Path, required=True)
    found.add_argument("--only", default="", metavar="LIST",
                       help="such as size,start,scroll:list,memory:chat,cpu:chat; everything without it")
    found.add_argument("--add", action="store_true",
                       help="keep what --out already has and add to it, for a run in several parts")
    found.add_argument("--cold", action="store_true",
                       help="also start with the system's file cache emptied (sudo; not on Windows)")
    found.add_argument("--presentmon", type=lambda text: Path(text).resolve(), metavar="PATH",
                       help="PresentMon 2.6.1's console program, for the pictures Windows shows")
    found.add_argument("--quick", action="store_true", help="short waits, to try the script")
    found.add_argument("--estimate", action="store_true", help="print how long it would take, and stop")
    return found


def main(argv=None):
    options = parser().parse_args(argv)
    try:
        selection = select(options.only)
    except ValueError as error:
        print(f"error: {error}", file=sys.stderr)
        return 2
    programs = dict(options.program)
    if stray := {name for name, _ in options.ships} - set(programs):
        print(f"error: --ships names {', '.join(sorted(stray))}, which is no --program", file=sys.stderr)
        return 2
    if options.presentmon and not options.estimate and not options.presentmon.is_file():
        print(f"error: there is no PresentMon at {options.presentmon}", file=sys.stderr)
        return 2
    waits = QUICK if options.quick else FULL
    wheel = options.presentmon is not None and sys.platform == "win32"
    variants = variants_of(programs)
    seconds = estimate(selection, len(programs), waits, options.cold, wheel, len(variants))
    print(f"{len(programs)} programs, {', '.join(selection)}: about {seconds / 60:.0f} min of measuring", flush=True)
    if options.estimate:
        return 0
    if sys.platform.startswith("linux") and not (os.environ.get("DISPLAY") or os.environ.get("WAYLAND_DISPLAY")):
        # GPUI then draws into nothing and looks like a program that works.
        print("error: neither DISPLAY nor WAYLAND_DISPLAY is set, so no window could be seen", file=sys.stderr)
        return 2

    system = this_system()
    here = Path(__file__).resolve().parent
    machine = system.machine()
    machine["software"] = software_adapter(machine["graphics"])
    results = {
        "quick": options.quick,
        "commit": run_text("git", "-C", str(here), "rev-parse", "HEAD").strip() or None,
        "rustc": run_text("rustc", "-V").strip() or None,
        "machine": machine,
        "libraries": {name: library_version(name, here.parent) for name in programs},
        "variants": {one.row(): {"library": one.library, "setting": one.setting} for one in variants},
        "waits": {**vars(waits), "memory_at": list(waits.memory_at)},
        "memory_values": dict(system.values),
        "cold": None,  # why there are no cold starts, where there are none
        "wheel": None,  # why no wheel was turned, where none was
        "cells": [],
    }
    out = options.out.resolve()
    out.mkdir(parents=True, exist_ok=True)
    if options.add and (out / "results.json").exists():
        earlier = json.loads((out / "results.json").read_text(encoding="utf-8"))
        for key in ("quick", "commit", "machine"):
            if earlier[key] != results[key]:
                print(f"error: {out} was measured with another {key}; parts of one table share it", file=sys.stderr)
                return 2
        for key in ("cells", "cold", "wheel"):
            results[key] = earlier[key]
        for key in ("libraries", "variants"):
            results[key] = {**earlier[key], **results[key]}
    ships = {}
    for name, path in options.ships:
        ships.setdefault(name, []).append(path)

    session = Session(system, programs, ships, waits, out, results, options.cold, options.presentmon)
    session.save()
    if "size" in selection:
        session.sizes()
    if "start" in selection:
        session.start(selection["start"])
    if "wheel" in selection:
        session.wheel(selection["wheel"])
    if "scroll" in selection:
        session.scroll(selection["scroll"])
    if "memory" in selection or "cpu" in selection:
        session.rest(selection.get("memory", ()), selection.get("cpu", ()))
    session.save()
    print(f"wrote {out / 'table.md'}")
    return 1 if session.failed else 0


if __name__ == "__main__":
    if sys.argv[1:2] == ["--become"]:
        become(sys.argv[2:])
    sys.exit(main())
