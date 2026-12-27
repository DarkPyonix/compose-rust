//! The Debian packages an application's programs take their shared libraries from.
//!
//! `rpmbuild` reads them from the programs by itself. `dpkg-deb` does not, so
//! `dpkg-shlibdeps` is asked: it knows which package holds each library on this system and
//! the lowest version that has every symbol a program uses.

use std::fs;
use std::io::Read;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicUsize, Ordering};

/// The tool that answers, from Debian's `dpkg-dev`.
pub const SHLIBDEPS: &str = "dpkg-shlibdeps";

/// The packages `programs` need for the libraries they are linked against, as `Depends`
/// entries. A program that is no ELF file, a script for one, is linked against nothing.
pub fn library_packages(
    programs: &[(String, PathBuf)],
    tool: &Path,
) -> Result<Vec<String>, String> {
    let mut linked = Vec::new();
    for (_, path) in programs {
        let said = |error| format!("{}: {error}", path.display());
        if is_elf(path).map_err(said)? {
            linked.push(fs::canonicalize(path).map_err(said)?);
        }
    }
    if linked.is_empty() {
        return Ok(Vec::new());
    }
    static ASKED: AtomicUsize = AtomicUsize::new(0);
    // The tool reads a source package's `debian/control` in the folder it runs in.
    let source = std::env::temp_dir().join(format!(
        "packager-linux-depends-{}-{}",
        std::process::id(),
        ASKED.fetch_add(1, Ordering::Relaxed)
    ));
    let result = ask(&source, &linked, tool);
    let _ = fs::remove_dir_all(&source);
    result
}

fn ask(source: &Path, linked: &[PathBuf], tool: &Path) -> Result<Vec<String>, String> {
    let debian = source.join("debian");
    let said = |error| format!("{}: {error}", debian.display());
    fs::create_dir_all(&debian).map_err(said)?;
    fs::write(
        debian.join("control"),
        "Source: application\n\nPackage: application\nArchitecture: any\n",
    )
    .map_err(said)?;
    let output = Command::new(tool)
        .arg("-O")
        .args(linked.iter().map(|path| {
            let mut option = std::ffi::OsString::from("-e");
            option.push(path);
            option
        }))
        .current_dir(source)
        .output()
        .map_err(|error| {
            format!(
                "cannot run {} to name the packages the programs need: {error} \
                 (it is in the package dpkg-dev)",
                tool.display()
            )
        })?;
    let messages = String::from_utf8_lossy(&output.stderr);
    if !output.status.success() {
        return Err(format!(
            "{} cannot name the packages the programs need:\n{}",
            tool.display(),
            messages.trim_end()
        ));
    }
    eprint!("{messages}");
    Ok(depends_of(&String::from_utf8_lossy(&output.stdout)))
}

/// The entries of the `shlibs:Depends=` line the tool prints.
fn depends_of(printed: &str) -> Vec<String> {
    printed
        .lines()
        .filter_map(|line| line.strip_prefix("shlibs:Depends="))
        .flat_map(|list| list.split(','))
        .map(|package| package.trim().to_owned())
        .filter(|package| !package.is_empty())
        .collect()
}

fn is_elf(path: &Path) -> std::io::Result<bool> {
    let mut start = Vec::new();
    fs::File::open(path)?.take(4).read_to_end(&mut start)?;
    Ok(start == b"\x7fELF")
}
