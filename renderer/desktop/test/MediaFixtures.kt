package dev.darkpyonix.composerust.test

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import dev.darkpyonix.composerust.foundation.MediaEngine
import dev.darkpyonix.composerust.foundation.MediaEngineEvents
import dev.darkpyonix.composerust.foundation.MediaSourceSpec
import dev.darkpyonix.composerust.foundation.MediaFrame
import dev.darkpyonix.composerust.foundation.drawVideoFrame
import dev.darkpyonix.composerust.protocol.ContentScale
import kotlin.time.TimeSource
import dev.darkpyonix.composerust.protocol.MediaErrorCode
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Small media files for the platform players' tests, carried as text so every target's
 * test can hand them to its player.
 *
 * Made with ffmpeg:
 * - `clip`: two seconds of 64 by 36 H.264 at 10 fps, pure red for the first second and pure
 *   green for the second, so a frame's colour says which second it is from:
 *   `ffmpeg -f lavfi -i color=c=red:size=64x36:rate=10:duration=1 -f lavfi -i
 *   color=c=lime:size=64x36:rate=10:duration=1 -filter_complex "[0:v][1:v]concat=n=2:v=1[v]"
 *   -map "[v]" -c:v libx264 -pix_fmt yuv420p -profile:v baseline -g 5 -movflags +faststart clip.mp4`
 * - `sound`: two seconds of a 440 Hz tone as MP3:
 *   `ffmpeg -f lavfi -i sine=frequency=440:duration=2:sample_rate=22050 -ac 1 -c:a libmp3lame -b:a 32k sound.mp3`
 * - `tone`: half a second of a 440 Hz tone as 8 bit WAV:
 *   `ffmpeg -f lavfi -i sine=frequency=440:duration=0.5:sample_rate=8000 -ac 1 -c:a pcm_u8 tone.wav`
 * - `hdClip`: the same two seconds at 1920 by 1080 and 30 fps, for the frame cost:
 *   `ffmpeg -f lavfi -i color=c=red:size=1920x1080:rate=30:duration=1 -f lavfi -i
 *   color=c=lime:size=1920x1080:rate=30:duration=1 -filter_complex "[0:v][1:v]concat=n=2:v=1[v]"
 *   -map "[v]" -c:v libx264 -pix_fmt yuv420p -profile:v baseline -g 15 -movflags +faststart hd.mp4`
 * - `garbage`: bytes that are no media format at all.
 */
@OptIn(ExperimentalEncodingApi::class)
object MediaFixtures {
    const val CLIP_WIDTH = 64
    const val CLIP_HEIGHT = 36
    const val CLIP_DURATION_MS = 2000L
    const val SOUND_DURATION_MS = 2000L
    const val TONE_DURATION_MS = 500L

    /** The clip's colour in its first second and in its second, as 0xRRGGBB. */
    const val CLIP_FIRST_COLOUR = 0xFF0000
    const val CLIP_SECOND_COLOUR = 0x00FF00

    val clip: ByteArray get() = Base64.decode(CLIP)
    val sound: ByteArray get() = Base64.decode(SOUND)
    val tone: ByteArray get() = Base64.decode(TONE)
    val hdClip: ByteArray get() = Base64.decode(HD_CLIP)
    val garbage: ByteArray get() = ByteArray(380) { "garbage, not media ".let { s -> s[it % s.length].code.toByte() } }

    private const val HD_CLIP =
        "AAAAIGZ0eXBpc29tAAACAGlzb21pc28yYXZjMW1wNDEAAAQibW9vdgAAAGxtdmhkAAAAAAAAAAAAAAAAAAAD6AAAB9AAAQAA" +
        "AQAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
        "AAAAAgAAA010cmFrAAAAXHRraGQAAAADAAAAAAAAAAAAAAABAAAAAAAAB9AAAAAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAA" +
        "AAAAAAABAAAAAAAAAAAAAAAAAABAAAAAB4AAAAQ4AAAAAAAkZWR0cwAAABxlbHN0AAAAAAAAAAEAAAfQAAAAAAABAAAAAALF" +
        "bWRpYQAAACBtZGhkAAAAAAAAAAAAAAAAAAA8AAAAeABVxAAAAAAALWhkbHIAAAAAAAAAAHZpZGUAAAAAAAAAAAAAAABWaWRl" +
        "b0hhbmRsZXIAAAACcG1pbmYAAAAUdm1oZAAAAAEAAAAAAAAAAAAAACRkaW5mAAAAHGRyZWYAAAAAAAAAAQAAAAx1cmwgAAAA" +
        "AQAAAjBzdGJsAAAAvHN0c2QAAAAAAAAAAQAAAKxhdmMxAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAAAB4AEOABIAAAASAAAAAAA" +
        "AAABFExhdmM2My4xLjEwMiBsaWJ4MjY0AAAAAAAAAAAAAAAAGP//AAAAMmF2Y0MBQsAo/+EAGmdCwCjZAHgCJ+XARAAAAwAE" +
        "AAADAPA8YMkgAQAFaMuDyyAAAAAQcGFzcAAAAAEAAAABAAAAFGJ0cnQAAAAAAAGWGAAAAAAAAAAYc3R0cwAAAAAAAAABAAAA" +
        "PAAAAgAAAAAgc3RzcwAAAAAAAAAEAAAAAQAAABAAAAAfAAAALgAAABxzdHNjAAAAAAAAAAEAAAABAAAAPAAAAAEAAAEEc3Rz" +
        "egAAAAAAAAAAAAAAPAAAGpAAAAAMAAAADAAAAAwAAAAMAAAADAAAAAwAAAAMAAAADAAAAAwAAAAMAAAADAAAAAwAAAAMAAAA" +
        "DAAAGB0AAAAMAAAADAAAAAwAAAAMAAAADAAAAAwAAAAMAAAADAAAAAwAAAAMAAAADAAAAAwAAAAMAAAADAAAGBwAAAAMAAAA" +
        "DAAAAAwAAAAMAAAADAAAAAwAAAAMAAAADAAAAAwAAAAMAAAADAAAAAwAAAAMAAAADAAAGB0AAAAMAAAADAAAAAwAAAAMAAAA" +
        "DAAAAAwAAAAMAAAADAAAAAwAAAAMAAAADAAAAAwAAAAMAAAADAAAABRzdGNvAAAAAAAAAAEAAARSAAAAYXVkdGEAAABZbWV0" +
        "YQAAAAAAAAAhaGRscgAAAAAAAAAAbWRpcmFwcGwAAAAAAAAAAAAAAAAsaWxzdAAAACSpdG9vAAAAHGRhdGEAAAABAAAAAExh" +
        "dmY2My4xLjEwMgAAAAhmcmVlAABljm1kYXQAAAJwBgX//2zcRem95tlIt5Ys2CDZI+7veDI2NCAtIGNvcmUgMTY1IHIzMjIy" +
        "IGIzNTYwNWEgLSBILjI2NC9NUEVHLTQgQVZDIGNvZGVjIC0gQ29weWxlZnQgMjAwMy0yMDI1IC0gaHR0cDovL3d3dy52aWRl" +
        "b2xhbi5vcmcveDI2NC5odG1sIC0gb3B0aW9uczogY2FiYWM9MCByZWY9MyBkZWJsb2NrPTE6MDowIGFuYWx5c2U9MHgxOjB4" +
        "MTExIG1lPWhleCBzdWJtZT03IHBzeT0xIHBzeV9yZD0xLjAwOjAuMDAgbWl4ZWRfcmVmPTEgbWVfcmFuZ2U9MTYgY2hyb21h" +
        "X21lPTEgdHJlbGxpcz0xIDh4OGRjdD0wIGNxbT0wIGRlYWR6b25lPTIxLDExIGZhc3RfcHNraXA9MSBjaHJvbWFfcXBfb2Zm" +
        "c2V0PS0yIHRocmVhZHM9MTIgbG9va2FoZWFkX3RocmVhZHM9MiBzbGljZWRfdGhyZWFkcz0wIG5yPTAgZGVjaW1hdGU9MSBp" +
        "bnRlcmxhY2VkPTAgYmx1cmF5X2NvbXBhdD0wIGNvbnN0cmFpbmVkX2ludHJhPTAgYmZyYW1lcz0wIHdlaWdodHA9MCBrZXlp" +
        "bnQ9MTUga2V5aW50X21pbj0xIHNjZW5lY3V0PTQwIGludHJhX3JlZnJlc2g9MCByY19sb29rYWhlYWQ9MTUgcmM9Y3JmIG1i" +
        "dHJlZT0xIGNyZj0yMy4wIHFjb21wPTAuNjAgcXBtaW49MCBxcG1heD02OSBxcHN0ZXA9NCBpcF9yYXRpbz0xLjQwIGFxPTE6" +
        "MS4wMACAAAAYGGWIhAvxGKAAJHMcAARDY4AAmtScnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJyc" +
        "nJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJyc" +
        "nJycnXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXgAAAAhBmjgX4AH+GAAA" +
        "AAhBmlQF+AB/hgAAAAhBmmAvwAP8MAAAAAhBmoAvwAP8MAAAAAhBmqAvwAP8MAAAAAhBmsAvwAP8MAAAAAhBmuAvwAP8MAAA" +
        "AAhBmwAvwAP8MAAAAAhBmyAvwAP8MAAAAAhBm0AvwAP8MAAAAAhBm2AvwAP8MAAAAAhBm4AvwAP8MAAAAAhBm6AvwAP8MAAA" +
        "AAhBm8AvwAP8MAAAGBlliIIDvEYoAAmdxwABGVjgACnhJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycn" +
        "JycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycn" +
        "JycnJycnJydddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "ddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddeAAAAACEGaOBfg" +
        "Af4YAAAACEGaVAX4AH+GAAAACEGaYC/AA/wwAAAACEGagC/AA/wwAAAACEGaoC/AA/wwAAAACEGawC/AA/wwAAAACEGa4C/A" +
        "A/wwAAAACEGbAC/AA/wwAAAACEGbIC/AA/wwAAAACEGbQC/AA/wwAAAACEGbYC/AA/wwAAAACEGbgC/AA/wwAAAACEGboC/A" +
        "A/wwAAAACEGbwC/AA/wwAAAYGGWIhA7xGKAAIikcAATN44AAoQycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJyc" +
        "nJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJyc" +
        "nJycnJycnJycnJycnXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX" +
        "XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXgAAAAhB" +
        "mjgX4AH+GAAAAAhBmlQF+AB/hgAAAAhBmmAvwAP8MAAAAAhBmoAvwAP8MAAAAAhBmqAvwAP8MAAAAAhBmsAvwAP8MAAAAAhB" +
        "muAvwAP8MAAAAAhBmwAvwAP8MAAAAAhBmyAvwAP8MAAAAAhBm0AvwAP8MAAAAAhBm2AvwAP8MAAAAAhBm4AvwAP8MAAAAAhB" +
        "m6AvwAP8MAAAAAhBm8AvwAP8MAAAGBlliIIDvEYoAAiKRwABM3jgAChDJycnJycnJycnJycnJycnJycnJycnJycnJycnJycn" +
        "JycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycnJycn" +
        "JycnJycnJycnJycnJycnJydddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" +
        "ddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddeA" +
        "AAAACEGaOBfgAf4YAAAACEGaVAX4AH+GAAAACEGaYC/AA/wwAAAACEGagC/AA/wwAAAACEGaoC/AA/wwAAAACEGawC/AA/ww" +
        "AAAACEGa4C/AA/wwAAAACEGbAC/AA/wwAAAACEGbIC/AA/wwAAAACEGbQC/AA/wwAAAACEGbYC/AA/wwAAAACEGbgC/AA/ww" +
        "AAAACEGboCvAA/wwAAAACEGbwCfAA/ww"

    private const val CLIP =
        "AAAAIGZ0eXBpc29tAAACAGlzb21pc28yYXZjMW1wNDEAAAOAbW9vdgAAAGxtdmhkAAAAAAAAAAAAAAAAAAAD6AAAB9AAAQAA" +
        "AQAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
        "AAAAAgAAAqt0cmFrAAAAXHRraGQAAAADAAAAAAAAAAAAAAABAAAAAAAAB9AAAAAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAA" +
        "AAAAAAABAAAAAAAAAAAAAAAAAABAAAAAAEAAAAAkAAAAAAAkZWR0cwAAABxlbHN0AAAAAAAAAAEAAAfQAAAAAAABAAAAAAIj" +
        "bWRpYQAAACBtZGhkAAAAAAAAAAAAAAAAAAAoAAAAUABVxAAAAAAALWhkbHIAAAAAAAAAAHZpZGUAAAAAAAAAAAAAAABWaWRl" +
        "b0hhbmRsZXIAAAABzm1pbmYAAAAUdm1oZAAAAAEAAAAAAAAAAAAAACRkaW5mAAAAHGRyZWYAAAAAAAAAAQAAAAx1cmwgAAAA" +
        "AQAAAY5zdGJsAAAAunN0c2QAAAAAAAAAAQAAAKphdmMxAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAAAAEAAJABIAAAASAAAAAAA" +
        "AAABFExhdmM2My4xLjEwMiBsaWJ4MjY0AAAAAAAAAAAAAAAAGP//AAAAMGF2Y0MBQsAK/+EAGGdCwArZBH+fARAAAAMAEAAA" +
        "AwFA8SJkgAEABWjLg8sgAAAAEHBhc3AAAAABAAAAAQAAABRidHJ0AAAAAAAADlAAAAAAAAAAGHN0dHMAAAAAAAAAAQAAABQA" +
        "AAQAAAAAIHN0c3MAAAAAAAAABAAAAAEAAAAGAAAACwAAABAAAAAcc3RzYwAAAAAAAAABAAAAAQAAABQAAAABAAAAZHN0c3oA" +
        "AAAAAAAAAAAAABQAAAKRAAAACgAAAAoAAAAKAAAACgAAACEAAAAKAAAACgAAAAoAAAAKAAAAIQAAAAoAAAAKAAAACgAAAAoA" +
        "AAAhAAAACgAAAAoAAAAKAAAACgAAABRzdGNvAAAAAAAAAAEAAAOwAAAAYXVkdGEAAABZbWV0YQAAAAAAAAAhaGRscgAAAAAA" +
        "AAAAbWRpcmFwcGwAAAAAAAAAAAAAAAAsaWxzdAAAACSpdG9vAAAAHGRhdGEAAAABAAAAAExhdmY2My4xLjEwMgAAAAhmcmVl" +
        "AAADnG1kYXQAAAJtBgX//2ncRem95tlIt5Ys2CDZI+7veDI2NCAtIGNvcmUgMTY1IHIzMjIyIGIzNTYwNWEgLSBILjI2NC9N" +
        "UEVHLTQgQVZDIGNvZGVjIC0gQ29weWxlZnQgMjAwMy0yMDI1IC0gaHR0cDovL3d3dy52aWRlb2xhbi5vcmcveDI2NC5odG1s" +
        "IC0gb3B0aW9uczogY2FiYWM9MCByZWY9MyBkZWJsb2NrPTE6MDowIGFuYWx5c2U9MHgxOjB4MTExIG1lPWhleCBzdWJtZT03" +
        "IHBzeT0xIHBzeV9yZD0xLjAwOjAuMDAgbWl4ZWRfcmVmPTEgbWVfcmFuZ2U9MTYgY2hyb21hX21lPTEgdHJlbGxpcz0xIDh4" +
        "OGRjdD0wIGNxbT0wIGRlYWR6b25lPTIxLDExIGZhc3RfcHNraXA9MSBjaHJvbWFfcXBfb2Zmc2V0PS0yIHRocmVhZHM9MSBs" +
        "b29rYWhlYWRfdGhyZWFkcz0xIHNsaWNlZF90aHJlYWRzPTAgbnI9MCBkZWNpbWF0ZT0xIGludGVybGFjZWQ9MCBibHVyYXlf" +
        "Y29tcGF0PTAgY29uc3RyYWluZWRfaW50cmE9MCBiZnJhbWVzPTAgd2VpZ2h0cD0wIGtleWludD01IGtleWludF9taW49MSBz" +
        "Y2VuZWN1dD00MCBpbnRyYV9yZWZyZXNoPTAgcmNfbG9va2FoZWFkPTUgcmM9Y3JmIG1idHJlZT0xIGNyZj0yMy4wIHFjb21w" +
        "PTAuNjAgcXBtaW49MCBxcG1heD02OSBxcHN0ZXA9NCBpcF9yYXRpbz0xLjQwIGFxPTE6MS4wMACAAAAAHGWIhA/xGKAAJvsc" +
        "AARwY4AAq5ScnJ111111114AAAAGQZo4H+NgAAAABkGaVAf42AAAAAZBmmA/xsAAAAAGQZqAP8bAAAAAHWWIggEfEYoAApJx" +
        "wABI5jgAC2tJycnXXXXXXXXgAAAABkGaOB/jYAAAAAZBmlQH+NgAAAAGQZpgP8bAAAAABkGagD/GwAAAAB1liIQEvEYoAAjh" +
        "RwABUhjgAC0bJycnXXXXXXXXgAAAAAZBmjgf42AAAAAGQZpUB/jYAAAABkGaYD/GwAAAAAZBmoA/xsAAAAAdZYiCAS8RigAC" +
        "OFHAAFSGOAALRsnJyddddddddeAAAAAGQZo4H+NgAAAABkGaVAf42AAAAAZBmmA7xsAAAAAGQZqAN8bA"

    private const val SOUND =
        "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" +
        "jXtfXaSUgJWpu71doGFmIlvDgALxQhMA1ADTi8yDwMBRyIAoULbyB5YAB0Y1UKqqTshFuyPfquh1d+g39r1+5VdRU4w9siVT" +
        "n3vqU5PU//NAxPYUaE4ptg8+BLUmzGZaxPvcogyLSZNTlKJP8mshTEFNRVVVDjkAj/inrO5GFFTAZAhMBEQ8wQQ1TEHC1MSY" +
        "eIyahtj3UQ5MoMdMwqwIjAyAeMDIDQeAVfSKPE0wxk79I+36XK//80LE8xP4TiR05/RA/iaqjzpOg3/8j69r63U3e++j/0JA" +
        "BAQhH472IYDgVxQADEgOBCIoXAgOB4WGUwbmgyBGEzJA8wYD8wMCUywDQuGaTCyYrgyYBAEJAHOU/TAjHvjYKrspg63rhur/" +
        "80DE/xb5WhTq78RIBxAGOPKZI72H/48CgDghV8Sp39lP8//RMfJSxmbJ6J9pqeiP////tbgJlkERVx4Zq0s1qm3//3///+B3" +
        "8i0OV5NDeUX3zestdx3/////9//+YsUl23XypK16nv/zQsT4FShWMH1eEADNvh4f6f4ZOAMDkGBcCdvvR/3AOm5IJiyxhAW2" +
        "WsvkwHNBWBmR5waJBS2MZAMZqStqpmdM6fqZcl3ZboiAQCE4cSJJMDAIKSc0iR00iRlqJJZRJI8CobEoKwaiL//zQMT/LaIq" +
        "aRedyAD/LPkoalj1TEFNRTQuMFVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVV" +
        "VVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVV//NCxKMTqOnIAdgwAFVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVV" +
        "VVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVVV"

    private const val TONE =
        "UklGRuYPAABXQVZFZm10IBAAAAABAAEAQB8AAEAfAAABAAgATElTVBoAAABJTkZPSVNGVA0AAABMYXZmNjMuMS4xMDIAAGRh" +
        "dGGgDwAAgIWKjY+PjoqFgHt2cnBwcXV5foSJjY+PjouGgXx3c3BwcXR4fYOIjI+PjoyHgn13c3BwcHN3fYKHi46Pj4yIg314" +
        "dHFwcHN3fIGGi46Pj42JhH55dXFwcHJ2e4CFio6Pj42KhYB6dXJwcHF1en+EiY2Pj46KhoF7dnJwcHF0eX6DiIyPj46Lh4J8" +
        "d3NwcHF0eH2CiIyPj4+MiIN9eHRxcHBzd3yCh4uOj4+MiIN+eXRxcHBydnuBhoqOj4+NiYR/enVxcHBydXqAhYqNj4+OioWA" +
        "e3ZycHBxdXl+hImNj4+Oi4aBfHdzcHBxdHh9g4iMj4+OjIeCfXdzcHBwc3d9goeLjo+PjIiDfXh0cXBwc3d8gYaLjo+PjYmE" +
        "fnl1cXBwcnZ7gIWKjo+PjYqFgHp1cnBwcXV6f4SJjY+PjoqGgXt2cnBwcXR5foOIjI+PjouHgnx3c3BwcXR4fYKIjI+Pj4yI" +
        "g314dHFwcHN3fIKHi46Pj4yIg355dHFwcHJ2e4GGio6Pj42JhH96dXFwcHJ1eoCFio2Pj46KhYB7dnJwcHF1eX6EiY2Pj46L" +
        "hoF8d3NwcHF0eH2DiIyPj46Mh4J9d3NwcHBzd32Ch4uOj4+MiIN9eHRxcHBzd3yBhouOj4+NiYR+eXVxcHBydnuAhYqOj4+N" +
        "ioWAenVycHBxdXp/hImNj4+OioaBe3ZycHBxdHl+g4iMj4+Oi4eCfHdzcHBxdHh9goiMj4+PjIiDfXh0cXBwc3d8goeLjo+P" +
        "jIiDfnl0cXBwcnZ7gYaKjo+PjYmEf3p1cXBwcnV6gIWKjY+PjoqFgHt2cnBwcXV5foSJjY+PjouGgXx3c3BwcXR4fYOIjI+P" +
        "joyHgn13c3BwcHN3fYKHi46Pj4yIg314dHFwcHN3fIGGi46Pj42JhH55dXFwcHJ2e4CFio6Pj42KhYB6dXJwcHF1en+EiY2P" +
        "j46KhoF7dnJwcHF0eX6DiIyPj46Lh4J8d3NwcHF0eH2CiIyPj4+MiIN9eHRxcHBzd3yCh4uOj4+MiIN+eXRxcHBydnuBhoqO" +
        "j4+NiYR/enVxcHBydXqAhYqNj4+OioWAe3ZycHBxdXl+hImNj4+Oi4aBfHdzcHBxdHh9g4iMj4+OjIeCfXdzcHBwc3d9goeL" +
        "jo+PjIiDfXh0cXBwc3d8gYaLjo+PjYmEfnl1cXBwcnZ7gIWKjo+PjYqFgHp1cnBwcXV6f4SJjY+PjoqGgXt2cnBwcXR5foOI" +
        "jI+PjouHgnx3c3BwcXR4fYKIjI+Pj4yIg314dHFwcHN3fIKHi46Pj4yIg355dHFwcHJ2e4GGio6Pj42JhH96dXFwcHJ1eoCF" +
        "io2Pj46KhYB7dnJwcHF1eX6EiY2Pj46LhoF8d3NwcHF0eH2DiIyPj46Mh4J9d3NwcHBzd32Ch4uOj4+MiIN9eHRxcHBzd3yB" +
        "houOj4+NiYR+eXVxcHBydnuAhYqOj4+NioWAenVycHBxdXp/hImNj4+OioaBe3ZycHBxdHl+g4iMj4+Oi4eCfHdzcHBxdHh9" +
        "goiMj4+PjIiDfXh0cXBwc3d8goeLjo+PjIiDfnl0cXBwcnZ7gYaKjo+PjYmEf3p1cXBwcnV6gIWKjY+PjoqFgHt2cnBwcXV5" +
        "foSJjY+PjouGgXx3c3BwcXR4fYOIjI+PjoyHgn13c3BwcHN3fYKHi46Pj4yIg314dHFwcHN3fIGGi46Pj42JhH55dXFwcHJ2" +
        "e4CFio6Pj42KhYB6dXJwcHF1en+EiY2Pj46KhoF7dnJwcHF0eX6DiIyPj46Lh4J8d3NwcHF0eH2CiIyPj4+MiIN9eHRxcHBz" +
        "d3yCh4uOj4+MiIN+eXRxcHBydnuBhoqOj4+NiYR/enVxcHBydXqAhYqNj4+OioWAe3ZycHBxdXl+hImNj4+Oi4aBfHdzcHBx" +
        "dHh9g4iMj4+OjIeCfXdzcHBwc3d9goeLjo+PjIiDfXh0cXBwc3d8gYaLjo+PjYmEfnl1cXBwcnZ7gIWKjo+PjYqFgHp1cnBw" +
        "cXV6f4SJjY+PjoqGgXt2cnBwcXR5foOIjI+PjouHgnx3c3BwcXR4fYKIjI+Pj4yIg314dHFwcHN3fIKHi46Pj4yIg355dHFw" +
        "cHJ2e4GGio6Pj42JhH96dXFwcHJ1eoCFio2Pj46KhYB7dnJwcHF1eX6EiY2Pj46LhoF8d3NwcHF0eH2DiIyPj46Mh4J9d3Nw" +
        "cHBzd32Ch4uOj4+MiIN9eHRxcHBzd3yBhouOj4+NiYR+eXVxcHBydnuAhYqOj4+NioWAenVycHBxdXp/hImNj4+OioaBe3Zy" +
        "cHBxdHl+g4iMj4+Oi4eCfHdzcHBxdHh9goiMj4+PjIiDfXh0cXBwc3d8goeLjo+PjIiDfnl0cXBwcnZ7gYaKjo+PjYmEf3p1" +
        "cXBwcnV6gIWKjY+PjoqFgHt2cnBwcXV5foSJjY+PjouGgXx3c3BwcXR4fYOIjI+PjoyHgn13c3BwcHN3fYKHi46Pj4yIg314" +
        "dHFwcHN3fIGGi46Pj42JhH55dXFwcHJ2e4CFio6Pj42KhYB6dXJwcHF1en+EiY2Pj46KhoF7dnJwcHF0eX6DiIyPj46Lh4J8" +
        "d3NwcHF0eH2CiIyPj4+MiIN9eHRxcHBzd3yCh4uOj4+MiIN+eXRxcHBydnuBhoqOj4+NiYR/enVxcHBydXqAhYqNj4+OioWA" +
        "e3ZycHBxdXl+hImNj4+Oi4aBfHdzcHBxdHh9g4iMj4+OjIeCfXdzcHBwc3d9goeLjo+PjIiDfXh0cXBwc3d8gYaLjo+PjYmE" +
        "fnl1cXBwcnZ7gIWKjo+PjYqFgHp1cnBwcXV6f4SJjY+PjoqGgXt2cnBwcXR5foOIjI+PjouHgnx3c3BwcXR4fYKIjI+Pj4yI" +
        "g314dHFwcHN3fIKHi46Pj4yIg355dHFwcHJ2e4GGio6Pj42JhH96dXFwcHJ1eoCFio2Pj46KhYB7dnJwcHF1eX6EiY2Pj46L" +
        "hoF8d3NwcHF0eH2DiIyPj46Mh4J9d3NwcHBzd32Ch4uOj4+MiIN9eHRxcHBzd3yBhouOj4+NiYR+eXVxcHBydnuAhYqOj4+N" +
        "ioWAenVycHBxdXp/hImNj4+OioaBe3ZycHBxdHl+g4iMj4+Oi4eCfHdzcHBxdHh9goiMj4+PjIiDfXh0cXBwc3d8goeLjo+P" +
        "jIiDfnl0cXBwcnZ7gYaKjo+PjYmEf3p1cXBwcnV6gIWKjY+PjoqFgHt2cnBwcXV5foSJjY+PjouGgXx3c3BwcXR4fYOIjI+P" +
        "joyHgn13c3BwcHN3fYKHi46Pj4yIg314dHFwcHN3fIGGi46Pj42JhH55dXFwcHJ2e4CFio6Pj42KhYB6dXJwcHF1en+EiY2P" +
        "j46KhoF7dnJwcHF0eX6DiIyPj46Lh4J8d3NwcHF0eH2CiIyPj4+MiIN9eHRxcHBzd3yCh4uOj4+MiIN+eXRxcHBydnuBhoqO" +
        "j4+NiYR/enVxcHBydXqAhYqNj4+OioWAe3ZycHBxdXl+hImNj4+Oi4aBfHdzcHBxdHh9g4iMj4+OjIeCfXdzcHBwc3d9goeL" +
        "jo+PjIiDfXh0cXBwc3d8gYaLjo+PjYmEfnl1cXBwcnZ7gIWKjo+PjYqFgHp1cnBwcXV6f4SJjY+PjoqGgXt2cnBwcXR5foOI" +
        "jI+PjouHgnx3c3BwcXR4fYKIjI+Pj4yIg314dHFwcHN3fIKHi46Pj4yIg355dHFwcHJ2e4GGio6Pj42JhH96dXFwcHJ1eoCF" +
        "io2Pj46KhYB7dnJwcHF1eX6EiY2Pj46LhoF8d3NwcHF0eH2DiIyPj46Mh4J9d3NwcHBzd32Ch4uOj4+MiIN9eHRxcHBzd3yB" +
        "houOj4+NiYR+eXVxcHBydnuAhYqOj4+NioWAenVycHBxdXp/hImNj4+OioaBe3ZycHBxdHl+g4iMj4+Oi4eCfHdzcHBxdHh9" +
        "goiMj4+PjIiDfXh0cXBwc3d8goeLjo+PjIiDfnl0cXBwcnZ7gYaKjo+PjYmEf3p1cXBwcnV6gIWKjY+PjoqFgHt2cnBwcXV5" +
        "foSJjY+PjouGgXx3c3BwcXR4fYOIjI+PjoyHgn13c3BwcHN3fYKHi46Pj4yIg314dHFwcHN3fIGGi46Pj42JhH55dXFwcHJ2" +
        "e4CFio6Pj42KhYB6dXJwcHF1en+EiY2Pj46KhoF7dnJwcHF0eX6DiIyPj46Lh4J8d3NwcHF0eH2CiIyPj4+MiIN9eHRxcHBz" +
        "d3yCh4uOj4+MiIN+eXRxcHBydnuBhoqOj4+NiYR/enVxcHBydXqAhYqNj4+OioWAe3ZycHBxdXl+hImNj4+Oi4aBfHdzcHBx" +
        "dHh9g4iMj4+OjIeCfXdzcHBwc3d9goeLjo+PjIiDfXh0cXBwc3d8gYaLjo+PjYmEfnl1cXBwcnZ7gIWKjo+PjYqFgHp1cnBw" +
        "cXV6f4SJjY+PjoqGgXt2cnBwcXR5foOIjI+PjouHgnx3c3BwcXR4fYKIjI+Pj4yIg314dHFwcHN3fIKHi46Pj4yIg355dHFw" +
        "cHJ2e4GGio6Pj42JhH96dXFwcHJ1eoCFio2Pj46KhYB7dnJwcHF1eX6EiY2Pj46LhoF8d3NwcHF0eH2DiIyPj46Mh4J9d3Nw" +
        "cHBzd32Ch4uOj4+MiIN9eHRxcHBzd3yBhouOj4+NiYR+eXVxcHBydnuAhYqOj4+NioWAenVycHBxdXp/hImNj4+OioaBe3Zy" +
        "cHBxdHl+g4iMj4+Oi4eCfHdzcHBxdHh9goiMj4+PjIiDfXh0cXBwc3d8goeLjo+PjIiDfnl0cXBwcnZ7gYaKjo+PjYmEf3p1" +
        "cXBwcnV6gIWKjY+PjoqFgHt2cnBwcXV5foSJjY+PjouGgXx3c3BwcXR4fYOIjI+PjoyHgn13c3BwcHN3fYKHi46Pj4yIg314" +
        "dHFwcHN3fIGGi46Pj42JhH55dXFwcHJ2e4CFio6Pj42KhYB6dXJwcHF1en+EiY2Pj46KhoF7dnJwcHF0eX6DiIyPj46Lh4J8" +
        "d3NwcHF0eH2CiIyPj4+MiIN9eHRxcHBzd3yCh4uOj4+MiIN+eXRxcHBydnuBhoqOj4+NiYR/enVxcHBydXqAhYqNj4+OioWA" +
        "e3ZycHBxdXl+hImNj4+Oi4aBfHdzcHBxdHh9g4iMj4+OjIeCfXdzcHBwc3d9goeLjo+PjIiDfXh0cXBwc3d8gYaLjo+PjYmE" +
        "fnl1cXBwcnZ7gIWKjo+PjYqFgHp1cnBwcXV6f4SJjY+PjoqGgXt2cnBwcXR5foOIjI+PjouHgnx3c3BwcXR4fYKIjI+Pj4yI" +
        "g314dHFwcHN3fIKHi46Pj4yIg355dHFwcHJ2e4GGio6Pj42JhH96dXFwcHJ1eg=="
}

/** What an engine said, in order. */
internal class RecordedEvents : MediaEngineEvents {
    val said = ArrayList<String>()
    var width = 0
    var height = 0
    var failure: MediaErrorCode? = null
    var failureMessage: String? = null
    override fun ready() { said += "ready" }
    override fun playing() { said += "playing" }
    override fun paused() { said += "paused" }
    override fun ended() { said += "ended" }
    override fun buffering() { said += "buffering" }
    override fun failed(code: MediaErrorCode, message: String) { said += "failed"; failure = code; failureMessage = message }
    override fun videoSize(width: Int, height: Int) { this.width = width; this.height = height }
}

/**
 * The frame cost of playing 1080p30 video on one target's real player: what a drawn frame
 * costs with a new decoded picture taken from the player and drawn, against the same
 * 1080p screen drawn with no video. The difference is held against a 30 fps frame (33.3 ms):
 * the budget is a tenth of it. Each target's `fr96_video_frame_cost_is_recorded_<target>`
 * prints one line, `fr96 frame cost <target>: ...`, which is the number to record.
 */
object VideoFrameCost {
    const val BUDGET_MS = 33.3 * 0.10

    class Result(
        val target: String,
        val withVideoMs: Double,
        val withoutVideoMs: Double,
        val frames: Int,
        /** The part of [withVideoMs] spent taking the picture from the player, before drawing it. */
        val takingMs: Double,
    ) {
        val overheadMs: Double get() = withVideoMs - withoutVideoMs
        val line: String
            get() = "fr96 frame cost $target: ${ms(withVideoMs)} ms a frame with 1080p30 video, " +
                "${ms(withoutVideoMs)} ms without, ${ms(overheadMs)} ms more " +
                "(${ms(overheadMs / 33.3 * 100)}% of a 30 fps frame) over $frames frames; " +
                "${ms(takingMs)} ms of a frame is taking the picture from the player"

        private fun ms(value: Double): String = ((value * 1000).toLong() / 1000.0).toString()
    }

    /**
     * Plays [hdClip][MediaFixtures.hdClip] on [engine] and measures. [wait] runs the target's
     * own loop until its condition holds or the seconds pass; [poll] is the engine's poll.
     */
    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    fun measure(target: String, engine: MediaEngine, wait: (Double, () -> Boolean) -> Unit): Result {
        // No window is open here, and a window is what fills the registry graphics reach Skia
        // through; a bitmap made before that has nothing to be made by. Idempotent.
        androidx.compose.ui.platform.registerSkikoComposeImplementation()
        val target1080 = ImageBitmap(1920, 1080)
        val canvas = Canvas(target1080)
        val scope = CanvasDrawScope()
        var picture: MediaFrame? = null
        fun drawScreen(video: Boolean) {
            scope.draw(Density(1f), LayoutDirection.Ltr, canvas, Size(1920f, 1080f)) {
                drawRect(Color.Black)
                if (video) picture?.let { drawVideoFrame(it, ContentScale.Fit) }
            }
        }

        engine.open(MediaSourceSpec.Bytes(MediaFixtures.hdClip))
        engine.setMuted(true)
        engine.setLooping(true)
        engine.play()
        // Up and running before anything is counted.
        wait(5.0) { engine.poll(); engine.frame()?.let { picture = it }; picture != null }
        check(picture != null) { "$target: the player gave no 1080p picture" }

        var withVideo = 0L
        var taking = 0L
        var frames = 0
        val end = TimeSource.Monotonic.markNow()
        wait(3.0) {
            engine.poll()
            val start = TimeSource.Monotonic.markNow()
            val fresh = engine.frame()
            if (fresh != null) {
                taking += start.elapsedNow().inWholeNanoseconds
                picture = fresh
                drawScreen(video = true)
                withVideo += start.elapsedNow().inWholeNanoseconds
                frames++
            }
            end.elapsedNow().inWholeMilliseconds > 2500 && frames >= 30
        }
        check(frames > 0) { "$target: no new picture came while playing" }

        repeat(10) { drawScreen(video = false) }
        val plainStart = TimeSource.Monotonic.markNow()
        repeat(frames) { drawScreen(video = false) }
        val without = plainStart.elapsedNow().inWholeNanoseconds
        engine.release()
        return Result(target, withVideo / 1e6 / frames, without / 1e6 / frames, frames, taking / 1e6 / frames)
    }
}
