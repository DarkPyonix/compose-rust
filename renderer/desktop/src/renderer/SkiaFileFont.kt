package dev.darkpyonix.composerust.ui.node

import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.SkiaDataFont
import org.jetbrains.skia.Data

/**
 * A font of the file Skia holds in the data [getData] returns. Every typeface Compose loads for it
 * shares that data, so the file is in memory once.
 *
 * This is the function of the renderers that draw with the fork's Compose built from the pinned
 * commit: the JVM, macOS, Linux and Windows ones. iOS draws with JetBrains' Compose and the web
 * with the fork's published one, and neither has a font made from Skia's data. Theirs is in
 * `ios/src/SkiaFileFont.kt`.
 */
internal fun skiaFileFont(
    identity: String,
    getData: () -> Data,
    weight: FontWeight,
    style: FontStyle,
    variationSettings: FontVariation.Settings = FontVariation.Settings(),
): Font = SkiaDataFont(
    identity = identity,
    getData = getData,
    weight = weight,
    style = style,
    variationSettings = variationSettings,
)
