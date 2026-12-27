package dev.darkpyonix.composerust.ui.node

import androidx.compose.ui.text.font.Font as ComposeFont
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import org.jetbrains.skia.Data

/**
 * A font of the file Skia holds in the data [getData] returns, for the renderers whose Compose
 * makes a font from a byte array only: iOS, which draws with JetBrains' Compose, and the web, which
 * draws with the fork's published one.
 *
 * The bytes are read out each time Compose loads a typeface and are not kept. The typeface has a
 * copy of its own, so a face that is drawn is in memory twice, both times in Skia. The renderers in
 * `desktop/src/renderer/SkiaFileFont.kt` share the one copy.
 */
internal fun skiaFileFont(
    identity: String,
    getData: () -> Data,
    weight: FontWeight,
    style: FontStyle,
    variationSettings: FontVariation.Settings = FontVariation.Settings(),
): ComposeFont = Font(
    identity = identity,
    getData = { getData().bytes },
    weight = weight,
    style = style,
    variationSettings = variationSettings,
)
