@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, kotlinx.coroutines.DelicateCoroutinesApi::class)

package dev.darkpyonix.composerust.test

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import dev.darkpyonix.composerust.ui.node.Asset
import dev.darkpyonix.composerust.ui.node.AssetCache
import dev.darkpyonix.composerust.ui.node.TableError
import dev.darkpyonix.composerust.ui.node.laterAvifDecoder
import dev.darkpyonix.composerust.ui.platform.installWebAvif
import kotlin.js.Promise
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.promise
import kotlinx.coroutines.withTimeout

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
 * The image formats in the browser: WebP and GIF through the Skia skiko compiles to wasm,
 * AVIF through the browser's own decoder, which answers after the registration returns.
 */
class WebImageFormatsTest {
    @AfterTest
    fun forget() {
        laterAvifDecoder = null
    }

    /** The other tests compare pictures that are all decoded by one function; this one names the colours. */
    @Test
    fun fr16_8_a_png_draws_the_colours_it_holds() {
        val (png, error) = registered(PNG, ImageFixtures.PNG)
        assertNull(error)
        assertEquals(
            listOf(Color.Red, Color(0f, 1f, 0f), Color.Blue, Color.White),
            assertIs<Asset.Raster>(png).bitmap.quadrants(),
        )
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
        val (asset, error) = registered(GIF, ImageFixtures.WEBP)
        assertNull(asset)
        assertEquals(TableError.UNREADABLE_ASSET, error?.code)
    }

    /**
     * The registration is accepted at once and the id waits; the browser's answer is the
     * picture, within a tenth of the PNG, and nothing is reported late.
     */
    @Test
    fun fr16_8_avif_draws_on_every_target(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        installWebAvif()
        val cache = AssetCache()
        val late = mutableListOf<TableError>()
        val answered = CompletableDeferred<Unit>()
        cache.lateError = { late += it; answered.complete(Unit) }
        assertNull(cache.register(1, AVIF, ImageFixtures.AVIF))
        withTimeout(10_000) {
            while (cache.isPending(1) && !answered.isCompleted) kotlinx.coroutines.delay(10)
        }
        assertTrue(late.isEmpty(), "the browser refused the AVIF: ${late.map { it.message }}")
        val drawn = assertIs<Asset.Raster>(cache.asset(1)).bitmap.quadrants()
        val (png, _) = registered(PNG, ImageFixtures.PNG)
        for ((want, got) in assertIs<Asset.Raster>(png).bitmap.quadrants().zip(drawn)) {
            assertTrue(
                abs(want.red - got.red) <= 0.1f && abs(want.green - got.green) <= 0.1f &&
                    abs(want.blue - got.blue) <= 0.1f,
                "expected about $want, drew $got",
            )
        }
        null
    }

    /** The browser reads the file, and the canvas its pixels come from does not work. */
    @Test
    fun fr16_8_an_avif_without_pixels_is_reported(): Promise<JsAny?> = GlobalScope.promise<JsAny?> {
        installWebAvif()
        val cache = AssetCache()
        val late = mutableListOf<TableError>()
        cache.lateError = { late += it }
        breakCanvas()
        try {
            assertNull(cache.register(1, AVIF, ImageFixtures.AVIF))
            withTimeout(10_000) {
                while (cache.isPending(1)) kotlinx.coroutines.delay(10)
            }
        } finally {
            mendCanvas()
        }
        assertEquals(listOf(TableError.UNREADABLE_ASSET), late.map { it.code })
        assertNull(cache.asset(1))
        null
    }
}

/** What a browser does with a canvas it has no memory for: there is no context to draw with. */
private fun breakCanvas(): Unit = js(
    """{
    globalThis.composeRustCanvasContext = OffscreenCanvas.prototype.getContext;
    OffscreenCanvas.prototype.getContext = function () { return null; };
}""",
)

private fun mendCanvas(): Unit = js(
    """{
    OffscreenCanvas.prototype.getContext = globalThis.composeRustCanvasContext;
    delete globalThis.composeRustCanvasContext;
}""",
)
