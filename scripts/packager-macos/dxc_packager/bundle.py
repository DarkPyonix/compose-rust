"""Making, signing and wrapping the .app.

Layout of what this makes:

    Name.app/Contents/
        Info.plist, PkgInfo
        MacOS/<executable>
        Frameworks/lib/        the renderer's own lib directory, whole, when the
                               executable loads the renderer as a library (the GraalVM
                               path); absent for one executable with the renderer inside
        Resources/AppIcon.icns

The renderer directory goes to Frameworks/lib and not straight into Frameworks because AWT
reads its companions from the parent of the renderer's directory plus "lib"; that is
scripts/bundle-renderer.sh's finding, and that script is what points the executable at the
copy. An executable that is the whole application (one native image with the renderer
linked in) has no renderer library, and then there is nothing to copy.

Every bundle is signed ad hoc (`codesign --sign -`). That is not optional: Apple silicon
runs no arm64 code without a signature, and copying a library or rewriting its load
commands invalidates the one the linker left. An ad hoc signature names no developer, so
Gatekeeper does not let a downloaded copy open without the person's say-so (see
install-notes.txt), but once it is open nothing else differs.
"""

import os
import plistlib
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

from . import plist as plists
from .metadata import PackagingError

RENDERER_LIBRARY = "libcompose_rust_renderer.dylib"
REPOSITORY = Path(__file__).resolve().parents[3]
BUNDLE_RENDERER = REPOSITORY / "scripts" / "bundle-renderer.sh"
INSTALL_NOTES = Path(__file__).resolve().parent / "install-notes.txt"


def run(command, **kwargs):
    try:
        return subprocess.run(command, check=True, text=True, capture_output=True, **kwargs)
    except FileNotFoundError as error:
        raise PackagingError(f"{command[0]} is not installed: {error}") from error
    except subprocess.CalledProcessError as error:
        raise PackagingError(
            f"{' '.join(map(str, command))} failed with status {error.returncode}:\n"
            f"{error.stdout}{error.stderr}"
        ) from error


def load_commands(path):
    """The libraries a Mach-O file names, from every architecture it has."""
    output = run(["otool", "-L", str(path)]).stdout
    # Libraries are indented; the unindented lines are "file:" or, for a universal file,
    # "file (architecture arm64):" headers, one per architecture. A library lists its own
    # install name first, which is what it is called and not something it loads.
    own = set(
        line.strip()
        for line in run(["otool", "-D", str(path)]).stdout.splitlines()
        if line.strip() and not line.rstrip().endswith(":")
    )
    return [
        name
        for name in (
            line.strip().split(" (", 1)[0]
            for line in output.splitlines()
            if line[:1].isspace() and line.strip()
        )
        if name not in own
    ]


def renderer_reference(executable):
    """How the executable names the renderer library, or None if it does not load one."""
    for path in load_commands(executable):
        if path.endswith("/" + RENDERER_LIBRARY):
            return path
    return None


def renderer_dir_of(executable, explicit=None):
    """The directory to copy the renderer from, or None for an executable without one.

    The crate's build records the renderer's absolute path in the executable, and that
    path is where the directory is. An executable that names it through @rpath (what the
    first published crate did) does not say where it is, and `explicit` has to.
    """
    reference = renderer_reference(executable)
    if reference is None:
        if explicit is not None:
            raise PackagingError(
                f"--renderer-dir was given, but {executable} does not load "
                f"{RENDERER_LIBRARY}; it is either the whole application already or not a "
                f"compose-rust executable"
            )
        return None
    if explicit is not None:
        return Path(explicit)
    if reference.startswith("@executable_path/"):
        raise PackagingError(
            f"{executable} already loads the renderer relative to itself ({reference}); "
            f"package the executable cargo built, not one taken from a bundle"
        )
    if not reference.startswith("/"):
        raise PackagingError(
            f"{executable} loads the renderer as {reference}, which does not say where the "
            f"renderer is. Pass --renderer-dir with the directory that holds "
            f"{RENDERER_LIBRARY}."
        )
    return Path(reference).parent


def has_old_fixups(executable):
    """Whether macOS writes every pointer of the program when it starts (`LC_DYLD_INFO`).

    The pages those pointers are in then count as the program's memory for as long as it runs.
    With chained fixups they are filled in when they are read, and do not count.
    """
    commands = run(["otool", "-l", str(executable)]).stdout.split()
    return "LC_DYLD_INFO" in commands or "LC_DYLD_INFO_ONLY" in commands


def warn_of_old_fixups(executable, minimum):
    """Says what to build with, where the application's lowest macOS allows the newer format.

    rustc links for macOS 11.0 unless it is told otherwise, whatever Info.plist says, and the
    linker takes the older format for that.
    """
    if int(str(minimum).split(".")[0]) < 13 or not has_old_fixups(executable):
        return
    print(
        f"warning: {executable} is linked for an older macOS than the {minimum} its Info.plist "
        f"names, and keeps its constant data in memory because of it. Build it with "
        f"MACOSX_DEPLOYMENT_TARGET={minimum}.",
        file=sys.stderr,
    )


def is_mach_o(path):
    try:
        with open(path, "rb") as handle:
            magic = handle.read(4)
    except OSError:
        return False
    return magic in (
        b"\xcf\xfa\xed\xfe",  # 64 bit, little endian
        b"\xce\xfa\xed\xfe",
        b"\xca\xfe\xba\xbe",  # universal
        b"\xbe\xba\xfe\xca",
    )


def make_icns(source, destination):
    source = Path(source)
    if source.suffix.lower() == ".icns":
        shutil.copyfile(source, destination)
        return
    width = int(run(["sips", "-g", "pixelWidth", str(source)]).stdout.split()[-1])
    if width < 1024:
        print(
            f"warning: {source} is {width} pixels wide and is scaled up to the 1024 pixels "
            f"a Retina Dock and Finder draw it at; give a 1024 pixel icon to keep it sharp.",
            file=sys.stderr,
        )
    with tempfile.TemporaryDirectory() as scratch:
        iconset = Path(scratch) / "AppIcon.iconset"
        iconset.mkdir()
        for points in (16, 32, 128, 256, 512):
            for scale in (1, 2):
                pixels = points * scale
                suffix = "" if scale == 1 else "@2x"
                run(
                    [
                        "sips", "-z", str(pixels), str(pixels), str(source),
                        "--out", str(iconset / f"icon_{points}x{points}{suffix}.png"),
                    ]
                )
        run(["iconutil", "-c", "icns", str(iconset), "-o", str(destination)])


def assemble(
    metadata,
    executable,
    out_dir,
    *,
    extra_plist=None,
    renderer_dir=None,
):
    """Build Name.app in `out_dir` and return its path. Replaces one already there."""
    executable = Path(executable)
    if not executable.is_file():
        raise PackagingError(f"no executable at {executable}")
    info = plists.info_plist(metadata, extra=extra_plist)
    warn_of_old_fixups(executable, metadata.minimum_system_version)

    app = Path(out_dir) / f"{metadata.name}.app"
    if app.exists():
        shutil.rmtree(app)
    contents = app / "Contents"
    (contents / "MacOS").mkdir(parents=True)
    (contents / "Resources").mkdir()

    staged = contents / "MacOS" / metadata.executable
    shutil.copy2(executable, staged)
    os.chmod(staged, 0o755)

    renderer = renderer_dir_of(executable, renderer_dir)
    if renderer is not None:
        if not (renderer / RENDERER_LIBRARY).exists():
            raise PackagingError(f"there is no {RENDERER_LIBRARY} in {renderer}")
        # Contents/Frameworks may hold only code. codesign seals anything else there as an
        # unsigned subcomponent and refuses the bundle, so say which file it is now rather
        # than leave the person to read that out of a codesign failure. The macOS renderer
        # directory is all dylibs today.
        strays = [
            str(path.relative_to(renderer))
            for path in sorted(renderer.rglob("*"))
            if path.is_file() and not is_mach_o(path)
        ]
        if strays:
            raise PackagingError(
                f"the renderer directory {renderer} holds files that are not code "
                f"({', '.join(strays)}). Contents/Frameworks/lib may hold only code, so "
                f"these would make the bundle unsignable; data the renderer reads belongs "
                f"in Contents/Resources."
            )
        # symlinks=True keeps the directory as it was laid out; nothing in it is a link
        # today, and a link pointing outside the bundle would be refused by codesign.
        # Frameworks exists only then: a bundle of one executable has nothing to put there.
        shutil.copytree(renderer, contents / "Frameworks" / "lib", symlinks=True)
        run(["bash", str(BUNDLE_RENDERER), str(staged), "../Frameworks/lib"])

    if metadata.icon is not None:
        make_icns(metadata.icon, contents / "Resources" / "AppIcon.icns")

    (contents / "Info.plist").write_bytes(plists.dumps(info))
    (contents / "PkgInfo").write_text("APPL????")
    return app


def _codesign(path, *, preserve_entitlements=False):
    command = ["codesign", "--force", "--sign", "-"]
    if preserve_entitlements:
        command.append("--preserve-metadata=entitlements")
    command.append(str(path))
    run(command)


def sign(app):
    """Sign every piece of code in `app` ad hoc, innermost first, then the app itself."""
    app = Path(app)
    contents = app / "Contents"

    # Signing the main executable signs the bundle, and codesign refuses that while other code
    # in it is unsigned, which is how the linker leaves everything it makes for Intel. So the
    # main executable is left to the last line, which signs it with the app.
    main = plistlib.loads((contents / "Info.plist").read_bytes())["CFBundleExecutable"]
    for folder in (contents / "Frameworks" / "lib", contents / "MacOS"):
        if not folder.is_dir():
            continue
        for path in sorted(folder.rglob("*")):
            if path == contents / "MacOS" / main:
                continue
            if path.is_file() and not path.is_symlink() and is_mach_o(path):
                _codesign(path)

    _codesign(app)
    run(["codesign", "--verify", "--strict", "--deep", "--verbose=2", str(app)])
    return app


def files_kilobytes(folder):
    """What the files in `folder` take on a disk, in whole blocks of 4 KB."""
    return sum(
        (path.lstat().st_size + 4095) // 4096 * 4
        for path in Path(folder).rglob("*")
        if path.is_file() and not path.is_symlink()
    )


def image_kilobytes(files):
    """How large an image for `files` KB is made: a quarter and 64 MB more, for the file system
    itself. The room left over is compressed away, so it costs nothing in the file."""
    return files + files // 4 + 64 * 1024


# How long to wait before each further try at an image macOS was too busy to make.
BUSY_WAITS = (2, 4, 8)


def create_image(command):
    """Runs `hdiutil create`, again when its answer is "Resource busy".

    That answer says another process held the image's device or volume at that moment, as
    the system's own indexing does, and nothing about the files. Any other answer ends it at
    once, and so does this one after the last wait. Each further try is reported."""
    for wait in (*BUSY_WAITS, None):
        try:
            return run(command)
        except PackagingError as error:
            if wait is None or "hdiutil: create failed - Resource busy" not in str(error):
                raise
            print(
                f"warning: hdiutil create answered \"Resource busy\"; trying again in {wait} seconds",
                file=sys.stderr,
            )
            time.sleep(wait)


def dmg(app, out, volume_name):
    """A disk image for the first install: the app, a link to /Applications, and the notes
    that say how to open an application macOS cannot attribute to a developer."""
    out = Path(out)
    if out.exists():
        out.unlink()
    with tempfile.TemporaryDirectory() as scratch:
        staging = Path(scratch) / volume_name
        staging.mkdir()
        run(["ditto", str(app), str(staging / Path(app).name)])
        (staging / "Applications").symlink_to("/Applications")
        shutil.copyfile(INSTALL_NOTES, staging / "If macOS will not open the app.txt")
        # Given a size, because hdiutil otherwise guesses one from the folder, and a guess that
        # is too small ends the copy with "No space left on device".
        files = files_kilobytes(staging)
        size = image_kilobytes(files)
        try:
            create_image(
                [
                    "hdiutil", "create", "-volname", volume_name, "-srcfolder", str(staging),
                    "-size", f"{size}k", "-ov", "-format", "UDZO", str(out),
                ]
            )
        except PackagingError as error:
            # A full disk and an image that is too small give the same message.
            raise PackagingError(
                f"{error}\nthe files hold {files} KB and an image of {size} KB was asked for; "
                f"{shutil.disk_usage(out.parent).free // 1024} KB free where the image is written, "
                f"{shutil.disk_usage(scratch).free // 1024} KB free in {tempfile.gettempdir()}"
            ) from error
    return out


def pkg(app, out, *, sign_identity=None):
    """Build a Mac App Store component installer `.pkg` from `app` using `productbuild`."""
    app = Path(app)
    if not app.exists():
        raise PackagingError(f"no application bundle at {app}")
    out = Path(out)
    out.parent.mkdir(parents=True, exist_ok=True)
    if out.exists():
        out.unlink()
    command = ["productbuild", "--component", str(app), "/Applications"]
    if sign_identity:
        command.extend(["--sign", sign_identity])
    command.append(str(out))
    run(command)
    return out


def verify_pkg(pkg_path, *, expect_signed=False):
    """Inspect a `.pkg` with `pkgutil --payload-files` and `pkgutil --check-signature`."""
    pkg_path = Path(pkg_path)
    if not pkg_path.is_file():
        raise PackagingError(f"no installer package at {pkg_path}")

    payload_output = run(["pkgutil", "--payload-files", str(pkg_path)]).stdout
    payload_files = [line.strip() for line in payload_output.splitlines() if line.strip()]
    if not payload_files:
        raise PackagingError(f"{pkg_path} has an empty payload")

    try:
        signature = subprocess.run(
            ["pkgutil", "--check-signature", str(pkg_path)],
            text=True,
            capture_output=True,
        )
    except FileNotFoundError as error:
        raise PackagingError(f"pkgutil is not installed: {error}") from error

    combined = (signature.stdout + signature.stderr).strip()
    signed = signature.returncode == 0
    unsigned_status = any(
        marker in combined.lower() for marker in ("no signature", "not signed")
    )
    if expect_signed and not signed:
        raise PackagingError(
            f"expected {pkg_path} to be signed, but pkgutil --check-signature exited "
            f"{signature.returncode}:\n{combined}"
        )
    if not expect_signed and not signed and not unsigned_status:
        raise PackagingError(
            f"pkgutil --check-signature failed on {pkg_path} with status "
            f"{signature.returncode}:\n{combined}"
        )

    return {
        "payload_files": payload_files,
        "signed": signed,
        "signature_output": combined,
    }


def absolute_references(app):
    """Libraries the bundle's code loads from outside the bundle and outside the system."""
    app = Path(app)
    problems = []
    for path in sorted(app.rglob("*")):
        if not path.is_file() or path.is_symlink() or not is_mach_o(path):
            continue
        for target in load_commands(path):
            if target.startswith("/") and not target.startswith(("/usr/lib/", "/System/")):
                problems.append(f"{path.relative_to(app)} loads {target}")
    return problems


def unsigned_code(app):
    """Code in the bundle that has no valid signature, which Apple silicon will not run."""
    app = Path(app)
    problems = []
    for path in sorted(app.rglob("*")):
        if path.is_file() and not path.is_symlink() and is_mach_o(path):
            result = subprocess.run(
                ["codesign", "--verify", "--strict", str(path)], capture_output=True, text=True
            )
            if result.returncode != 0:
                problems.append(f"{path.relative_to(app)}: {result.stderr.strip()}")
    return problems
