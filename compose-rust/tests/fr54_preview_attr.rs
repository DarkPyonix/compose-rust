//! Tests for the `#[Preview]` attribute macro and `compose_rust::preview` runtime types.

mod support;

use compose_rust::preview::{
    DEFAULT_PREVIEW_NOW_UNIX_SECS, PreviewJob, PreviewPicture, format_scale, preview_filename,
    render_to_batch, run_preview_jobs,
};
use compose_rust::{
    ColorScheme, DesignSystem, Preview, PreviewContext, PreviewSize, WindowHeightClass,
    WindowSizeClass,
};

#[Preview]
fn default_preview(ctx: &PreviewContext) {
    assert_eq!(ctx.width_dp(), 1440);
    assert_eq!(ctx.height_dp(), 900);
    assert_eq!(ctx.scheme(), ColorScheme::Light);
    assert_eq!(ctx.scale(), 1.0);
    assert_eq!(ctx.fixture(), None);
    assert_eq!(ctx.now_unix_secs(), DEFAULT_PREVIEW_NOW_UNIX_SECS);
}

#[Preview(
    name = "Counter Matrix",
    sizes = [Desktop, Laptop, Tablet, Phone, "800x600"],
    schemes = [Light, Dark],
    systems = [Material3, Cupertino, Fluent],
    scales = [1.0, 2.0],
    fixture = "demo"
)]
fn matrix_preview(ctx: &PreviewContext) {
    assert_eq!(ctx.fixture(), Some("demo"));
    assert!(ctx.width_dp() > 0 && ctx.height_dp() > 0);
}

#[test]
fn fr54_release_build_has_no_preview_registry() {
    // Calling the annotated functions directly works in normal builds.
    let ctx = PreviewContext::new(
        PreviewSize::Desktop,
        ColorScheme::Light,
        DesignSystem::Material3,
        1.0,
        None,
    );
    default_preview(&ctx);

    let matrix_ctx = PreviewContext::new(
        PreviewSize::Phone,
        ColorScheme::Dark,
        DesignSystem::Cupertino,
        2.0,
        Some("demo"),
    );
    matrix_preview(&matrix_ctx);

    // Without `--cfg compose_rust_preview`, the macro must NOT emit `__COMPOSE_PREVIEW_*`.
    // We verify this by checking that the cfg flag itself is unset in normal test/release builds.
    #[allow(unexpected_cfgs)]
    let preview_cfg_active = cfg!(compose_rust_preview);
    assert!(
        !preview_cfg_active,
        "normal builds must not enable compose_rust_preview registry emission"
    );
}

#[test]
fn fr54_preview_sizes_and_classes_match_spec() {
    assert_eq!(PreviewSize::Desktop.dimensions(), (1440, 900));
    assert_eq!(PreviewSize::Laptop.dimensions(), (1024, 768));
    assert_eq!(PreviewSize::Tablet.dimensions(), (768, 1024));
    assert_eq!(PreviewSize::Phone.dimensions(), (390, 844));
    assert_eq!(PreviewSize::Custom(800, 600).dimensions(), (800, 600));

    assert_eq!(PreviewSize::Desktop.pixel_dimensions(2.0), (2880, 1800));
    assert_eq!(PreviewSize::Phone.pixel_dimensions(1.0), (390, 844));
    assert_eq!(PreviewSize::Desktop.size_class(), WindowSizeClass::Expanded);
    assert_eq!(PreviewSize::Tablet.size_class(), WindowSizeClass::Medium);
    assert_eq!(PreviewSize::Phone.size_class(), WindowSizeClass::Compact);
    assert_eq!(
        PreviewSize::Desktop.height_class(),
        WindowHeightClass::Expanded
    );
    assert_eq!(
        PreviewSize::Laptop.height_class(),
        WindowHeightClass::Medium
    );

    assert_eq!(PreviewSize::parse("Desktop").unwrap(), PreviewSize::Desktop);
    assert_eq!(PreviewSize::parse("phone").unwrap(), PreviewSize::Phone);
    assert_eq!(
        PreviewSize::parse("800x600").unwrap(),
        PreviewSize::Custom(800, 600)
    );
    assert!(PreviewSize::parse("0x600").is_err());
    assert!(PreviewSize::parse("bad").is_err());
}

#[test]
fn fr54_preview_context_is_deterministic_and_formats_filenames() {
    let a = PreviewContext::new(
        PreviewSize::Desktop,
        ColorScheme::Light,
        DesignSystem::Material3,
        1.0,
        Some("demo"),
    );
    let b = PreviewContext::new(
        PreviewSize::Desktop,
        ColorScheme::Light,
        DesignSystem::Material3,
        1.0,
        Some("demo"),
    );
    assert_eq!(a.now_unix_secs(), 1_767_225_600);
    assert_eq!(a.seed(), b.seed());
    assert_eq!(a.next_u64(), b.next_u64());
    assert_eq!(a.next_u64(), b.next_u64());

    assert_eq!(format_scale(1.0), "1");
    assert_eq!(format_scale(2.0), "2");
    assert_eq!(format_scale(1.5), "1.5");
    assert_eq!(
        preview_filename(
            "ember_app::ui::home::home_preview",
            PreviewSize::Desktop,
            2.0,
            ColorScheme::Dark,
            DesignSystem::Cupertino,
        ),
        "ember_app.ui.home.home_preview@1440x900@2x-dark-cupertino.png"
    );
}

/// Draws a text the export test looks for, in a colour chosen by the scheme, so the batch
/// shows both that the function ran and that it ran with the job's context.
#[Preview(sizes = [Phone], schemes = [Light, Dark])]
fn known_text_preview(ctx: &PreviewContext) {
    use compose_rust::ui::*;
    let label = match ctx.scheme() {
        ColorScheme::Dark => "fr54 known text dark",
        _ => "fr54 known text light",
    };
    Text!(format!("{label} {}x{}", ctx.width_dp(), ctx.height_dp()));
}

#[test]
fn fr54_a_preview_function_is_composed_with_its_context() {
    let texts = |size, scheme, system| {
        let ctx = PreviewContext::new(size, scheme, system, 1.0, None);
        let mut tree = support::Tree::default();
        tree.apply(&render_to_batch(ctx, known_text_preview).unwrap());
        tree.texts()
    };
    assert_eq!(
        texts(
            PreviewSize::Phone,
            ColorScheme::Light,
            DesignSystem::Material3
        ),
        vec!["fr54 known text light 390x844".to_string()]
    );
    assert_eq!(
        texts(
            PreviewSize::Custom(800, 600),
            ColorScheme::Dark,
            DesignSystem::Cupertino
        ),
        vec!["fr54 known text dark 800x600".to_string()]
    );
}

/// Stand-in font bytes: the Host does not read them, the Renderer does.
static SET_ASIDE: &[u8] = b"\x00\x01\x00\x00fr54 a face the application loads late";

fn late_font_preview(_ctx: &PreviewContext) {
    use compose_rust::schema::{AssetKind, TypeRole};
    use compose_rust::ui::*;
    use compose_rust::{FontRef, FontRefs, lazy_asset};
    let font = FontRefs::new([FontRef::LazyAsset(lazy_asset(AssetKind::Font, SET_ASIDE))]);
    Text!("code", type_role = TypeRole::None, font = font);
}

/// How often a batch registers the font set aside, by its bytes.
fn times_sent(batch: &[u8]) -> usize {
    use compose_rust::protocol::{Mutation, decode_batch};
    decode_batch(batch)
        .expect("the batch decodes")
        .iter()
        .filter(|mutation| match mutation {
            Mutation::RegisterAsset { bytes, .. } => bytes[..] == *SET_ASIDE,
            // A font that is part of the program is named by its address where the
            // Renderer reads it in place.
            Mutation::RegisterStaticFont { font, .. } => {
                *font == compose_rust::asset::StaticBytes::new(SET_ASIDE)
            }
            _ => false,
        })
        .count()
}

/// A preview is one batch, so a font its text names is in it: nobody is left to ask for it.
/// Every preview has it, and a window made on the same thread still keeps it on the Host.
#[test]
fn fr54_a_preview_carries_the_fonts_set_aside() {
    let context = || {
        PreviewContext::new(
            PreviewSize::Phone,
            ColorScheme::Light,
            DesignSystem::Material3,
            1.0,
            None,
        )
    };
    for preview in ["the first", "the second"] {
        let batch = render_to_batch(context(), late_font_preview).unwrap();
        assert_eq!(times_sent(&batch), 1, "{preview} preview");
    }

    let mut window = compose_rust::ComposeHost::with_content(move || late_font_preview(&context()));
    let first = window.rebuild().expect("the first batch encodes");
    assert_eq!(times_sent(first), 0, "a window's Renderer asks for it");
}

#[test]
fn fr54_a_preview_job_reaches_the_build_as_it_was_asked() {
    let settled = PreviewJob {
        size: PreviewSize::Phone,
        scheme: ColorScheme::Light,
        system: DesignSystem::Material3,
        scale: 1.0,
        at_ms: None,
        out: "pictures/light one.rgba".into(),
    };
    let moment = PreviewJob {
        size: PreviewSize::Custom(800, 600),
        scheme: ColorScheme::Dark,
        system: DesignSystem::Cupertino,
        scale: 1.5,
        at_ms: Some(250),
        out: "pictures/dark.rgba".into(),
    };
    for job in [settled, moment] {
        assert_eq!(PreviewJob::parse_line(&job.to_line()), Ok(job));
    }
    assert_eq!(run_preview_jobs("", known_text_preview, None), Ok(0));
    assert!(run_preview_jobs("Phone\tlight", known_text_preview, None).is_err());
}

#[test]
fn fr54_a_picture_comes_back_from_the_build_as_it_was_drawn() {
    let picture = PreviewPicture {
        width_px: 2,
        height_px: 1,
        at_ms: 512,
        rgba: vec![1, 2, 3, 4, 5, 6, 7, 8],
    };
    let bytes = picture.to_bytes();
    assert_eq!(PreviewPicture::from_bytes(&bytes), Ok(picture));
    assert!(PreviewPicture::from_bytes(&bytes[..bytes.len() - 1]).is_err());
    assert!(PreviewPicture::from_bytes(&bytes[..5]).is_err());
}
