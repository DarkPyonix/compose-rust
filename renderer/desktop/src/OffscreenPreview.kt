package dev.darkpyonix.composerust.ui.platform

import androidx.compose.runtime.CompositionLocalProvider
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Protocol
import dev.darkpyonix.composerust.runtime.WindowContent
import dev.darkpyonix.composerust.runtime.rememberComposeRustHost
import dev.darkpyonix.composerust.tooling.FakeHostConnection
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Draws a binary mutation batch through the widget interpreter without a window, a graphics
 * device or a display.
 */
internal object OffscreenPreview {
    fun decodeMutations(batchBytes: ByteArray): List<Mutation> {
        val out = mutableListOf<Mutation>()
        if (batchBytes.isNotEmpty()) {
            val buf = ByteBuffer.wrap(batchBytes).order(ByteOrder.LITTLE_ENDIAN)
            Protocol.decode(buf) { out += it }
        }
        return out
    }

    /** The picture at [atMs], or once nothing moves any more where that is null. */
    fun render(
        mutations: List<Mutation>,
        widthDp: Int,
        heightDp: Int,
        scale: Float = 1f,
        atMs: Long? = null,
    ): OffscreenFrame {
        System.setProperty("java.awt.headless", "true")
        val frames = FrameRequestSource()
        return drawOffscreen(
            width = (widthDp * scale).roundToInt(),
            height = (heightDp * scale).roundToInt(),
            scale = scale,
            atMillis = atMs,
        ) {
            CompositionLocalProvider(LocalFrameRequests provides frames) {
                WindowContent(rememberComposeRustHost(FakeHostConnection(mutations)))
            }
        }
    }
}

private fun renderOne(batchPath: String, widthDp: Int, heightDp: Int, scale: Float, atMs: Long?, outPath: String) {
    val mutations = OffscreenPreview.decodeMutations(File(batchPath).readBytes())
    val outFile = File(outPath)
    outFile.parentFile?.mkdirs()
    val frame = OffscreenPreview.render(mutations, widthDp, heightDp, scale, atMs)
    if (!frame.settled) System.err.println("still moving after ${frame.atMillis} ms; drawn as it was then")
    outFile.writeBytes(frame.pixels)
}

fun main(args: Array<String>) {
    System.setProperty("java.awt.headless", "true")
    if (args.contains("--daemon")) {
        val reader = BufferedReader(InputStreamReader(System.`in`))
        while (true) {
            val line = reader.readLine() ?: break
            val parts = line.split('\t')
            if (parts.size < 6) {
                println("ERR expected 6 tab-separated fields")
                System.out.flush()
                continue
            }
            try {
                val t0 = System.nanoTime()
                renderOne(
                    batchPath = parts[0],
                    widthDp = parts[1].toInt(),
                    heightDp = parts[2].toInt(),
                    scale = parts[3].toFloat(),
                    atMs = parts[4].toLongOrNull(),
                    outPath = parts[5],
                )
                val ms = (System.nanoTime() - t0) / 1_000_000L
                println("OK $ms")
            } catch (t: Throwable) {
                println("ERR ${t.message ?: t.javaClass.simpleName}")
            }
            System.out.flush()
        }
        return
    }

    var batch: String? = null
    var width = 1440
    var height = 900
    var scale = 1f
    var atMs: Long? = null
    var out: String? = null
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--batch" -> batch = args[++i]
            "--width" -> width = args[++i].toInt()
            "--height" -> height = args[++i].toInt()
            "--scale" -> scale = args[++i].toFloat()
            "--at-ms" -> atMs = args[++i].toLong()
            "--out" -> out = args[++i]
            else -> error("unknown flag: ${args[i]}")
        }
        i++
    }
    renderOne(
        batchPath = requireNotNull(batch) { "--batch is required" },
        widthDp = width,
        heightDp = height,
        scale = scale,
        atMs = atMs,
        outPath = requireNotNull(out) { "--out is required" },
    )
}
