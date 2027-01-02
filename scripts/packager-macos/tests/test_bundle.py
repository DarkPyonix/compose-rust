"""Assembling, signing and wrapping real bundles. macOS only: codesign, ditto and hdiutil.

The executables are built from one line of C, so these run in seconds and need no Rust
build. What a compose-rust executable adds, a renderer library loaded from where the
build found it, is made with a stand-in library linked the same way.
"""

import contextlib
import io
import plistlib
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from support import CARGO, DIOXUS, REPOSITORY, project, scratch

from dxc_packager import bundle, cli, metadata

ICON = REPOSITORY / "samples" / "calculator" / "assets" / "icon.png"


def compile_c(source, out, *flags):
    subprocess.run(
        # The flags come before `-x c`, which would otherwise read a library as C source.
        ["cc", "-o", str(out), "-Wl,-headerpad_max_install_names", *flags, "-x", "c", "-"],
        input=source + "\n", text=True, check=True,
    )


def renderer_and_executable(scratch, install_name=None):
    """A stand-in renderer directory and an executable linked against it.

    By default the library is named by its absolute path, as the crate's build names the
    real one; both have header room for the longer relative name, which rustc asks for too.
    """
    renderer = Path(scratch) / "renderer" / "lib"
    renderer.mkdir(parents=True)
    library = renderer / bundle.RENDERER_LIBRARY
    compile_c(
        "int compose_rust_renderer_stand_in(void) { return 0; }",
        library, "-dynamiclib", "-install_name", install_name or str(library),
    )
    compile_c(
        "int skiko_stand_in(void) { return 0; }",
        renderer / "libskiko-stand-in.dylib", "-dynamiclib",
    )
    executable = Path(scratch) / "sample-demo"
    compile_c(
        "int compose_rust_renderer_stand_in(void);\n"
        "int main(void) { return compose_rust_renderer_stand_in(); }",
        executable, str(library),
    )
    return renderer, executable


def detach(image):
    """Lets go of a disk image if it is attached.

    Asked of hdiutil by the image's path, because an attach that is refused its mount point
    reports a failure and can still leave the image attached, with no mount to detach it by.
    """
    listing = subprocess.run(["hdiutil", "info", "-plist"], check=True, capture_output=True)
    for attached in plistlib.loads(listing.stdout)["images"]:
        if Path(attached["image-path"]).resolve() == Path(image).resolve():
            devices = [entity["dev-entry"] for entity in attached["system-entities"]]
            subprocess.run(
                ["hdiutil", "detach", "-force", min(devices, key=len)],
                check=True, capture_output=True,
            )


@unittest.skipUnless(sys.platform == "darwin", "codesign and hdiutil are macOS tools")
class Bundle(unittest.TestCase):
    def setUp(self):
        self.scratch = scratch(self, "packager-bundle-")
        self.renderer, self.executable = renderer_and_executable(self.scratch)
        meta = metadata.with_overrides(metadata.load(project(self, CARGO, DIOXUS)), icon=ICON)
        self.app = bundle.sign(bundle.assemble(meta, self.executable, self.scratch / "out"))

    def test_fr22_6_3_layout_and_info_plist(self):
        contents = self.app / "Contents"
        self.assertEqual(self.app.name, "Demo App.app")
        self.assertTrue((contents / "MacOS" / "sample-demo").is_file())
        self.assertTrue((contents / "Resources" / "AppIcon.icns").is_file())
        self.assertEqual((contents / "PkgInfo").read_text(), "APPL????")
        info = plistlib.loads((contents / "Info.plist").read_bytes())
        self.assertEqual(info["CFBundleIdentifier"], "dev.example.demo")
        self.assertEqual(info["CFBundleIconFile"], "AppIcon")
        self.assertIs(info["NSHighResolutionCapable"], True)
        self.assertFalse([key for key in info if key.startswith("SU")])

    def test_fr22_6_2_renderer_directory_travels_whole_and_is_loaded_relatively(self):
        lib = self.app / "Contents" / "Frameworks" / "lib"
        self.assertTrue((lib / bundle.RENDERER_LIBRARY).is_file())
        self.assertTrue((lib / "libskiko-stand-in.dylib").is_file())
        self.assertIn(
            "@executable_path/../Frameworks/lib/" + bundle.RENDERER_LIBRARY,
            bundle.load_commands(self.app / "Contents" / "MacOS" / "sample-demo"),
        )
        self.assertEqual(bundle.absolute_references(self.app), [])

    def test_fr22_6_14_every_piece_of_code_is_signed_ad_hoc(self):
        subprocess.run(["codesign", "--verify", "--strict", "--deep", str(self.app)], check=True)
        self.assertEqual(bundle.unsigned_code(self.app), [])
        for path in (
            self.app,
            self.app / "Contents/Frameworks/lib" / bundle.RENDERER_LIBRARY,
            self.app / "Contents/Frameworks/lib/libskiko-stand-in.dylib",
        ):
            details = subprocess.run(
                ["codesign", "-dv", str(path)], capture_output=True, text=True
            ).stderr
            self.assertIn("Signature=adhoc", details, path)
        details = subprocess.run(
            ["codesign", "-dv", str(self.app)], capture_output=True, text=True
        ).stderr
        self.assertIn("Identifier=dev.example.demo", details)
        self.assertEqual(cli._verify(self.app), [])

    def test_fr22_6_14_code_the_linker_left_unsigned_is_signed(self):
        # The linker signs what it makes for Apple silicon and nothing it makes for Intel, and
        # codesign refuses a bundle's main executable while other code in the bundle is
        # unsigned. So the code beside it goes first, a second program on either side of its
        # name included.
        meta = metadata.load(project(self, CARGO, DIOXUS))
        app = bundle.assemble(meta, self.executable, self.scratch / "unsigned")
        macos = app / "Contents" / "MacOS"
        for name in ("a-helper", "z-helper"):
            compile_c("int main(void) { return 0; }", macos / name)
        for path in [*macos.iterdir(), *(app / "Contents/Frameworks/lib").iterdir()]:
            subprocess.run(["codesign", "--remove-signature", str(path)], check=True)
        bundle.sign(app)
        self.assertEqual(bundle.unsigned_code(app), [])
        self.assertEqual(subprocess.run([str(macos / "sample-demo")]).returncode, 0)

    def test_fr22_6_14_the_signed_application_runs(self):
        # The point of signing at all: Apple silicon kills unsigned arm64 code on sight,
        # and rewriting the load command left the linker's signature invalid.
        result = subprocess.run([str(self.app / "Contents" / "MacOS" / "sample-demo")])
        self.assertEqual(result.returncode, 0)

    def test_fr22_6_14_code_whose_signature_broke_is_reported(self):
        library = self.app / "Contents/Frameworks/lib/libskiko-stand-in.dylib"
        with open(library, "ab") as handle:
            handle.write(b"\0changed after signing")
        problems = bundle.unsigned_code(self.app)
        self.assertTrue(any("libskiko-stand-in.dylib" in problem for problem in problems))

    def test_fr22_6_2_a_renderer_named_through_rpath_needs_its_directory_given(self):
        scratch = self.scratch / "rpath"
        renderer, executable = renderer_and_executable(
            scratch, install_name="@rpath/" + bundle.RENDERER_LIBRARY
        )
        meta = metadata.load(project(self, CARGO, DIOXUS))
        with self.assertRaisesRegex(metadata.PackagingError, "--renderer-dir"):
            bundle.assemble(meta, executable, scratch / "out")
        app = bundle.assemble(meta, executable, scratch / "out", renderer_dir=renderer)
        self.assertIn(
            "@executable_path/../Frameworks/lib/" + bundle.RENDERER_LIBRARY,
            bundle.load_commands(app / "Contents/MacOS/sample-demo"),
        )

    def test_fr22_6_2_a_renderer_directory_holding_data_is_refused_by_name(self):
        (self.renderer / "fonts.conf").write_text("data")
        meta = metadata.load(project(self, CARGO, DIOXUS))
        with self.assertRaisesRegex(metadata.PackagingError, "fonts.conf"):
            bundle.assemble(meta, self.executable, self.scratch / "again")

    def test_fr22_6_2_one_executable_is_the_whole_bundle_with_its_icon_and_metadata(self):
        # The renderer linked into the executable: the bundle holds that file, the icon and
        # the metadata, and no Frameworks directory waiting for a library that never comes.
        scratch = self.scratch / "single"
        scratch.mkdir()
        executable = scratch / "sample-demo"
        compile_c("int main(void) { return 0; }", executable)
        meta = metadata.with_overrides(metadata.load(project(self, CARGO, DIOXUS)), icon=ICON)
        app = bundle.sign(bundle.assemble(meta, executable, scratch / "out"))
        files = sorted(
            str(path.relative_to(app)) for path in app.rglob("*") if not path.is_dir()
        )
        self.assertEqual(files, [
            "Contents/Info.plist",
            "Contents/MacOS/sample-demo",
            "Contents/PkgInfo",
            "Contents/Resources/AppIcon.icns",
            "Contents/_CodeSignature/CodeResources",
        ])
        self.assertFalse((app / "Contents" / "Frameworks").exists())
        self.assertEqual(cli._verify(app), [])

    def test_fr22_6_5_disk_image_carries_the_app_applications_and_install_notes(self):
        (self.app / "Contents" / "Resources" / "big.bin").write_bytes(b"\1" * (40 * 1024 * 1024))
        bundle.sign(self.app)
        image = bundle.dmg(self.app, self.scratch / "Demo.dmg", "Demo App")
        mount = self.scratch / "mount"
        self.addCleanup(detach, image)
        attached = subprocess.run(
            ["hdiutil", "attach", "-nobrowse", "-readonly", "-mountpoint", str(mount), str(image)],
            capture_output=True, text=True,
        )
        if attached.returncode != 0:
            # A sandboxed shell may make images but not mount them; CI can do both.
            self.skipTest(f"this shell cannot mount a disk image: {attached.stderr.strip()}")
        inside = mount / self.app.name
        for path in self.app.rglob("*"):
            copy = inside / path.relative_to(self.app)
            if path.is_file():
                self.assertEqual(copy.read_bytes(), path.read_bytes(), copy)
            else:
                self.assertTrue(copy.is_dir(), copy)
        self.assertEqual(str((mount / "Applications").readlink()), "/Applications")
        notes = (mount / "If macOS will not open the app.txt").read_text()
        self.assertIn("Open Anyway", notes)
        self.assertIn("xattr -dr com.apple.quarantine", notes)
        subprocess.run(
            ["codesign", "--verify", "--strict", "--deep", str(mount / "Demo App.app")],
            check=True,
        )

    def test_fr22_6_5_disk_image_is_given_the_size_its_files_need(self):
        big = self.app / "Contents" / "Resources" / "big.bin"
        big.write_bytes(b"\0" * (40 * 1024 * 1024))
        commands = []

        def recording(command, **kwargs):
            commands.append([str(part) for part in command])
            return subprocess.run(command, check=True, text=True, capture_output=True, **kwargs)

        with mock.patch.object(bundle, "run", recording):
            image = bundle.dmg(self.app, self.scratch / "Demo.dmg", "Demo App")
        create = next(command for command in commands if command[:2] == ["hdiutil", "create"])
        self.assertIn("-size", create, "hdiutil was left to guess how large the image has to be")
        size = create[create.index("-size") + 1]
        self.assertTrue(size.endswith("k"), size)
        files = sum(path.lstat().st_size for path in self.app.rglob("*") if path.is_file()) / 1024
        # What the files hold, a quarter more and 64 MB, and nothing like twice that.
        self.assertGreaterEqual(int(size[:-1]), files * 1.25 + 65536)
        self.assertLess(int(size[:-1]), files * 1.5 + 2 * 65536)
        # The free room of a compressed image takes no space in the file.
        self.assertLess(image.stat().st_size, 5 * 1024 * 1024)

    def test_fr22_6_5_an_image_too_small_names_the_sizes_and_the_disk(self):
        # A size too small for the files ends the way a full disk does, with a message about
        # room that macOS words in the user's language. The numbers tell the two apart.
        big = self.app / "Contents" / "Resources" / "big.bin"
        big.write_bytes(b"\0" * (40 * 1024 * 1024))
        with mock.patch.object(bundle, "image_kilobytes", lambda files: 20 * 1024):
            with self.assertRaises(metadata.PackagingError) as raised:
                bundle.dmg(self.app, self.scratch / "Demo.dmg", "Demo App")
        said = str(raised.exception)
        self.assertIn("hdiutil create", said)
        self.assertRegex(said, r"the files hold 4\d{4} KB")
        self.assertIn("an image of 20480 KB was asked for", said)
        self.assertRegex(said, r"KB free where the image is written")

    def image_after(self, *answers):
        """Makes an image with an hdiutil that fails with each of `answers` and then works.
        Returns the tries, the waits and what was reported, or raises what `dmg` raises."""
        left, tries, waits, said = list(answers), [], [], io.StringIO()

        def hdiutil(command, **kwargs):
            if [str(part) for part in command[:2]] != ["hdiutil", "create"]:
                return subprocess.run(command, check=True, text=True, capture_output=True, **kwargs)
            tries.append(command)
            if left:
                raise metadata.PackagingError(f"hdiutil create\nhdiutil: create failed - {left.pop(0)}")

        self.tries, self.waits = tries, waits
        with (
            mock.patch.object(bundle, "run", hdiutil),
            mock.patch.object(bundle.time, "sleep", waits.append),
            contextlib.redirect_stderr(said),
        ):
            bundle.dmg(self.app, self.scratch / "Demo.dmg", "Demo App")
        return said.getvalue()

    def test_fr22_6_5_a_busy_disk_image_is_tried_again_and_reported(self):
        said = self.image_after("Resource busy", "Resource busy")
        self.assertEqual(len(self.tries), 3)
        self.assertEqual(self.waits, list(bundle.BUSY_WAITS[:2]))
        self.assertEqual(said.count("Resource busy"), 2)

    def test_fr22_6_5_an_image_that_stays_busy_fails(self):
        with self.assertRaises(metadata.PackagingError) as raised:
            self.image_after(*["Resource busy"] * 20)
        self.assertEqual(len(self.tries), len(bundle.BUSY_WAITS) + 1)
        self.assertIn("Resource busy", str(raised.exception))
        self.assertIn("KB free where the image is written", str(raised.exception))

    def test_fr22_6_5_any_other_answer_is_not_tried_again(self):
        with self.assertRaises(metadata.PackagingError):
            self.image_after("No space left on device")
        self.assertEqual(len(self.tries), 1)
        self.assertEqual(self.waits, [])

    def test_fr22_6_8_pkg_builds_mas_component_and_passes_pkgutil_checks(self):
        out_pkg = self.scratch / "Demo App.pkg"
        built = bundle.pkg(self.app, out_pkg)
        self.assertEqual(built, out_pkg)
        self.assertTrue(out_pkg.is_file())

        report = bundle.verify_pkg(out_pkg, expect_signed=False)
        self.assertFalse(report["signed"])
        self.assertTrue(
            "no signature" in report["signature_output"].lower()
            or "not signed" in report["signature_output"].lower(),
            report["signature_output"],
        )
        self.assertTrue(
            any("Demo App.app/Contents/MacOS/sample-demo" in p for p in report["payload_files"]),
            report["payload_files"],
        )
        self.assertTrue(
            any("Demo App.app/Contents/Info.plist" in p for p in report["payload_files"]),
            report["payload_files"],
        )
        self.assertTrue(
            any("Demo App.app/Contents/Resources/AppIcon.icns" in p for p in report["payload_files"]),
            report["payload_files"],
        )
        with self.assertRaisesRegex(metadata.PackagingError, "expected .* to be signed"):
            bundle.verify_pkg(out_pkg, expect_signed=True)


class IconWarning(unittest.TestCase):
    """Runs anywhere: the macOS tools are replaced, only where the warning goes is checked."""

    def test_fr22_6_a_small_icon_warning_leaves_stdout_to_the_json_result(self):
        # package-velopack.py prints its result as JSON on stdout, and CI parses it. A
        # warning printed there made that JSON unreadable on macOS.
        def tools(command, **_):
            return mock.Mock(stdout="pixelWidth: 512\n" if command[:2] == ["sips", "-g"] else "")

        out, err = io.StringIO(), io.StringIO()
        with tempfile.TemporaryDirectory() as scratch, mock.patch.object(bundle, "run", tools), \
                contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            bundle.make_icns(Path(scratch) / "icon.png", Path(scratch) / "AppIcon.icns")
        self.assertEqual(out.getvalue(), "")
        self.assertIn("512 pixels wide", err.getvalue())


class FixupFormat(unittest.TestCase):
    """Runs anywhere: otool's answer is given."""

    def warning(self, command, minimum="13.0"):
        err = io.StringIO()
        answer = mock.Mock(stdout=f"Load command 4\n      cmd {command}\n  cmdsize 48\n")
        with mock.patch.object(bundle, "run", return_value=answer), contextlib.redirect_stderr(err):
            bundle.warn_of_old_fixups(Path("target/release/app"), minimum)
        return err.getvalue()

    def test_nfr3_the_old_fixup_format_is_named_with_what_to_set(self):
        for command in ("LC_DYLD_INFO_ONLY", "LC_DYLD_INFO"):
            self.assertIn("MACOSX_DEPLOYMENT_TARGET=13.0", self.warning(command))
        self.assertIn("MACOSX_DEPLOYMENT_TARGET=14.0", self.warning("LC_DYLD_INFO_ONLY", "14.0"))

    def test_nfr3_chained_fixups_and_an_application_for_an_older_macos_are_left_alone(self):
        self.assertEqual(self.warning("LC_DYLD_CHAINED_FIXUPS"), "")
        self.assertEqual(self.warning("LC_DYLD_INFO_ONLY", "11.0"), "")

    @unittest.skipUnless(sys.platform == "darwin", "links with Xcode's tools")
    def test_nfr3_the_deployment_target_decides_the_format_a_program_is_linked_with(self):
        directory = scratch(self, "packager-fixups-")
        source = "int a; int *table[] = {&a}; int main(void) { return table[0] != &a; }"
        for target, old in (("11.0", True), ("13.0", False)):
            executable = directory / target
            compile_c(source, executable, f"-mmacosx-version-min={target}")
            self.assertIs(bundle.has_old_fixups(executable), old, target)


class PkgCommandTests(unittest.TestCase):
    """Cross-platform tests for `bundle.pkg`, `bundle.verify_pkg` and the `pkg` CLI subcommand."""

    def setUp(self):
        self.scratch = scratch(self, "packager-pkg-")
        self.app = self.scratch / "Demo App.app"
        self.app.mkdir()
        self.out_pkg = self.scratch / "dist" / "Demo App.pkg"

    def test_fr22_6_8_pkg_invokes_productbuild_with_and_without_sign_identity(self):
        calls = []

        def fake_run(command, **kwargs):
            calls.append(command)
            Path(command[-1]).write_bytes(b"pkg")
            return subprocess.CompletedProcess(command, 0, stdout="", stderr="")

        with mock.patch.object(bundle, "run", side_effect=fake_run):
            result = bundle.pkg(self.app, self.out_pkg)
            self.assertEqual(result, self.out_pkg)
            self.assertEqual(
                calls[-1],
                ["productbuild", "--component", str(self.app), "/Applications", str(self.out_pkg)],
            )

            bundle.pkg(
                self.app,
                self.out_pkg,
                sign_identity="3rd Party Mac Developer Installer: Example (TEAMID)",
            )
            self.assertEqual(
                calls[-1],
                [
                    "productbuild",
                    "--component",
                    str(self.app),
                    "/Applications",
                    "--sign",
                    "3rd Party Mac Developer Installer: Example (TEAMID)",
                    str(self.out_pkg),
                ],
            )

    def test_fr22_6_8_verify_pkg_accepts_unsigned_when_not_required_and_rejects_when_required(self):
        self.out_pkg.parent.mkdir(parents=True, exist_ok=True)
        self.out_pkg.write_bytes(b"pkg")

        payload_proc = subprocess.CompletedProcess(
            ["pkgutil", "--payload-files", str(self.out_pkg)],
            0,
            stdout="./Demo App.app/Contents/MacOS/sample-demo\n./Demo App.app/Contents/Info.plist\n",
            stderr="",
        )
        unsigned_proc = subprocess.CompletedProcess(
            ["pkgutil", "--check-signature", str(self.out_pkg)],
            1,
            stdout='Package "Demo App.pkg":\n   Status: package is not signed\n',
            stderr="",
        )
        signed_proc = subprocess.CompletedProcess(
            ["pkgutil", "--check-signature", str(self.out_pkg)],
            0,
            stdout='Package "Demo App.pkg":\n   Status: signed by a developer certificate\n',
            stderr="",
        )

        with mock.patch.object(bundle, "run", return_value=payload_proc), mock.patch.object(
            bundle.subprocess, "run", return_value=unsigned_proc
        ):
            report = bundle.verify_pkg(self.out_pkg, expect_signed=False)
            self.assertFalse(report["signed"])
            self.assertEqual(len(report["payload_files"]), 2)
            with self.assertRaises(metadata.PackagingError):
                bundle.verify_pkg(self.out_pkg, expect_signed=True)

        with mock.patch.object(bundle, "run", return_value=payload_proc), mock.patch.object(
            bundle.subprocess, "run", return_value=signed_proc
        ):
            report = bundle.verify_pkg(self.out_pkg, expect_signed=True)
            self.assertTrue(report["signed"])

    def test_fr22_6_8_cli_pkg_parses_options_and_runs_verify(self):
        with mock.patch.object(bundle, "pkg", return_value=self.out_pkg) as mock_pkg, mock.patch.object(
            bundle, "verify_pkg"
        ) as mock_verify:
            status = cli.main(
                [
                    "pkg",
                    "--app",
                    str(self.app),
                    "--out",
                    str(self.out_pkg),
                    "--sign-identity",
                    "Installer Cert",
                    "--verify",
                ]
            )
            self.assertEqual(status, 0)
            mock_pkg.assert_called_once_with(self.app, self.out_pkg, sign_identity="Installer Cert")
            mock_verify.assert_called_once_with(self.out_pkg, expect_signed=True)


if __name__ == "__main__":
    unittest.main()
