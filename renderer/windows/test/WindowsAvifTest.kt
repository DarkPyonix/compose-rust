@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.darkpyonix.composerust.test

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import dev.darkpyonix.composerust.ui.node.Asset
import dev.darkpyonix.composerust.ui.node.AssetCache
import dev.darkpyonix.composerust.ui.node.NO_AVIF_DECODER
import dev.darkpyonix.composerust.ui.node.bundledAvifDecoder
import dev.darkpyonix.composerust.ui.node.installNativeAvif
import dev.darkpyonix.composerust.ui.node.platformAvifDecoder
import renderer_avif.dxc_avif_has_bundled
import renderer_avif.dxc_avif_has_system
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val PNG = 1
private const val AVIF = 10

private fun read(tag: Int, bytes: ByteArray): Pair<Asset?, String?> {
    val cache = AssetCache()
    val error = cache.register(1, tag, bytes)
    return cache.asset(1) to error?.message
}

private fun Asset.quadrants(): List<Color> = assertIs<Asset.Raster>(this).bitmap.toPixelMap().let { map ->
    listOf(map[4, 4], map[12, 4], map[4, 12], map[12, 12])
}

private fun assertClose(expected: List<Color>, actual: List<Color>) {
    for ((want, got) in expected.zip(actual)) {
        assertTrue(
            abs(want.red - got.red) <= 0.1f && abs(want.green - got.green) <= 0.1f &&
                abs(want.blue - got.blue) <= 0.1f,
            "expected about $want, drew $got",
        )
    }
}

/**
 * AVIF on Windows: WIC where the AV1 extension is installed, the renderer's own libavif and
 * dav1d where it is not. Both are linked by the renderer's build (`build-windows.sh`), not by
 * this module's test executable; where neither is linked the registration says the renderer
 * has no decoder, which is what a renderer built without them would say.
 */
class WindowsAvifTest {
    @AfterTest
    fun forget() {
        platformAvifDecoder = null
        bundledAvifDecoder = null
    }

    @Test
    fun fr16_8_avif_draws_on_every_target() {
        installNativeAvif()
        val (drawn, error) = read(AVIF, ImageFixtures.AVIF)
        if (dxc_avif_has_system() == 0 && dxc_avif_has_bundled() == 0) {
            println("WindowsAvifTest: neither WIC's decoder nor libavif is linked into this test executable")
            assertNull(drawn)
            assertTrue(error!!.contains(NO_AVIF_DECODER), error)
            return
        }
        assertNull(error, "no decoder read the AVIF: $error")
        val (expected, _) = read(PNG, ImageFixtures.PNG)
        assertClose(expected!!.quadrants(), drawn!!.quadrants())
    }

    /** With the system's decoder taken away, the bundled one still reads the picture. */
    @Test
    fun fr16_8_avif_falls_back_to_the_bundled_decoder() {
        installNativeAvif()
        platformAvifDecoder = { null }
        val (drawn, error) = read(AVIF, ImageFixtures.AVIF)
        if (dxc_avif_has_bundled() == 0) {
            println("WindowsAvifTest: libavif is not linked into this test executable")
            assertNull(drawn)
            return
        }
        assertNull(error, "the bundled decoder did not read the AVIF: $error")
        val (expected, _) = read(PNG, ImageFixtures.PNG)
        assertClose(expected!!.quadrants(), drawn!!.quadrants())
    }
}
