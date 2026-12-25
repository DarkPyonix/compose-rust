//! What an export asks for, and the PNG it leaves.
//!
//! The picture itself is drawn by the previewed crate's own renderer (see [`crate::harness`]);
//! this module names it, writes what it is into it, and encodes it.

use crate::image_cmp::write_png;
use compose_rust::preview::{
    PREVIEW_LIMIT_MS, PreviewJob, PreviewPicture, PreviewSize, format_scale, preview_filename,
    scheme_slug, system_slug,
};
use compose_rust::{ColorScheme, DesignSystem};
use std::path::{Path, PathBuf};

/// One preview in one size, scale, colour scheme and design system.
#[derive(Debug, Clone)]
pub struct ExportRequest {
    pub id: String,
    pub size: PreviewSize,
    pub scale: f32,
    pub scheme: ColorScheme,
    pub system: DesignSystem,
    /// The moment to draw in milliseconds, or `None` for once nothing moves any more.
    pub at_ms: Option<u32>,
}

impl ExportRequest {
    /// The PNG's file name.
    pub fn filename(&self) -> String {
        preview_filename(&self.id, self.size, self.scale, self.scheme, self.system)
    }

    /// The drawing the preview build is asked for, left in `dir`.
    pub fn job(&self, dir: &Path) -> PreviewJob {
        PreviewJob {
            size: self.size,
            scheme: self.scheme,
            system: self.system,
            scale: self.scale,
            at_ms: self.at_ms,
            out: dir.join(format!("{}.rgba", self.filename())),
        }
    }

    /// Whether `picture` shows a scene that was still moving when its time was up.
    pub fn was_cut_off(&self, picture: &PreviewPicture) -> bool {
        self.at_ms.is_none() && picture.at_ms >= PREVIEW_LIMIT_MS
    }
}

/// Write `picture` as the PNG of `req` in `out_dir`, and return its path.
///
/// The file says what it shows and not when it was made, so the same picture is the same bytes.
pub fn write_preview_png(
    req: &ExportRequest,
    picture: &PreviewPicture,
    out_dir: &Path,
) -> Result<PathBuf, String> {
    let path = out_dir.join(req.filename());
    let size = format!("{}x{}", req.size.width_dp(), req.size.height_dp());
    let scale = format_scale(req.scale);
    let platform = format!("{}-{}", std::env::consts::OS, std::env::consts::ARCH);
    let chunks = [
        ("preview.id", req.id.as_str()),
        ("preview.size", size.as_str()),
        ("preview.scheme", scheme_slug(req.scheme)),
        ("preview.system", system_slug(req.system)),
        ("preview.scale", scale.as_str()),
        ("preview.renderer", env!("CARGO_PKG_VERSION")),
        ("preview.platform", platform.as_str()),
    ];
    write_png(
        &path,
        picture.width_px,
        picture.height_px,
        &picture.rgba,
        &chunks,
    )?;
    Ok(path)
}
