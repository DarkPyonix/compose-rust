//! Packages a built compose-rust application for Linux: an AppImage, a Flatpak
//! manifest for Flathub, and `.deb` / `.rpm` staging layouts, all described from the
//! application's `Dioxus.toml`.
//!
//! The pieces are plain functions from metadata to file contents, so they are tested
//! without building anything. `main.rs` reads files and writes the results; the shell
//! scripts beside this crate fetch the AppImage tools and run them.

pub mod appimage;
pub mod appstream;
pub mod deb;
pub mod depends;
pub mod desktop;
pub mod flatpak;
pub mod icons;
pub mod metadata;
pub mod payload;
pub mod rpm;
pub mod templates;

pub use metadata::{AppMetadata, BuildFacts, MetadataError};
