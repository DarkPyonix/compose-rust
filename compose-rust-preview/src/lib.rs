//! Screen preview discovery, preview builds, headless PNG export, and image comparison.

pub mod discover;
pub mod harness;
pub mod image_cmp;
pub mod render;
#[cfg(all(test, compose_rust_preview))]
mod self_previews;
