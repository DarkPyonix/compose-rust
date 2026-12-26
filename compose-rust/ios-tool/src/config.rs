//! What an iOS bundle says about an application, read from its `Dioxus.toml`.
//!
//! The file is dx's, and so are `[application] name` and the `[bundle]` table every
//! platform shares. What only iOS needs goes in an `[ios]` table:
//!
//! ```toml
//! [ios]
//! minimum_os = "15.0"          # the lowest the renderer is linked for, and the default
//! device_family = [1, 2]       # 1 iPhone, 2 iPad
//! display_name = "Academic"    # under the home screen icon; default [application] name
//! build_number = "1"           # CFBundleVersion
//! icon = "icons/ios.png"       # one 1024 by 1024 PNG; default the first PNG of [bundle] icon
//! launch_screen = "Launch.storyboardc"
//! signing_identity = "Apple Distribution: Example (TEAMID)"
//! provisioning_profile = "ios/App.mobileprovision"
//! entitlements = "ios/App.entitlements"
//! ```
//!
//! Every path is relative to the directory of the `Dioxus.toml`. Everything is checked
//! here, before the tool writes a single file, and every refusal names the key to set.

use std::fmt;
use std::path::{Path, PathBuf};

use crate::args::Target;

/// The lowest iOS the renderer is linked for. A bundle that claims less would install on
/// a system the renderer cannot start on.
pub const MINIMUM_OS_FLOOR: (u32, u32) = (15, 0);

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ConfigError(pub String);

impl fmt::Display for ConfigError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for ConfigError {}

fn refuse<T>(message: impl Into<String>) -> Result<T, ConfigError> {
    Err(ConfigError(message.into()))
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct Signing {
    pub identity: Option<String>,
    pub provisioning_profile: Option<PathBuf>,
    pub entitlements: Option<PathBuf>,
}

/// Everything the bundle needs, checked.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AppConfig {
    pub name: String,
    pub display_name: String,
    pub identifier: String,
    pub version: String,
    pub build_number: String,
    pub minimum_os: String,
    pub device_family: Vec<u8>,
    pub icon: Option<PathBuf>,
    pub launch_screen: Option<PathBuf>,
    pub signing: Signing,
}

/// What the crate's `Cargo.toml` contributes when `Dioxus.toml` is silent.
#[derive(Debug, Clone, Default)]
pub struct CrateFacts {
    pub package_name: String,
    /// `None` when the version is inherited from a workspace and has to be asked of cargo.
    pub version: Option<String>,
}

fn table<'a>(root: &'a toml::Table, name: &str) -> Result<Option<&'a toml::Table>, ConfigError> {
    match root.get(name) {
        None => Ok(None),
        Some(toml::Value::Table(t)) => Ok(Some(t)),
        Some(_) => refuse(format!("[{name}] in Dioxus.toml has to be a table")),
    }
}

fn string(
    table: Option<&toml::Table>,
    section: &str,
    key: &str,
) -> Result<Option<String>, ConfigError> {
    match table.and_then(|t| t.get(key)) {
        None => Ok(None),
        Some(toml::Value::String(s)) => Ok(Some(s.clone())),
        Some(_) => refuse(format!(
            "[{section}] {key} in Dioxus.toml has to be a string"
        )),
    }
}

/// Reads the `[package]` name and version of a `Cargo.toml`.
pub fn crate_facts(cargo_toml: &str) -> Result<CrateFacts, ConfigError> {
    let root: toml::Table = toml::from_str(cargo_toml)
        .map_err(|e| ConfigError(format!("Cargo.toml does not parse: {e}")))?;
    let package = match root.get("package") {
        Some(toml::Value::Table(t)) => t,
        _ => {
            return refuse(
                "Cargo.toml has no [package]: pass --manifest-path the application crate's own Cargo.toml, not a workspace's",
            );
        }
    };
    let package_name = match package.get("name") {
        Some(toml::Value::String(s)) => s.clone(),
        _ => return refuse("Cargo.toml has no [package] name"),
    };
    let version = match package.get("version") {
        Some(toml::Value::String(s)) => Some(s.clone()),
        _ => None,
    };
    Ok(CrateFacts {
        package_name,
        version,
    })
}

/// Reads and checks `Dioxus.toml`. `dir` is the directory it is in; `crate_version` is
/// the crate's version when `[bundle] version` is not set.
pub fn read(dioxus_toml: &str, dir: &Path, facts: &CrateFacts) -> Result<AppConfig, ConfigError> {
    let root: toml::Table = toml::from_str(dioxus_toml)
        .map_err(|e| ConfigError(format!("Dioxus.toml does not parse: {e}")))?;
    let application = table(&root, "application")?;
    let bundle = table(&root, "bundle")?;
    let ios = table(&root, "ios")?;

    let name =
        string(application, "application", "name")?.unwrap_or_else(|| facts.package_name.clone());
    if name.trim().is_empty() {
        return refuse(
            "[application] name in Dioxus.toml is empty: set it to the application's name",
        );
    }
    let display_name = string(ios, "ios", "display_name")?.unwrap_or_else(|| name.clone());

    let identifier = match string(bundle, "bundle", "identifier")? {
        Some(id) => id,
        None => {
            return refuse(
                "Dioxus.toml has no [bundle] identifier: set it to a reverse-DNS id such as \"com.example.app\"",
            );
        }
    };
    check_identifier(&identifier)?;

    let version = match string(bundle, "bundle", "version")? {
        Some(v) => v,
        None => match &facts.version {
            Some(v) => v.clone(),
            None => {
                return refuse(
                    "the crate's version is inherited from its workspace: set [bundle] version in Dioxus.toml",
                );
            }
        },
    };
    check_version(&version, "[bundle] version", "CFBundleShortVersionString")?;

    let build_number = string(ios, "ios", "build_number")?.unwrap_or_else(|| "1".to_owned());
    check_version(&build_number, "[ios] build_number", "CFBundleVersion")?;

    let minimum_os = string(ios, "ios", "minimum_os")?.unwrap_or_else(|| "15.0".to_owned());
    check_minimum_os(&minimum_os)?;

    let device_family = match ios.and_then(|t| t.get("device_family")) {
        None => vec![1, 2],
        Some(toml::Value::Array(items)) => {
            let mut family = Vec::new();
            for item in items {
                match item {
                    toml::Value::Integer(1) => family.push(1u8),
                    toml::Value::Integer(2) => family.push(2u8),
                    other => {
                        return refuse(format!(
                            "[ios] device_family holds {other:?}: it takes 1 (iPhone) and 2 (iPad)"
                        ));
                    }
                }
            }
            family.sort_unstable();
            family.dedup();
            if family.is_empty() {
                return refuse("[ios] device_family is empty: give it [1], [2] or [1, 2]");
            }
            family
        }
        Some(_) => return refuse("[ios] device_family has to be an array such as [1, 2]"),
    };

    let icon = match string(ios, "ios", "icon")? {
        Some(path) => Some(("[ios] icon", dir.join(path))),
        None => match bundle.and_then(|t| t.get("icon")) {
            Some(toml::Value::Array(items)) => items
                .iter()
                .filter_map(|i| i.as_str())
                .find(|p| p.to_ascii_lowercase().ends_with(".png"))
                .map(|p| ("[bundle] icon", dir.join(p))),
            _ => None,
        },
    };
    let icon = match icon {
        Some((key, path)) => {
            check_icon(&path, key)?;
            Some(path)
        }
        None => None,
    };

    let launch_screen = match string(ios, "ios", "launch_screen")? {
        Some(path) => {
            let path = dir.join(path);
            if path.extension().and_then(|e| e.to_str()) != Some("storyboardc") {
                return refuse(format!(
                    "[ios] launch_screen is {}: it names a compiled storyboard, a .storyboardc directory (ibtool --compile makes one)",
                    path.display()
                ));
            }
            if !path.is_dir() {
                return refuse(format!(
                    "[ios] launch_screen names {}, which does not exist",
                    path.display()
                ));
            }
            Some(path)
        }
        None => None,
    };

    let signing = Signing {
        identity: string(ios, "ios", "signing_identity")?,
        provisioning_profile: string(ios, "ios", "provisioning_profile")?.map(|p| dir.join(p)),
        entitlements: string(ios, "ios", "entitlements")?.map(|p| dir.join(p)),
    };
    for (key, path) in [
        ("[ios] provisioning_profile", &signing.provisioning_profile),
        ("[ios] entitlements", &signing.entitlements),
    ] {
        if let Some(path) = path {
            if !path.is_file() {
                return refuse(format!(
                    "{key} names {}, which does not exist",
                    path.display()
                ));
            }
        }
    }

    Ok(AppConfig {
        name,
        display_name,
        identifier,
        version,
        build_number,
        minimum_os,
        device_family,
        icon,
        launch_screen,
        signing,
    })
}

/// What a build for `target` still needs that the configuration does not have. A device
/// build signs with an identity and a profile unless a sign command does it instead.
pub fn check_signing(
    config: &AppConfig,
    target: Target,
    sign_command: bool,
) -> Result<(), ConfigError> {
    if target == Target::Simulator || sign_command {
        return Ok(());
    }
    if config.signing.identity.is_none() {
        return refuse(
            "a device build is signed by a certificate Apple issued: set [ios] signing_identity in Dioxus.toml (as `security find-identity -v -p codesigning` lists it), or pass --sign-command",
        );
    }
    if config.signing.provisioning_profile.is_none() {
        return refuse(
            "a device build carries a provisioning profile: set [ios] provisioning_profile in Dioxus.toml to the .mobileprovision file, or pass --sign-command",
        );
    }
    Ok(())
}

/// Reverse DNS, as `CFBundleIdentifier` takes it: ASCII letters, digits, `-` and `.`, at
/// least two parts, none empty.
pub fn check_identifier(identifier: &str) -> Result<(), ConfigError> {
    let parts: Vec<&str> = identifier.split('.').collect();
    let well_formed = parts.len() >= 2
        && parts
            .iter()
            .all(|p| !p.is_empty() && p.chars().all(|c| c.is_ascii_alphanumeric() || c == '-'));
    if !well_formed {
        return refuse(format!(
            "[bundle] identifier {identifier:?} is not a bundle identifier: iOS takes ASCII letters, digits, '-' and '.', at least two parts, such as \"com.example.app\""
        ));
    }
    Ok(())
}

/// One to three dot separated whole numbers, which is what both bundle versions take.
pub fn check_version(version: &str, key: &str, plist_key: &str) -> Result<(), ConfigError> {
    let parts: Vec<&str> = version.split('.').collect();
    let well_formed = (1..=3).contains(&parts.len())
        && parts
            .iter()
            .all(|p| !p.is_empty() && p.len() <= 9 && p.chars().all(|c| c.is_ascii_digit()));
    if !well_formed {
        return refuse(format!(
            "{key} is {version:?}, and {plist_key} takes one to three whole numbers separated by dots, such as \"1.2.0\": set {key} in Dioxus.toml"
        ));
    }
    Ok(())
}

fn parse_os(version: &str) -> Option<(u32, u32)> {
    let mut parts = version.split('.');
    let major = parts.next()?.parse().ok()?;
    let minor = match parts.next() {
        Some(p) => p.parse().ok()?,
        None => 0,
    };
    if parts.next().is_some() {
        return None;
    }
    Some((major, minor))
}

pub fn check_minimum_os(version: &str) -> Result<(), ConfigError> {
    match parse_os(version) {
        None => refuse(format!(
            "[ios] minimum_os is {version:?}: write it as major.minor, such as \"15.0\""
        )),
        Some(v) if v < MINIMUM_OS_FLOOR => refuse(format!(
            "[ios] minimum_os is {version}, and the renderer is linked for iOS {}.{}: set [ios] minimum_os to {}.{} or later",
            MINIMUM_OS_FLOOR.0, MINIMUM_OS_FLOOR.1, MINIMUM_OS_FLOOR.0, MINIMUM_OS_FLOOR.1
        )),
        Some(_) => Ok(()),
    }
}

/// The width and height a PNG's header gives, or `None` for something that is not a PNG.
pub fn png_size(bytes: &[u8]) -> Option<(u32, u32)> {
    const SIGNATURE: &[u8] = b"\x89PNG\r\n\x1a\n";
    if bytes.len() < 24 || &bytes[..8] != SIGNATURE || &bytes[12..16] != b"IHDR" {
        return None;
    }
    let width = u32::from_be_bytes(bytes[16..20].try_into().ok()?);
    let height = u32::from_be_bytes(bytes[20..24].try_into().ok()?);
    Some((width, height))
}

fn check_icon(path: &Path, key: &str) -> Result<(), ConfigError> {
    let bytes = match std::fs::read(path) {
        Ok(bytes) => bytes,
        Err(_) => {
            return refuse(format!(
                "{key} names {}, which cannot be read",
                path.display()
            ));
        }
    };
    match png_size(&bytes) {
        Some((1024, 1024)) => Ok(()),
        Some((w, h)) => refuse(format!(
            "{key} names {}, a {w} by {h} PNG: the App Store icon is one 1024 by 1024 PNG, and every other size is made from it; set [ios] icon to one",
            path.display()
        )),
        None => refuse(format!(
            "{key} names {}, which is not a PNG: set [ios] icon to a 1024 by 1024 PNG",
            path.display()
        )),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn facts() -> CrateFacts {
        CrateFacts {
            package_name: "sample-academic".into(),
            version: Some("0.1.0".into()),
        }
    }

    const MINIMAL: &str =
        "[application]\nname = \"Academic\"\n[bundle]\nidentifier = \"dev.example.academic\"\n";

    #[test]
    fn fr94_defaults_come_from_the_application_and_the_crate() {
        let config = read(MINIMAL, Path::new("."), &facts()).unwrap();
        assert_eq!(config.name, "Academic");
        assert_eq!(config.display_name, "Academic");
        assert_eq!(config.identifier, "dev.example.academic");
        assert_eq!(config.version, "0.1.0");
        assert_eq!(config.build_number, "1");
        assert_eq!(config.minimum_os, "15.0");
        assert_eq!(config.device_family, vec![1, 2]);
        assert_eq!(config.icon, None);
        assert_eq!(config.signing, Signing::default());
    }

    #[test]
    fn fr94_the_ios_table_overrides() {
        let text = format!(
            "{MINIMAL}version = \"2.1\"\n[ios]\nminimum_os = \"16.4\"\ndevice_family = [2]\ndisplay_name = \"Drums\"\nbuild_number = \"42\"\nsigning_identity = \"Apple Development\"\n"
        );
        let config = read(&text, Path::new("."), &facts()).unwrap();
        assert_eq!(config.version, "2.1");
        assert_eq!(config.minimum_os, "16.4");
        assert_eq!(config.device_family, vec![2]);
        assert_eq!(config.display_name, "Drums");
        assert_eq!(config.build_number, "42");
        assert_eq!(
            config.signing.identity.as_deref(),
            Some("Apple Development")
        );
    }

    #[test]
    fn fr94_each_refusal_names_its_key() {
        let cases: &[(&str, &str)] = &[
            ("[application]\nname = \"A\"\n", "[bundle] identifier"),
            (
                "[bundle]\nidentifier = \"noperiod\"\n",
                "[bundle] identifier",
            ),
            (
                "[bundle]\nidentifier = \"com.under_score\"\n",
                "[bundle] identifier",
            ),
            (
                "[bundle]\nidentifier = \"com.x\"\nversion = \"1.0.0-beta\"\n",
                "[bundle] version",
            ),
            (
                "[bundle]\nidentifier = \"com.x\"\n[ios]\nbuild_number = \"b1\"\n",
                "[ios] build_number",
            ),
            (
                "[bundle]\nidentifier = \"com.x\"\n[ios]\nminimum_os = \"14.0\"\n",
                "[ios] minimum_os",
            ),
            (
                "[bundle]\nidentifier = \"com.x\"\n[ios]\nminimum_os = \"fifteen\"\n",
                "[ios] minimum_os",
            ),
            (
                "[bundle]\nidentifier = \"com.x\"\n[ios]\ndevice_family = [3]\n",
                "[ios] device_family",
            ),
            (
                "[bundle]\nidentifier = \"com.x\"\n[ios]\ndevice_family = []\n",
                "[ios] device_family",
            ),
            (
                "[bundle]\nidentifier = \"com.x\"\n[ios]\nicon = \"missing.png\"\n",
                "[ios] icon",
            ),
            (
                "[bundle]\nidentifier = \"com.x\"\n[ios]\nlaunch_screen = \"Launch.storyboard\"\n",
                "[ios] launch_screen",
            ),
            (
                "[bundle]\nidentifier = \"com.x\"\n[ios]\nprovisioning_profile = \"none.mobileprovision\"\n",
                "[ios] provisioning_profile",
            ),
        ];
        for (text, key) in cases {
            let error = read(text, Path::new("/nonexistent"), &facts()).unwrap_err();
            assert!(error.0.contains(key), "{text:?} should name {key}: {error}");
        }
    }

    #[test]
    fn fr94_a_workspace_version_has_to_be_stated() {
        let facts = CrateFacts {
            package_name: "x".into(),
            version: None,
        };
        let error = read(MINIMAL, Path::new("."), &facts).unwrap_err();
        assert!(error.0.contains("[bundle] version"));
    }

    #[test]
    fn fr94_device_build_without_identity_names_the_key() {
        let config = read(MINIMAL, Path::new("."), &facts()).unwrap();
        assert!(check_signing(&config, Target::Simulator, false).is_ok());
        assert!(check_signing(&config, Target::Device, true).is_ok());
        let error = check_signing(&config, Target::Device, false).unwrap_err();
        assert!(error.0.contains("[ios] signing_identity"), "{error}");
        let mut with_identity = config.clone();
        with_identity.signing.identity = Some("Apple Distribution".into());
        let error = check_signing(&with_identity, Target::Device, false).unwrap_err();
        assert!(error.0.contains("[ios] provisioning_profile"), "{error}");
        with_identity.signing.provisioning_profile = Some("p.mobileprovision".into());
        assert!(check_signing(&with_identity, Target::Device, false).is_ok());
    }

    #[test]
    fn fr94_the_icon_has_to_be_a_1024_png() {
        let mut header = b"\x89PNG\r\n\x1a\n\0\0\0\rIHDR".to_vec();
        header.extend_from_slice(&1024u32.to_be_bytes());
        header.extend_from_slice(&512u32.to_be_bytes());
        assert_eq!(png_size(&header), Some((1024, 512)));
        assert_eq!(png_size(b"GIF89a"), None);
    }

    #[test]
    fn fr94_crate_facts_read_the_package() {
        let facts = crate_facts("[package]\nname = \"app\"\nversion = \"1.2.3\"\n").unwrap();
        assert_eq!(facts.package_name, "app");
        assert_eq!(facts.version.as_deref(), Some("1.2.3"));
        let facts = crate_facts("[package]\nname = \"app\"\nversion.workspace = true\n").unwrap();
        assert_eq!(facts.version, None);
        assert!(crate_facts("[workspace]\nmembers = []\n").is_err());
    }
}
