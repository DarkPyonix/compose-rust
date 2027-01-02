//! What an `Image` tells about a picture it could not draw.

use crate::schema::{EventPayload, ImageErrorCode};

/// Why a picture could not be drawn, as an `Image`'s error handler hears it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ImageFailure {
    code: ImageErrorCode,
    message: String,
}

impl ImageFailure {
    /// What an `ImageError` event says, or None for any other payload.
    pub fn from_payload(payload: &EventPayload<'_>) -> Option<Self> {
        let EventPayload::ImageError { code, message } = *payload else {
            return None;
        };
        Some(Self {
            code,
            message: message.to_owned(),
        })
    }

    /// The reason: a file that cannot be read, a picture with too many pixels, or a kind
    /// this platform does not read.
    pub fn code(&self) -> ImageErrorCode {
        self.code
    }

    /// What the Renderer said, for a log. Not meant to be shown as it is.
    pub fn message(&self) -> &str {
        &self.message
    }
}
