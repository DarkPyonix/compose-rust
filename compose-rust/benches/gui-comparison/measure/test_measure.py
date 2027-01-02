#!/usr/bin/env python3
"""Tests of measure.py, with small programs written here in Python. Builds nothing.

    python -I test_measure.py
"""

import contextlib
import importlib.util
import io
import json
import os
import sys
import tempfile
import time
import unittest
from dataclasses import replace
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("measure", HERE / "measure.py")
measure = importlib.util.module_from_spec(spec)
sys.modules["measure"] = measure
spec.loader.exec_module(measure)

MS = 1_000_000


class Parsing(unittest.TestCase):
    def test_a_process_name_may_hold_spaces_and_brackets(self):
        fields = "S 10 42 42 0 -1 0 0 0 0 0 150 50 0 0 20 0 1 0 9000 0 0"
        one, ticks = measure.parse_proc_stat(f"77 (web (x) y) {fields}")
        self.assertEqual((one.pid, one.parent, one.owner, one.started, one.name), (77, 10, 42, 9000, "web (x) y"))
        self.assertEqual(ticks, 200)
        self.assertIsNone(measure.parse_proc_stat(f"77 (gone) {fields.replace('S', 'Z', 1)}"))

    def test_smaps_rollup(self):
        text = ("5581c000-7ffe rollup\nRss:  900 kB\nPss:  500 kB\nPrivate_Clean:  100 kB\n"
                "Private_Dirty:  300 kB\n")
        self.assertEqual(measure.parse_smaps_rollup(text), {"pss_kb": 500, "rss_kb": 900, "private_kb": 400})
        self.assertEqual(measure.parse_smaps_rollup(""), {})

    def test_a_display_without_a_rate_is_unread(self):
        self.assertEqual(measure.parse_xrandr("   1920x1080     59.94*+  50.00\n"), 59.94)
        self.assertIsNone(measure.parse_xrandr("   1280x1024      0.00*\n"))
        self.assertIsNone(measure.parse_xrandr(""))

    def test_windows_memory_adds_a_process_rows_and_leaves_out_what_was_not_read(self):
        text = "process 5 4096000 1024000 2048000\ngpu 5 1024 2048\ngpu 5 1024 0\nprocess 9 1 1 1\n"
        read = measure.parse_windows_memory(text, [5, 6])
        self.assertEqual(read[5], {"working_set_kb": 4000, "private_working_set_kb": 1000, "private_bytes_kb": 2000,
                                   "shared_kb": 3000, "gpu_dedicated_kb": 2, "gpu_shared_kb": 2})
        self.assertEqual(read[6], {"gpu_dedicated_kb": 0, "gpu_shared_kb": 0})
        self.assertNotIn("gpu_dedicated_kb", measure.parse_windows_memory("process 5 1 1 1", [5])[5])
        self.assertEqual(measure.parse_windows_memory("", [5]), {5: {}})

    def test_presentmon_rows_of_the_program_that_were_shown_in_time(self):
        head = "Application,ProcessID,SwapChainAddress,PresentRuntime,PresentMode,TimeInQPC,MsUntilDisplayed\n"
        row = "a.exe,{},{},DXGI,Composed: Flip,{},{}\n".format
        text = "\ufeff" + head + row(5, "0x1", 1000, 10) + row(5, "0x1", 1100, 10) + row(5, "0x1", 1150, "NA") + (
            row(5, "0x2", 1000, 1) + row(8, "0x3", 1000, 1) + row(5, "0x1", 9000, 10))
        # 1000 ticks a second, so a tick is a millisecond.
        shown, how = measure.parse_presentmon(text, {5}, 1000, 1000, 2000)
        self.assertEqual((shown, how), ([10 * MS, 110 * MS], "DXGI, Composed: Flip"))
        self.assertEqual(measure.parse_presentmon(text, {77}, 1000, 0, 9), (None, "not readable: no present reported"))
        with self.assertRaisesRegex(measure.Failed, "TimeInQPC"):
            measure.parse_presentmon("Application,ProcessID\n", {5}, 1000, 0, 1)

    def test_the_wheel_is_the_same_each_time_and_comes_back(self):
        events = measure.wheel_events(10)
        self.assertEqual(len(events), 1200)
        self.assertEqual(sum(delta for _, delta in events), 0)
        self.assertLess(events[0][1], 0)
        self.assertLess(events[-1][0], 10)

    def test_a_software_adapter_is_known_and_an_unread_one_is_neither(self):
        for name in ("Microsoft Basic Render Driver", "llvmpipe (LLVM 19)", "Apple Paravirtual device",
                     "Microsoft Hyper-V Video"):
            self.assertTrue(measure.software_adapter([name]), name)
        self.assertFalse(measure.software_adapter(["Apple M1"]))
        self.assertIsNone(measure.software_adapter([]))

    def test_the_graphics_libraries_among_what_a_process_loaded(self):
        loaded = ["KERNEL32.DLL", "D3D12.dll", "C:\\Windows\\System32\\d3d10warp.dll", "OPENGL32.dll", "dxgi.dll",
                  "vulkan-1.dll", "D3D12Core.dll", "gdi32.dll", "igdumdim64.dll", "ignored.dll"]
        self.assertEqual(measure.graphics_libraries(loaded), [
            "d3d10warp.dll", "d3d12.dll", "d3d12core.dll", "dxgi.dll", "igdumdim64.dll", "opengl32.dll", "vulkan-1.dll"])
        maps = ("7f00-7f01 r-xp 00000000 08:01 12 /usr/lib/x86_64-linux-gnu/libvulkan_lvp.so\n"
                "7f01-7f02 r--p 00001000 08:01 12 /usr/lib/x86_64-linux-gnu/libvulkan_lvp.so\n"
                "7f02-7f03 r-xp 00000000 08:01 13 /opt/a b/libGLX_mesa.so.0\n"
                "7f03-7f04 r-xp 00000000 08:01 14 /usr/lib/libc.so.6\n7f04-7f05 rw-p 00000000 00:00 0\n")
        self.assertEqual(measure.graphics_libraries(measure.parse_maps(maps)), ["libGLX_mesa.so.0", "libvulkan_lvp.so"])

    def test_every_variant_and_its_source_are_in_the_settings_of_its_library(self):
        self.assertEqual(len({one.row() for one in measure.VARIANTS}), len(measure.VARIANTS))
        for one in measure.VARIANTS:
            text = (HERE.parent / one.library / "SETTINGS.md").read_text(encoding="utf-8")
            there = text.partition("## The other way to draw")[2].partition("\n## ")[0]
            self.assertIn("https://", there, one.row())
            for key, value in one.environment.items():
                self.assertIn(f"`{key}={value}`", there)
        for library in measure.NO_PROCESSOR_SETTING:
            self.assertIn("## The other way to draw", (HERE.parent / library / "SETTINGS.md").read_text(encoding="utf-8"))

    def test_only(self):
        self.assertEqual(measure.select(""), measure.MEASURES)
        self.assertEqual(measure.select("memory:chat,start,memory:blank"),
                         {"memory": ("blank", "chat"), "start": ("blank", "chat")})
        for wrong in ("frame", "start:list", "memory:tree"):
            with self.assertRaises(ValueError):
                measure.select(wrong)

    def test_every_library_says_where_its_frames_are_counted(self):
        for settings in HERE.parent.glob("*/SETTINGS.md"):
            self.assertIn(settings.parent.name, measure.POINTS)


class Numbers(unittest.TestCase):
    def test_percentiles_are_values_that_were_measured(self):
        values = list(range(1, 101))
        self.assertEqual([measure.percentile(values, p) for p in (50, 95, 99)], [50, 95, 99])
        self.assertEqual(measure.percentile([7], 99), 7)
        self.assertIsNone(measure.percentile([], 50))

    def test_missed_refreshes_count_from_one_and_a_half_intervals(self):
        # 100 Hz: 10 ms. 14 ms is late and missed none; 16 ms missed one; 40 ms missed three.
        frames = [at * MS for at in (10, 20, 34, 50, 90)]
        numbers = measure.frame_numbers(frames, 100 * MS, 100)
        self.assertEqual(numbers["dropped"], 1 + 3)
        self.assertEqual((numbers["p50_ms"], numbers["worst_ms"], numbers["pictures"]), (14, 40, 5))

    def test_standing_still_at_the_end_is_missed_too(self):
        numbers = measure.frame_numbers([10 * MS, 20 * MS], 120 * MS, 100)
        self.assertEqual((numbers["dropped"], numbers["worst_ms"]), (9, 100))

    def test_without_a_refresh_rate_missed_refreshes_are_unread(self):
        self.assertIsNone(measure.frame_numbers([1, 2], 3, None)["dropped"])

    def test_no_picture_at_all(self):
        numbers = measure.frame_numbers([], 100 * MS, 100)
        self.assertEqual((numbers["p50_ms"], numbers["worst_ms"], numbers["dropped"]), (None, 100, 9))

    def test_one_unread_process_makes_the_sum_unread(self):
        self.assertEqual(measure.add_up([1, 2]), 3)
        self.assertIsNone(measure.add_up([1, None]))
        self.assertIsNone(measure.add_up([]))
        self.assertEqual(measure.largest({"a": 3, "b": None, "c": 9}), ("c", 9))

    def test_cpu_counts_a_process_that_came_later_from_0(self):
        self.assertEqual(measure.cpu_percent({"a": 1.0}, {"a": 1.5, "b": 1.0}, 10), 15)
        self.assertIsNone(measure.cpu_percent({"a": 1.0}, {"a": None}, 10))
        self.assertIsNone(measure.cpu_percent({}, {}, 10))


class FamilyTree(unittest.TestCase):
    def test_children_of_children_and_owned_ones_count_and_a_reused_pid_does_not(self):
        P = measure.Process

        class System:
            running = []

            def processes(self):
                return self.running

            def cpu(self, pid):
                return 1.0

        system = System()
        family = measure.Family(system, 10)
        system.running = [P(10, 1, 100, "app"), P(11, 10, 101, "child"), P(12, 11, 102, "grandchild"),
                          P(13, 1, 103, "webview", owner=10), P(14, 10, 50, "older than its parent"), P(9, 1, 1, "other")]
        self.assertEqual({one.pid for one in family.look()}, {10, 11, 12, 13})
        # 11 has ended, its child lives on, and the pid is somebody else's now.
        system.running = [P(10, 1, 100, "app"), P(12, 1, 102, "grandchild"), P(11, 1, 900, "other")]
        self.assertEqual({one.pid for one in family.look()}, {10, 12})


def cell(library, name, screen, **more):
    return {"library": library, "measure": name, "screen": screen, **more}


def report(*cells, libraries=("compose-rust", "egui", "iced"), **more):
    machine = {"os": "Test OS", "cpu": "C", "ram_kb": 1024, "graphics": ["Card"], "refresh_hz": 60,
               "scale": 1, "software": False}
    return {"quick": False, "commit": "abc", "rustc": "rustc 1", "machine": machine,
            "libraries": dict.fromkeys(libraries, "1"), "variants": {}, "waits": vars(measure.FULL),
            "memory_values": {"a_kb": "A", "b_kb": "B"}, "cold": None, "wheel": None, "cells": list(cells), **more}


def size(library, megabytes):
    return cell(library, "size", "files", bytes=megabytes << 20, files=[{"name": "x", "bytes": megabytes << 20}])


class Table(unittest.TestCase):
    def test_the_measures_we_lose_come_first_and_the_worst_of_them_at_the_top(self):
        cells = [size("compose-rust", 10), size("egui", 20)]
        for screen, ours in (("blank", 2.0), ("chat", 9.0)):
            cells += [cell("compose-rust", "cpu", screen, percent=ours), cell("egui", "cpu", screen, percent=1.0)]
        cells += [cell("compose-rust", "start", "first", failed="no", printed=""), cell("egui", "start", "first", ms=[5])]
        order = [(one["what"], one["place"]) for one in measure.standing(report(*cells))]
        self.assertEqual(order, [("Start, first", None), ("CPU at rest, chat", 2), ("CPU at rest, blank", 2), ("Size", 1)])
        text = measure.table(report(*cells))
        self.assertLess(text.index("| CPU at rest, chat |"), text.index("| Size |"))
        self.assertIn("**2 of 2** | +8.00 % of a core, 9.00 times | egui, 1.00 % of a core |", text)

    def test_unread_is_never_0_and_a_library_is_never_left_out(self):
        values = {"a_kb": 2048, "b_kb": None}
        reading = {"at_s": 10, "from": "window", "values": values, "processes": [{}],
                   "graphics": [], "graphics_unread": 0}
        text = measure.table(report(
            cell("egui", "memory", "blank at 10 s", values=values, readings=[reading]),
            cell("iced", "memory", "blank at 10 s", values={}, readings=[], failed="ended | early", printed="why\nso")))
        self.assertIn("| egui | 2.0 | unread | **2.0**, A (counted from its window: it reports no first frame) | 1 |", text)
        self.assertIn("| iced | **failed**: ended / early |", text)
        self.assertIn("| compose-rust | not measured |", text)
        self.assertIn("    why\n    so", text)

    def variants(self, *extra, **more):
        def memory(library, a, b, graphics):
            values = {"a_kb": a * 1024, "b_kb": b * 1024}
            return cell(library, "memory", "blank at 10 s", values=values, readings=[{
                "at_s": 10, "from": "first-frame", "values": values, "processes": [{}], "graphics": graphics,
                "graphics_unread": 0}])

        return report(
            memory("compose-rust", 90, 100, ["d3d12.dll"]), memory("iced", 60, 80, ["d3d10warp.dll", "d3d12.dll"]),
            memory("iced, processor", 9, 30, []), *extra, libraries=("compose-rust", "iced", "gpui"),
            variants={"iced, processor": {"library": "iced", "setting": "ICED_BACKEND=tiny-skia"}}, **more)

    def test_another_way_to_draw_is_a_row_under_its_library_with_what_was_loaded(self):
        text = measure.table(self.variants())
        self.assertIn("| iced | 60.0 | 80.0 | **80.0**, B | 1 | d3d10warp.dll, d3d12.dll "
                      "(**a software adapter is among them**) |\n"
                      "| iced, processor | 9.0 | 30.0 | **30.0**, B | 1 | none |\n", text)
        self.assertIn("- iced, processor: ICED_BACKEND=tiny-skia.", text)
        self.assertIn("- compose-rust drawn by the processor: no such setting.", text)
        self.assertIn("- gpui drawn by the processor: no such setting", text)
        self.assertNotIn("There is no graphics card of its own here", text)

    def test_ten_megabytes_is_said_by_which_value_it_is_true(self):
        self.assertIn("by its largest value: no row. By a single value: iced, processor (A 9.0).",
                      measure.table(self.variants()))

    def test_without_a_card_the_memory_says_what_drew_beside_the_rows(self):
        results = self.variants()
        results["machine"]["software"] = True
        text = measure.table(results)
        self.assertGreater(text.index("There is no graphics card of its own here"), text.index("| iced, processor |"))
        self.assertIn("adds to its private memory", text)

    def test_we_stand_beside_the_recommended_settings_and_beside_any(self):
        found = {one["what"]: (one["place"], one["best"]) for one in measure.standing(self.variants())}
        self.assertEqual(found, {"Memory, blank at 10 s": (2, "iced"),
                                 "Memory, blank at 10 s, any setting": (3, "iced, processor")})

    def test_a_reading_that_is_not_counted_has_no_number_and_no_place(self):
        run = measure.frame_numbers([MS], 2 * MS, 60)
        text = measure.table(report(
            cell("gpui", "frames", "list", runs=[run], absent="not counted: its window was not active"),
            cell("iced", "frames", "list", runs=[run]), libraries=("gpui", "iced")))
        self.assertIn("| gpui | not counted: its window was not active |  |  |  |  |  | after present |", text)
        self.assertIsNone(measure.judged(report(
            cell("gpui", "frames", "list", runs=[run], absent="x")))[0][2]["gpui"])

    def test_software_drawing_and_quick_runs_say_so_above_the_table(self):
        plain = measure.table(report())
        self.assertNotIn("do not count as a target met", plain)
        software = report(quick=True)
        software["machine"]["software"] = True
        text = measure.table(software)
        self.assertLess(text.index("do not count as a target met"), text.index("## Where"))
        self.assertIn("quick, not for comparison", text)
        software["machine"]["software"] = None
        self.assertIn("could not be read", measure.table(software))


# A program that prints the marks as common/src/lib.rs does. What it does wrong is its name.
FAKE = """#!{python} -I
import os, signal, subprocess, sys, time
kind, arguments = os.path.basename(sys.argv[0]), sys.argv[1:]
with open({pids!r} + "-set", "a") as file: file.write(f"{{kind}} {{' '.join(arguments)}} {{os.environ.get('ICED_BACKEND')}}\\n")
if os.environ.get("SLINT_BACKEND"):
    print("slint winit: unrecognized renderer software, falling back to femtovg", file=sys.stderr, flush=True)
def say(line): print(line, flush=True)
def mark(name): say(f"mark {{name}} {{time.time_ns()}}")
with open({pids!r}, "a") as pids: pids.write(f"{{os.getpid()}}\\n")
if kind == "dies":
    sys.exit("no adapter found")
if kind == "stubborn":
    signal.signal(signal.SIGTERM, signal.SIG_IGN)
if kind == "helper":
    child = subprocess.Popen([sys.executable, "-I", "-c", "import time; time.sleep(60)"])
    with open({pids!r}, "a") as pids: pids.write(f"{{child.pid}}\\n")
if kind != "hangs" and kind != "headless":
    open({pids!r} + f"-window-{{os.getpid()}}", "w").close()
if kind != "hangs" and kind != "silent":
    time.sleep(0.05)
    mark("first-frame")
if "--scroll" in arguments:
    time.sleep(0.3)
    mark("scroll-start")
    time.sleep(0.2)
    mark("scroll-end")
    if kind != "silent":
        say("frames " + " ".join(str(one * 10_000_000) for one in range(1, 20)))
if kind == "quits":
    time.sleep(0.2)
    sys.exit(3)
time.sleep(60)
"""
SHORT = measure.Waits(starts=2, first_frame=20, window_alone=0.3, memory_at=(0.2, 0.6), cpu_from=0.3, cpu_for=0.2,
                      scrolls=2, before_scroll=0.2, scroll_for=0.2, scroll_slack=2, after_scroll=0.1, close=0.5, look=0.05)


@unittest.skipIf(sys.platform == "win32", "the fake programs are started by their first line")
class WholePath(unittest.TestCase):
    """The real processes, memory and processor time of this computer; the windows are made up."""

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.folder = Path(folder.name).resolve()
        self.pids = self.folder / "pids"
        self.active = True
        test = self
        real = type(measure.this_system())

        class System(real):
            # What these programs cannot have: a window, the focus and an emptied cache.
            def windows(self, pids):
                there = any(Path(f"{test.pids}-window-{pid}").exists() for pid in pids)
                return [measure.Window(1, 0, 0, 1000, 700)] if there else []

            def is_active(self, pids, windows):
                return test.active

            def activate(self, pid, window):
                pass

            def machine(self):
                return {"os": "Test OS", "cpu": "C", "ram_kb": 1024, "graphics": ["Card"], "refresh_hz": 100, "scale": 1}

            def drop_file_cache(self):
                return None

        for name, value in (("this_system", System), ("FULL", SHORT)):
            patch = mock.patch.object(measure, name, value)
            patch.start()
            self.addCleanup(patch.stop)
        environment = mock.patch.dict(os.environ, {"DISPLAY": os.environ.get("DISPLAY") or ":none"})
        environment.start()
        self.addCleanup(environment.stop)

    def give_up_after(self, seconds):
        patch = mock.patch.object(measure, "FULL", replace(SHORT, first_frame=seconds))
        patch.start()
        self.addCleanup(patch.stop)

    def program(self, kind):
        path = self.folder / kind
        path.write_text(FAKE.format(python=sys.executable, pids=str(self.pids)))
        path.chmod(0o755)
        return path

    def measure(self, kinds, *more, out="out"):
        arguments = []
        for kind in kinds:
            arguments += ["--program", f"{kind}={self.folder / kind if kind == 'missing' else self.program(kind)}"]
        out = self.folder / out
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            code = measure.main([*arguments, "--out", str(out), *more])
        results = json.loads((out / "results.json").read_text()) if (out / "results.json").exists() else None
        cells = {(one["library"], one["measure"], one["screen"]): one for one in results["cells"]} if results else {}
        return code, cells, out

    def assert_nothing_is_left(self):
        for pid in map(int, self.pids.read_text().split()):
            for _ in range(40):
                try:
                    os.kill(pid, 0)
                except ProcessLookupError:
                    break
                time.sleep(0.05)
            else:
                self.fail(f"{pid} is still running")

    def test_every_measure_of_two_programs(self):
        code, cells, out = self.measure(["compose-rust", "helper"], "--cold")
        self.assertEqual(code, 0)
        text = (out / "table.md").read_text()
        for library in ("compose-rust", "helper"):
            self.assertEqual(len(cells[library, "start", "blank warm"]["ms"]), 2)
            self.assertEqual(len(cells[library, "start", "chat cold"]["ms"]), 2)
            self.assertEqual(len(cells[library, "start", "first"]["ms"]), 1)
            self.assertGreater(cells[library, "start", "first"]["ms"][0], 50)
            for screen in measure.SCREENS:
                self.assertGreater(measure.largest(cells[library, "memory", f"{screen} at 0.6 s"]["values"])[1], 1000)
            self.assertEqual(len(cells[library, "memory", "list after scroll"]["readings"]), 2)
            self.assertEqual([run["pictures"] for run in cells[library, "frames", "chat"]["runs"]], [19, 19])
            self.assertEqual(cells[library, "frames", "chat"]["runs"][0]["p50_ms"], 10)
            self.assertIsNotNone(cells[library, "cpu", "blank"]["percent"])
            self.assertGreater(cells[library, "size", "files"]["bytes"], 100)
            self.assertEqual(text.count(f"\n| {library} |"), text.count("| Library |"))
        self.assertEqual(len(cells["compose-rust", "memory", "form at 0.6 s"]["readings"][0]["processes"]), 1)
        self.assertEqual(len(cells["helper", "memory", "form at 0.6 s"]["readings"][0]["processes"]), 2)
        self.assertIn("not measured: PresentMon reads Windows only", text)
        self.assertIn("not for comparison", measure.table({**json.loads((out / "results.json").read_text()), "quick": True}))
        self.assert_nothing_is_left()

    def test_what_fails_keeps_its_row_and_the_others_are_measured(self):
        code, cells, out = self.measure(["dies", "missing", "helper", "quits"], "--only", "start:blank,memory:blank,size")
        self.assertEqual(code, 1)
        self.assertIn("code 1", cells["dies", "start", "first"]["failed"])
        self.assertIn("no adapter found", cells["dies", "start", "first"]["printed"])
        self.assertIn("not built", cells["missing", "start", "blank warm"]["failed"])
        self.assertIn("not built", cells["missing", "size", "files"]["failed"])
        self.assertNotIn("failed", cells["helper", "memory", "blank at 0.6 s"])
        # It was there for the first reading and gone at the second.
        self.assertIn("code 3", cells["quits", "memory", "blank at 0.6 s"]["failed"])
        text = (out / "table.md").read_text()
        self.assertEqual(text.count("\n| dies |"), text.count("| Library |"))
        self.assertIn("no adapter found", text)
        self.assert_nothing_is_left()

    def test_a_program_that_hangs_without_a_window_fails_and_is_ended(self):
        self.give_up_after(6)
        code, cells, _ = self.measure(["hangs"], "--only", "start:blank")
        self.assertEqual(code, 1)
        self.assertIn("neither a first frame nor a visible window", cells["hangs", "start", "first"]["failed"])
        self.assert_nothing_is_left()

    def test_a_first_frame_without_a_window_fails(self):
        # Its own time limit is 10 s, which a test need not wait out.
        with mock.patch.object(measure.Program, "wait", self.short_wait):
            code, cells, _ = self.measure(["headless"], "--only", "start:blank")
        self.assertEqual(code, 1)
        self.assertIn("no visible window", cells["headless", "start", "first"]["failed"])

    @staticmethod
    def short_wait(program, done, seconds):
        end = time.monotonic() + min(seconds, 3)
        while time.monotonic() < end and not done():
            program.look()
            time.sleep(0.02)
        return done()

    def test_a_window_without_a_first_frame_is_not_readable_and_still_measured(self):
        self.give_up_after(6)
        code, cells, out = self.measure(["silent"], "--only", "start:blank,scroll:list,memory:blank,cpu:blank")
        self.assertEqual(code, 0)
        self.assertIn("not readable", cells["silent", "start", "first"]["absent"])
        self.assertIn("not readable", cells["silent", "frames", "list"]["absent"])
        self.assertEqual(cells["silent", "memory", "blank at 0.2 s"]["readings"][0]["from"], "window")
        self.assertIsNotNone(cells["silent", "cpu", "blank"]["percent"])
        self.assertIn("counted from its window", (out / "table.md").read_text())

    def test_a_scroll_of_a_window_that_is_not_active_is_not_counted(self):
        self.active = False
        code, cells, _ = self.measure(["helper"], "--only", "scroll:list")
        self.assertEqual(code, 0)
        self.assertIn("not counted", cells["helper", "frames", "list"]["absent"])
        self.assertEqual(cells["helper", "frames", "list"]["runs"], [])
        self.assertNotIn("failed", cells["helper", "memory", "list after scroll"])

    def test_one_that_ignores_being_asked_is_ended_by_its_pid(self):
        code, _, _ = self.measure(["stubborn"], "--only", "start:blank")
        self.assertEqual(code, 0)
        self.assert_nothing_is_left()

    def test_a_run_in_parts_is_one_table_and_a_part_of_another_run_is_refused(self):
        self.measure(["helper"], "--only", "size")
        code, cells, _ = self.measure(["helper"], "--only", "start:blank", "--add")
        self.assertEqual(code, 0)
        self.assertIn(("helper", "size", "files"), cells)
        self.assertIn(("helper", "start", "first"), cells)
        self.assertEqual(self.measure(["helper"], "--only", "size", "--add", "--quick")[0], 2)

    def test_a_presentmon_that_is_not_there_is_an_error_and_not_a_table_without_it(self):
        code, _, out = self.measure(["helper"], "--presentmon", str(self.folder / "none.exe"))
        self.assertEqual((code, out.exists()), (2, False))

    def test_another_way_to_draw_is_measured_at_rest_on_the_blank_window_alone(self):
        self.program("egui-glow")
        with mock.patch.dict(os.environ, {"ICED_BACKEND": "set by somebody"}):
            code, cells, out = self.measure(["iced", "egui"])
        self.assertEqual(code, 0)
        beside = {key for key in cells if "," in key[0]}
        self.assertEqual(beside, {(row, name, screen) for row in ("iced, processor", "egui, OpenGL") for name, screen in (
            ("memory", "blank at 0.2 s"), ("memory", "blank at 0.6 s"), ("cpu", "blank"))})
        self.assertGreater(measure.largest(cells["iced, processor", "memory", "blank at 0.6 s"]["values"])[1], 1000)
        ran = Path(f"{self.pids}-set").read_text().splitlines()
        self.assertEqual([line for line in ran if "tiny-skia" in line], ["iced blank tiny-skia"])
        self.assertEqual([line for line in ran if "egui-glow" in line], ["egui-glow blank None"])
        self.assertFalse([line for line in ran if "somebody" in line])
        self.assert_nothing_is_left()

    def test_a_setting_that_the_library_did_not_take_has_no_numbers(self):
        code, cells, _ = self.measure(["slint"], "--only", "memory:blank,cpu:blank")
        self.assertEqual(code, 1)
        for name, screen in (("memory", "blank at 0.6 s"), ("cpu", "blank")):
            self.assertNotIn("failed", cells["slint", name, screen])
            self.assertIn("did not take the setting", cells["slint, processor", name, screen]["failed"])

    def test_the_estimate_measures_nothing(self):
        code, _, out = self.measure(["helper"], "--estimate")
        self.assertEqual((code, out.exists()), (0, False))


if __name__ == "__main__":
    unittest.main()
