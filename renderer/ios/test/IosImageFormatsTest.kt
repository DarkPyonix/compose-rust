package dev.darkpyonix.composerust.test

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import dev.darkpyonix.composerust.ui.node.Asset
import dev.darkpyonix.composerust.ui.node.AssetCache
import dev.darkpyonix.composerust.ui.node.TableError
import dev.darkpyonix.composerust.ui.node.bundledAvifDecoder
import dev.darkpyonix.composerust.ui.node.installAppleAvif
import dev.darkpyonix.composerust.ui.node.installNativeAvif
import dev.darkpyonix.composerust.ui.node.platformAvifDecoder
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val PNG = 1
private const val WEBP = 8
private const val GIF = 9
private const val AVIF = 10

private fun registered(kind: Int, bytes: ByteArray): Pair<Asset?, TableError?> {
    val cache = AssetCache()
    val error = cache.register(1, kind, bytes)
    return cache.asset(1) to error
}

private fun ImageBitmap.pixels(): List<Color> = toPixelMap().let { map ->
    (0 until map.height).flatMap { y -> (0 until map.width).map { x -> map[x, y] } }
}

private fun ImageBitmap.quadrants(): List<Color> = toPixelMap().let { map ->
    listOf(map[4, 4], map[12, 4], map[4, 12], map[12, 12])
}

/**
 * The image formats on iOS, through the interpreter compiled for Kotlin/Native: WebP and GIF
 * through skiko's Skia, AVIF through ImageIO. The desktop JVM tests cover the same pictures
 * on the desktop's Skia; this is the iOS build of it.
 */
class IosImageFormatsTest {
    @AfterTest
    fun forget() {
        platformAvifDecoder = null
        bundledAvifDecoder = null
    }

    @Test
    fun fr16_8_webp_draws_like_the_png() {
        val (png, _) = registered(PNG, ImageFixtures.PNG)
        val (webp, error) = registered(WEBP, ImageFixtures.WEBP)
        assertNull(error)
        assertEquals(assertIs<Asset.Raster>(png).bitmap.pixels(), assertIs<Asset.Raster>(webp).bitmap.pixels())
    }

    @Test
    fun fr16_8_gif_draws_like_the_png() {
        val (png, _) = registered(PNG, ImageFixtures.PNG)
        val (gif, error) = registered(GIF, ImageFixtures.GIF)
        assertNull(error)
        assertEquals(assertIs<Asset.Raster>(png).bitmap.pixels(), assertIs<Asset.Raster>(gif).bitmap.pixels())
    }

    @Test
    fun fr16_8_kind_and_header_must_agree() {
        val (asset, error) = registered(WEBP, ImageFixtures.PNG)
        assertNull(asset, "bytes whose header is not the kind are not registered")
        assertEquals(TableError.UNREADABLE_ASSET, error?.code)
    }

    /**
     * ImageIO reads AVIF from iOS 16, which every simulator CI runs is. The picture matches
     * the PNG within a tenth, since AVIF is lossy and its colour subsampled.
     */
    @Test
    fun fr16_8_avif_draws_on_every_target() {
        installAppleAvif()
        installNativeAvif()
        val (png, _) = registered(PNG, ImageFixtures.PNG)
        val (avif, error) = registered(AVIF, ImageFixtures.AVIF)
        assertNull(error, "ImageIO did not read the AVIF: ${error?.message}")
        val expected = assertIs<Asset.Raster>(png).bitmap.quadrants()
        val drawn = assertIs<Asset.Raster>(avif).bitmap.quadrants()
        for ((want, got) in expected.zip(drawn)) {
            assertTrue(
                abs(want.red - got.red) <= 0.1f && abs(want.green - got.green) <= 0.1f &&
                    abs(want.blue - got.blue) <= 0.1f,
                "expected about $want, drew $got",
            )
        }
    }
}
