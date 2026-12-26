//! The bundle's `Info.plist`.
//!
//! The text comes from the Compose fork's template, `extended/packaging/templates/
//! ios-Info.plist.in`, which this crate carries byte for byte (a published crate cannot
//! read the repository's pinned copy). The template is filled first, each value escaped
//! for XML; then this only adds: the device families inside the array the template leaves
//! empty, and keys the template does not have. Nothing the template rendered is changed or
//! dropped. The same input always gives the same bytes.

use crate::args::Target;
use crate::config::AppConfig;

/// The fork's iOS template.
pub const TEMPLATE: &str = include_str!("../templates/ios-Info.plist.in");

const DEVICE_FAMILY_SLOT: &str = "<key>UIDeviceFamily</key>\n  <array></array>";
const END: &str = "</dict>\n</plist>";

/// What the plist needs beyond the configuration.
#[derive(Debug, Clone)]
pub struct PlistFacts<'a> {
    pub config: &'a AppConfig,
    pub executable: &'a str,
    pub target: Target,
    /// Whether `actool` made `Assets.car` and the icon files.
    pub has_icon: bool,
    /// The launch storyboard's name inside the bundle, without `.storyboardc`.
    pub launch_storyboard: Option<&'a str>,
}

pub fn escape(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    for c in value.chars() {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&apos;"),
            c => out.push(c),
        }
    }
    out
}

/// Fills `{{placeholder}}`s. A placeholder left over is an error, because the template
/// asked for something the tool does not know.
pub fn fill(template: &str, values: &[(&str, String)]) -> Result<String, String> {
    let mut text = template.to_owned();
    for (name, value) in values {
        text = text.replace(&format!("{{{{{name}}}}}"), &escape(value));
    }
    if let Some(start) = text.find("{{") {
        let end = text[start..]
            .find("}}")
            .map(|e| start + e + 2)
            .unwrap_or(text.len());
        return Err(format!(
            "the Info.plist template has a placeholder this tool does not fill: {}",
            &text[start..end]
        ));
    }
    Ok(text)
}

pub fn render(facts: &PlistFacts<'_>) -> Result<String, String> {
    render_template(TEMPLATE, facts)
}

pub fn render_template(template: &str, facts: &PlistFacts<'_>) -> Result<String, String> {
    let config = facts.config;
    let filled = fill(
        template,
        &[
            ("display_name", config.display_name.clone()),
            ("executable", facts.executable.to_owned()),
            ("identifier", config.identifier.clone()),
            ("name", config.name.clone()),
            ("version", config.version.clone()),
            ("ios_platform", facts.target.plist_platform().to_owned()),
            ("build", config.build_number.clone()),
            ("min_ios", config.minimum_os.clone()),
        ],
    )?;

    if !filled.contains(DEVICE_FAMILY_SLOT) {
        return Err("the Info.plist template no longer leaves UIDeviceFamily's array empty for the tool to fill".into());
    }
    let families: String = config
        .device_family
        .iter()
        .map(|f| format!("<integer>{f}</integer>"))
        .collect();
    let filled = filled.replacen(
        DEVICE_FAMILY_SLOT,
        &format!("<key>UIDeviceFamily</key>\n  <array>{families}</array>"),
        1,
    );

    let mut additions = String::new();
    if facts.has_icon {
        additions.push_str(&icons_entry("CFBundleIcons", &["AppIcon60x60"]));
        additions.push_str(&icons_entry(
            "CFBundleIcons~ipad",
            &["AppIcon60x60", "AppIcon76x76"],
        ));
    }
    if let Some(name) = facts.launch_storyboard {
        additions.push_str(&format!(
            "  <key>UILaunchStoryboardName</key><string>{}</string>\n",
            escape(name)
        ));
    }
    if facts.target == Target::Device {
        additions.push_str(
            "  <key>UIRequiredDeviceCapabilities</key>\n  <array><string>arm64</string></array>\n",
        );
    }

    let end = filled
        .rfind(END)
        .ok_or("the Info.plist template does not end with </dict></plist>")?;
    Ok(format!("{}{}{}", &filled[..end], additions, &filled[end..]))
}

fn icons_entry(key: &str, files: &[&str]) -> String {
    let files: String = files
        .iter()
        .map(|f| format!("<string>{f}</string>"))
        .collect();
    format!(
        "  <key>{key}</key>\n  <dict>\n    <key>CFBundlePrimaryIcon</key>\n    <dict>\n      <key>CFBundleIconFiles</key>\n      <array>{files}</array>\n      <key>CFBundleIconName</key><string>AppIcon</string>\n    </dict>\n  </dict>\n"
    )
}

/// The value of a `<key>` in an XML plist, when it is a `<string>`. Enough for the bundle
/// identifier and the executable of a bundle this tool did not write, as long as its
/// plist is XML; `run` falls back to `plutil` for a binary one.
pub fn string_value(plist: &str, key: &str) -> Option<String> {
    let marker = format!("<key>{key}</key>");
    let after = &plist[plist.find(&marker)? + marker.len()..];
    let after = after.trim_start();
    let rest = after.strip_prefix("<string>")?;
    let value = &rest[..rest.find("</string>")?];
    Some(
        value
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&"),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::Signing;

    fn config() -> AppConfig {
        AppConfig {
            name: "Academic".into(),
            display_name: "Drums & Co".into(),
            identifier: "dev.example.academic".into(),
            version: "1.2.0".into(),
            build_number: "7".into(),
            minimum_os: "15.0".into(),
            device_family: vec![1, 2],
            icon: None,
            launch_screen: None,
            signing: Signing::default(),
        }
    }

    fn facts<'a>(config: &'a AppConfig, target: Target, has_icon: bool) -> PlistFacts<'a> {
        PlistFacts {
            config,
            executable: "sample-academic",
            target,
            has_icon,
            launch_storyboard: None,
        }
    }

    #[test]
    fn fr94_info_plist_has_every_required_key() {
        let config = config();
        let plist = render(&facts(&config, Target::Device, true)).unwrap();
        for (key, value) in [
            ("CFBundleExecutable", "<string>sample-academic</string>"),
            (
                "CFBundleIdentifier",
                "<string>dev.example.academic</string>",
            ),
            ("CFBundleName", "<string>Academic</string>"),
            ("CFBundleDisplayName", "<string>Drums &amp; Co</string>"),
            ("CFBundleShortVersionString", "<string>1.2.0</string>"),
            ("CFBundleVersion", "<string>7</string>"),
            ("CFBundlePackageType", "<string>APPL</string>"),
            ("LSRequiresIPhoneOS", "<true/>"),
            ("MinimumOSVersion", "<string>15.0</string>"),
            (
                "UIDeviceFamily",
                "<array><integer>1</integer><integer>2</integer></array>",
            ),
            ("UILaunchScreen", "<dict></dict>"),
            ("CADisableMinimumFrameDurationOnPhone", "<true/>"),
            ("CFBundleIcons", "<dict>"),
            ("CFBundleIcons~ipad", "<dict>"),
            (
                "UIRequiredDeviceCapabilities",
                "<array><string>arm64</string></array>",
            ),
        ] {
            let marker = format!("<key>{key}</key>");
            let at = plist
                .find(&marker)
                .unwrap_or_else(|| panic!("no {key} in\n{plist}"));
            let after = plist[at + marker.len()..].trim_start();
            assert!(after.starts_with(value), "{key} is not {value} in\n{plist}");
        }
        assert!(plist.contains("<string>iPhoneOS</string>"));

        let simulator = render(&facts(&config, Target::Simulator, false)).unwrap();
        assert!(simulator.contains("<string>iPhoneSimulator</string>"));
        assert!(!simulator.contains("UIRequiredDeviceCapabilities"));
        assert!(!simulator.contains("CFBundleIcons"));
    }

    #[test]
    fn fr94_info_plist_is_deterministic() {
        let config = config();
        let a = render(&facts(&config, Target::Simulator, true)).unwrap();
        let b = render(&facts(&config, Target::Simulator, true)).unwrap();
        assert_eq!(a.as_bytes(), b.as_bytes());
    }

    #[test]
    fn fr94_the_plist_is_the_template_filled_then_added_to() {
        let config = config();
        let plist = render(&facts(&config, Target::Device, true)).unwrap();
        // Every line the template renders is still there, in order.
        let filled = fill(
            TEMPLATE,
            &[
                ("display_name", config.display_name.clone()),
                ("executable", "sample-academic".into()),
                ("identifier", config.identifier.clone()),
                ("name", config.name.clone()),
                ("version", config.version.clone()),
                ("ios_platform", "iPhoneOS".into()),
                ("build", config.build_number.clone()),
                ("min_ios", config.minimum_os.clone()),
            ],
        )
        .unwrap();
        let mut from = 0;
        for line in filled.lines() {
            let line = if line.trim() == "<array></array>" {
                "<array>"
            } else {
                line
            };
            let at = plist[from..]
                .find(line.trim())
                .unwrap_or_else(|| panic!("the template line {line:?} is gone from\n{plist}"));
            from += at;
        }
    }

    #[test]
    fn fr94_an_unfilled_placeholder_is_an_error() {
        let config = config();
        let template = TEMPLATE.replace(
            "<plist version=\"1.0\">",
            "<plist version=\"{{plist_version}}\">",
        );
        let error =
            render_template(&template, &facts(&config, Target::Simulator, false)).unwrap_err();
        assert!(error.contains("{{plist_version}}"), "{error}");
    }

    #[test]
    fn fr95_string_values_are_read_back() {
        let config = config();
        let plist = render(&facts(&config, Target::Simulator, false)).unwrap();
        assert_eq!(
            string_value(&plist, "CFBundleIdentifier").as_deref(),
            Some("dev.example.academic")
        );
        assert_eq!(
            string_value(&plist, "CFBundleDisplayName").as_deref(),
            Some("Drums & Co")
        );
        assert_eq!(string_value(&plist, "Nope"), None);
    }
}
