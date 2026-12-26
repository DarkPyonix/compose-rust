//! The programs a `.deb` or an `.rpm` installs in `/usr/bin`.

use std::fs;
use std::path::{Path, PathBuf};

/// The programs of `payload` by their installed names, the application's own (`exec`) first.
///
/// `payload` is the compiled executable, or a folder with it and the other programs the
/// application starts from beside itself. Everything in the folder is installed or refused:
/// a program left out is found only when the installed application cannot start it.
pub fn programs(payload: &Path, exec: &str) -> Result<Vec<(String, PathBuf)>, String> {
    if payload.is_file() {
        return Ok(vec![(exec.to_string(), payload.to_path_buf())]);
    }
    if !payload.is_dir() {
        return Err(format!("the payload {} does not exist", payload.display()));
    }
    let main = payload.join(exec);
    if !main.is_file() {
        return Err(format!(
            "the payload directory {} has no {exec} at its top level",
            payload.display()
        ));
    }
    let unreadable = |error| format!("{}: {error}", payload.display());
    let mut others = Vec::new();
    let mut left_out = Vec::new();
    for entry in fs::read_dir(payload).map_err(unreadable)? {
        let path = entry.map_err(unreadable)?.path();
        let name = path
            .file_name()
            .unwrap_or_default()
            .to_string_lossy()
            .into_owned();
        if name == exec {
            continue;
        }
        if is_program(&path, &name) {
            others.push((name, path));
        } else {
            left_out.push(name);
        }
    }
    if !left_out.is_empty() {
        left_out.sort();
        return Err(format!(
            "the payload directory {} holds what is not a program to install in /usr/bin: {}",
            payload.display(),
            left_out.join(", ")
        ));
    }
    others.sort();
    let mut found = vec![(exec.to_string(), main)];
    found.extend(others);
    Ok(found)
}

/// An executable file that is no shared library, with a name an RPM spec takes as it is.
fn is_program(path: &Path, name: &str) -> bool {
    let plain = name
        .chars()
        .all(|c| c.is_ascii_alphanumeric() || "._+-".contains(c));
    let library = name.ends_with(".so") || name.contains(".so.");
    plain && !library && path.is_file() && is_executable(path)
}

#[cfg(unix)]
fn is_executable(path: &Path) -> bool {
    use std::os::unix::fs::PermissionsExt;
    fs::metadata(path).is_ok_and(|m| m.permissions().mode() & 0o111 != 0)
}

/// Another system keeps no such mark, so a file of the folder counts as a program.
#[cfg(not(unix))]
fn is_executable(_path: &Path) -> bool {
    true
}
