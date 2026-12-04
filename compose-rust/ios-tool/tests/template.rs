//! The template the tool carries is the fork's, as the repository pins it.

#[test]
fn fr94_the_tool_template_is_the_pinned_copy() {
    let pinned = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../scripts/packaging-templates/templates/ios-Info.plist.in");
    // The published crate has no repository around it; the check belongs to a checkout.
    let Ok(pinned) = std::fs::read(&pinned) else {
        return;
    };
    assert_eq!(
        compose_rust_ios::plist::TEMPLATE.as_bytes(),
        pinned.as_slice(),
        "compose-rust/ios-tool/templates/ios-Info.plist.in differs from the pinned copy of the fork's template: copy scripts/packaging-templates/templates/ios-Info.plist.in over it"
    );
}

#[test]
fn fr94_the_tool_is_released_with_the_crate() {
    let manifest = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../Cargo.toml");
    let Ok(text) = std::fs::read_to_string(&manifest) else {
        return;
    };
    let version = text
        .lines()
        .find_map(|l| l.strip_prefix("version = \""))
        .and_then(|v| v.strip_suffix('"'))
        .expect("compose-rust/Cargo.toml states a version");
    assert_eq!(
        env!("CARGO_PKG_VERSION"),
        version,
        "compose-rust-ios downloads the renderer of the compose-rust version an application pins and is released with it: set compose-rust/ios-tool/Cargo.toml to {version}"
    );
}
