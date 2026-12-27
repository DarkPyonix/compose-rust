//! End-to-end tests for `compose-rust-preview`: discovery, PNG export, `--compare` and `--check`.
//!
//! The tests marked `ignore` run the tool on a real crate and look at what the renderer drew, so
//! they need the renderer of this checkout and not the stand-in the other tests link. The desktop
//! renderer jobs run them with `--ignored`, against the renderer they have just built.

use compose_rust::preview::{PreviewPicture, PreviewSize, preview_filename};
use compose_rust::tokens::DESIGN_TOKENS;
use compose_rust::{ColorRole, ColorScheme, DesignSystem};
use compose_rust_preview::discover::{discover_in_crate, matches_glob};
use compose_rust_preview::image_cmp::{RgbaImage, compare_pngs, read_png_rgba, write_png};
use compose_rust_preview::render::{ExportRequest, write_preview_png};
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicU64, Ordering};

fn temp_dir(tag: &str) -> PathBuf {
    static NEXT: AtomicU64 = AtomicU64::new(1);
    let n = NEXT.fetch_add(1, Ordering::Relaxed);
    let dir = std::env::temp_dir().join(format!(
        "compose-rust-preview-test-{}-{}-{n}",
        std::process::id(),
        tag
    ));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

fn request(size: PreviewSize, scale: f32, at_ms: Option<u32>) -> ExportRequest {
    ExportRequest {
        id: "demo::ui::home".to_string(),
        size,
        scale,
        scheme: ColorScheme::Light,
        system: DesignSystem::Material3,
        at_ms,
    }
}

#[test]
fn fr54_export_size_follows_size_and_scale() {
    let cases = [
        (PreviewSize::Desktop, 1.0, (1440, 900)),
        (PreviewSize::Desktop, 2.0, (2880, 1800)),
        (PreviewSize::Laptop, 1.0, (1024, 768)),
        (PreviewSize::Tablet, 1.0, (768, 1024)),
        (PreviewSize::Phone, 1.0, (390, 844)),
        (PreviewSize::Custom(640, 480), 2.0, (1280, 960)),
    ];
    for (size, scale, pixels) in cases {
        assert_eq!(size.pixel_dimensions(scale), pixels);
    }
}

#[test]
fn fr54_a_png_holds_the_picture_and_what_it_is_of() {
    let out = temp_dir("png");
    let req = request(PreviewSize::Custom(2, 1), 1.0, None);
    let picture = PreviewPicture {
        width_px: 2,
        height_px: 1,
        at_ms: 0,
        rgba: vec![255, 0, 0, 255, 0, 0, 255, 128],
    };
    let path = write_preview_png(&req, &picture, &out).unwrap();
    assert_eq!(path, out.join("demo.ui.home@2x1@1x-light-material3.png"));
    let read = read_png_rgba(&path).unwrap();
    assert_eq!((read.width, read.height), (2, 1));
    assert_eq!(read.pixels, picture.rgba);
    let bytes = fs::read(&path).unwrap();
    for text in ["demo::ui::home", "2x1", "light", "material3"] {
        assert!(
            bytes.windows(text.len()).any(|w| w == text.as_bytes()),
            "the PNG does not say `{text}`"
        );
    }
    write_preview_png(&req, &picture, &out).unwrap();
    assert_eq!(fs::read(&path).unwrap(), bytes);
    let _ = fs::remove_dir_all(&out);
}

#[test]
fn fr54_only_a_picture_nobody_timed_can_be_cut_off() {
    let at = |at_ms| PreviewPicture {
        width_px: 0,
        height_px: 0,
        at_ms,
        rgba: Vec::new(),
    };
    let settles = request(PreviewSize::Phone, 1.0, None);
    assert!(!settles.was_cut_off(&at(496)));
    assert!(settles.was_cut_off(&at(10_000)));
    assert!(!request(PreviewSize::Phone, 1.0, Some(10_000)).was_cut_off(&at(10_000)));
}

#[test]
fn fr54_previews_are_found_in_the_source() {
    let root = temp_dir("offline_crate");
    fs::create_dir_all(root.join("src")).unwrap();
    fs::write(
        root.join("src/lib.rs"),
        r#"
            #[Preview(name = "Home", sizes = [Desktop, Phone], schemes = [Light, Dark])]
            fn home_preview(ctx: &PreviewContext) {}
        "#,
    )
    .unwrap();
    let found = discover_in_crate(&root, "offline-app").unwrap();
    assert_eq!(found.len(), 1);
    assert_eq!(found[0].id, "offline_app::home_preview");
    assert_eq!(found[0].name, "Home");
    assert!(matches_glob("offline_app::*", &found[0].id));
    let _ = fs::remove_dir_all(&root);
}

#[test]
fn fr54_compare_and_check() {
    let dir = temp_dir("compare");
    let a = dir.join("a.png");
    let b = dir.join("b.png");
    let c = dir.join("c.png");
    let side = dir.join("a.side.png");
    let diff = dir.join("a.diff.png");

    let mut px_a = vec![100u8; 4 * 4 * 4];
    for i in 0..16 {
        px_a[i * 4 + 3] = 255;
    }
    let mut px_b = px_a.clone();
    px_b[0] = 200; // 1 pixel differs out of 16

    write_png(&a, 4, 4, &px_a, &[]).unwrap();
    write_png(&b, 4, 4, &px_b, &[]).unwrap();
    write_png(&c, 8, 4, &[255u8; 8 * 4 * 4], &[]).unwrap();

    // Same size, 1 pixel differs: writes .side.png (8x4) and .diff.png (4x4).
    let res = compare_pngs(&a, &b, Some(&side), Some(&diff)).unwrap();
    assert_eq!(res.diff_pixels, 1);
    assert_eq!(res.total_pixels, 16);
    let side_img = read_png_rgba(&side).unwrap();
    assert_eq!((side_img.width, side_img.height), (8, 4));
    assert!(diff.is_file());

    // Size mismatch: fails naming both dimensions without scaling.
    let err = compare_pngs(&a, &c, None, None).unwrap_err();
    assert!(
        err.contains("4x4") && err.contains("8x4"),
        "unexpected error: {err}"
    );
    let _ = fs::remove_dir_all(&dir);
}

/// `compose-rust-preview export` in `crate_dir`, with no display to open a window on.
fn export_command(crate_dir: &Path, out: &Path, arguments: &[&str]) -> Command {
    let mut command = Command::new(env!("CARGO_BIN_EXE_compose-rust-preview"));
    command
        .arg("export")
        .args(arguments)
        .arg("--out")
        .arg(out)
        .current_dir(crate_dir)
        .env_remove("DISPLAY")
        .env_remove("WAYLAND_DISPLAY");
    command
}

/// Runs it, and gives back what it said on standard error.
fn export(crate_dir: &Path, out: &Path, arguments: &[&str]) -> String {
    let run = export_command(crate_dir, out, arguments).output().unwrap();
    let said = String::from_utf8_lossy(&run.stderr).into_owned();
    assert!(run.status.success(), "the export failed:\n{said}");
    said
}

fn exported(
    out: &Path,
    id: &str,
    size: PreviewSize,
    scheme: ColorScheme,
    system: DesignSystem,
) -> PathBuf {
    out.join(preview_filename(id, size, 1.0, scheme, system))
}

fn background(system: DesignSystem, scheme: ColorScheme) -> [u8; 4] {
    let argb = DESIGN_TOKENS[system as usize - 1]
        .color(ColorRole::Background, scheme)
        .to_argb();
    let [a, r, g, b] = argb.to_be_bytes();
    [r, g, b, a]
}

fn last_pixel(image: &RgbaImage) -> &[u8] {
    &image.pixels[image.pixels.len() - 4..]
}

const STILL: &str = "compose_rust_preview::self_previews::still_preview";
const ENDLESS: &str = "compose_rust_preview::self_previews::endless_preview";

/// The previews the tool has of its own, which stand still and never stand still.
fn own_crate() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
}

#[test]
#[ignore = "needs a renderer that draws: the desktop renderer jobs run it"]
fn fr54_export_scheme_and_system_flags() {
    let out = temp_dir("scheme_system");
    let phone = PreviewSize::Phone;
    let mut pictures = Vec::new();
    for (flag, system) in [
        ("material3", DesignSystem::Material3),
        ("cupertino", DesignSystem::Cupertino),
    ] {
        export(
            &own_crate(),
            &out,
            &["--preview", STILL, "--scheme", "both", "--system", flag],
        );
        for scheme in [ColorScheme::Light, ColorScheme::Dark] {
            let image = read_png_rgba(&exported(&out, STILL, phone, scheme, system)).unwrap();
            assert_eq!((image.width, image.height), (390, 844));
            assert_eq!(
                last_pixel(&image),
                background(system, scheme),
                "the background of {system:?} {scheme:?}"
            );
            assert!(
                image
                    .pixels
                    .chunks_exact(4)
                    .any(|px| px != last_pixel(&image)),
                "the text of {system:?} {scheme:?} was not drawn"
            );
            pictures.push(image.pixels);
        }
    }
    assert_ne!(pictures[0], pictures[1], "light and dark must differ");
    let _ = fs::remove_dir_all(&out);
}

#[test]
#[ignore = "needs a renderer that draws: the desktop renderer jobs run it"]
fn fr54_export_uses_a_virtual_clock() {
    let out = temp_dir("clock");
    let png = exported(
        &out,
        ENDLESS,
        PreviewSize::Phone,
        ColorScheme::Light,
        DesignSystem::Material3,
    );
    let take = |moment: Option<&str>| {
        let mut arguments = vec!["--preview", ENDLESS, "--system", "material3"];
        if let Some(ms) = moment {
            arguments.extend(["--at-ms", ms]);
        }
        let said = export(&own_crate(), &out, &arguments);
        (fs::read(&png).unwrap(), said.contains("still moving"))
    };
    let (at_250, warned) = take(Some("250"));
    assert!(!warned, "a moment that was asked for is not a cut");
    assert_eq!(
        at_250,
        take(Some("250")).0,
        "the same moment, the same bytes"
    );
    assert_ne!(
        at_250,
        take(Some("500")).0,
        "it moves between 250 and 500 ms"
    );
    let (cut, warned) = take(None);
    assert!(
        warned,
        "an animation that never ends is drawn at the limit, and that is said"
    );
    assert_eq!(cut, take(None).0);
    let _ = fs::remove_dir_all(&out);
}

#[test]
#[ignore = "needs a renderer that draws: the desktop renderer jobs run it"]
fn fr54_export_is_byte_identical() {
    let take = |tag| {
        let out = temp_dir(tag);
        export(
            &own_crate(),
            &out,
            &["--preview", STILL, "--scheme", "dark", "--system", "fluent"],
        );
        let png = exported(
            &out,
            STILL,
            PreviewSize::Phone,
            ColorScheme::Dark,
            DesignSystem::Fluent,
        );
        let bytes = fs::read(png).unwrap();
        let _ = fs::remove_dir_all(&out);
        bytes
    };
    assert_eq!(take("same1"), take("same2"));
}

/// Text in a font set aside with `lazy_asset` is drawn, and as it is in the same font registered.
#[test]
#[ignore = "needs a renderer that draws: the desktop renderer jobs run it"]
fn fr54_export_draws_text_in_a_font_set_aside() {
    let out = temp_dir("late_font");
    let take = |id: &str| {
        export(
            &own_crate(),
            &out,
            &[
                "--preview",
                id,
                "--scheme",
                "light",
                "--system",
                "material3",
            ],
        );
        let png = exported(
            &out,
            id,
            PreviewSize::Phone,
            ColorScheme::Light,
            DesignSystem::Material3,
        );
        read_png_rgba(&png).unwrap()
    };
    let registered = take("compose_rust_preview::self_previews::registered_font_preview");
    let late = take("compose_rust_preview::self_previews::late_font_preview");
    assert!(
        registered
            .pixels
            .chunks_exact(4)
            .any(|px| px != last_pixel(&registered)),
        "the text in the registered font was not drawn"
    );
    assert!(
        late.pixels == registered.pixels,
        "the text in the font set aside is drawn differently"
    );
    let _ = fs::remove_dir_all(&out);
}

/// A sample application's own screen, with no display to open a window on.
#[test]
#[ignore = "needs a renderer that draws: the desktop renderer jobs run it"]
fn fr54_export_runs_without_a_display() {
    let out = temp_dir("sample");
    export(
        &own_crate().join("../samples/minimal"),
        &out,
        &[
            "--size",
            "Phone",
            "--scheme",
            "light",
            "--system",
            "material3",
        ],
    );
    let png = exported(
        &out,
        "sample_minimal::minimal_preview",
        PreviewSize::Phone,
        ColorScheme::Light,
        DesignSystem::Material3,
    );
    let image = read_png_rgba(&png).unwrap();
    let drawn = image
        .pixels
        .chunks_exact(4)
        .filter(|px| *px != last_pixel(&image))
        .count();
    assert!(drawn > 1000, "only {drawn} pixels are not the background");
    let _ = fs::remove_dir_all(&out);
}

/// Cargo is told to stay offline and every proxy points at a port nobody answers on, so a build
/// or an export that reached for the network would fail. On Linux the job runs all of these
/// tests where there is no network interface at all.
#[test]
#[ignore = "needs a renderer that draws: the desktop renderer jobs run it"]
fn fr54_preview_runs_without_network() {
    let out = temp_dir("offline");
    let nobody = "http://127.0.0.1:9";
    let run = export_command(&own_crate(), &out, &["--preview", STILL])
        .env("CARGO_NET_OFFLINE", "true")
        .env("HTTP_PROXY", nobody)
        .env("HTTPS_PROXY", nobody)
        .env("ALL_PROXY", nobody)
        .output()
        .unwrap();
    assert!(
        run.status.success(),
        "{}",
        String::from_utf8_lossy(&run.stderr)
    );
    let _ = fs::remove_dir_all(&out);
}
