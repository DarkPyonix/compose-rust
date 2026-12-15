@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.darkpyonix.composerust.ui.platform

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import dev.darkpyonix.composerust.foundation.MediaEngine
import dev.darkpyonix.composerust.foundation.MediaEngineEvents
import dev.darkpyonix.composerust.foundation.MediaFrame
import dev.darkpyonix.composerust.foundation.MediaEngineFactory
import dev.darkpyonix.composerust.foundation.MediaPlatform
import dev.darkpyonix.composerust.foundation.MediaSourceSpec
import dev.darkpyonix.composerust.foundation.MediaSystemCommands
import dev.darkpyonix.composerust.foundation.MediaSystemControls
import dev.darkpyonix.composerust.protocol.MediaErrorCode
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Data
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemDidPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusReadyToPlay
import platform.AVFoundation.AVPlayerItemVideoOutput
import platform.AVFoundation.AVPlayerTimeControlStatusPlaying
import platform.AVFoundation.AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
import platform.AVFoundation.addOutput
import platform.AVFoundation.currentItem
import platform.AVFoundation.currentTime
import platform.AVFoundation.duration
import platform.AVFoundation.pause
import platform.AVFoundation.play
import platform.AVFoundation.presentationSize
import platform.AVFoundation.rate
import platform.AVFoundation.replaceCurrentItemWithPlayerItem
import platform.AVFoundation.seekToTime
import platform.AVFoundation.setMuted
import platform.AVFoundation.setRate
import platform.AVFoundation.setVolume
import platform.AVFoundation.timeControlStatus
import platform.CoreFoundation.CFRetain
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.CoreVideo.CVPixelBufferGetBaseAddress
import platform.CoreVideo.CVPixelBufferGetBytesPerRow
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetPixelFormatType
import platform.CoreVideo.CVPixelBufferGetWidth
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import platform.CoreVideo.kCVPixelBufferLock_ReadOnly
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.kCVPixelBufferIOSurfacePropertiesKey
import platform.CoreVideo.kCVPixelBufferPixelFormatTypeKey
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.Foundation.CFBridgingRelease
import platform.Foundation.NSBundle
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSUnderlyingErrorKey
import platform.Foundation.NSError
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import platform.Foundation.create
import platform.Foundation.writeToFile
import platform.MediaPlayer.MPChangePlaybackPositionCommandEvent
import platform.MediaPlayer.MPMediaItemPropertyPlaybackDuration
import platform.MediaPlayer.MPMediaItemPropertyTitle
import platform.MediaPlayer.MPNowPlayingInfoCenter
import platform.MediaPlayer.MPNowPlayingInfoPropertyElapsedPlaybackTime
import platform.MediaPlayer.MPNowPlayingInfoPropertyPlaybackRate
import platform.MediaPlayer.MPRemoteCommandCenter
import platform.MediaPlayer.MPRemoteCommandHandlerStatusCommandFailed
import platform.MediaPlayer.MPRemoteCommandHandlerStatusSuccess
import platform.MediaPlayer.MPSkipIntervalCommandEvent
import platform.darwin.NSObjectProtocol
import kotlin.math.roundToLong

/**
 * AVPlayer behind the renderer's media players, on macOS and iOS.
 *
 * Frames come out through an `AVPlayerItemVideoOutput` asking for BGRA, and each new one is
 * given to Skia as an image over the pixel buffer's own memory, with no copy ([PixelBufferFrame]). The player's state is read when the renderer polls
 * the engine, about ten times a second while the player is open, rather than by key-value
 * observing, which Kotlin/Native cannot subclass for cheaply.
 */
class AppleMediaEngine(private val video: Boolean, private val events: MediaEngineEvents) : MediaEngine {
    private val player = AVPlayer()
    private var output: AVPlayerItemVideoOutput? = null
    private var reportedFailed = false
    private val observers = ArrayList<NSObjectProtocol>()
    private var reportedReady = false
    private var reportedPlaying = false
    private var looping = false
    private var rate = 1f
    private var wantPlaying = false
    private var temporaryFile: String? = null
    private var opened: NSURL? = null
    private var lastWidth = 0
    private var lastHeight = 0
    private var current: PixelBufferFrame? = null

    override fun open(source: MediaSourceSpec) {
        val url = when (source) {
            is MediaSourceSpec.Url -> NSURL.URLWithString(source.url)
            is MediaSourceSpec.Bytes -> writeTemporary(source.bytes)
        }
        if (url == null) {
            events.failed(MediaErrorCode.Unsupported, "not a URL AVPlayer can open")
            return
        }
        opened = url
        val item = AVPlayerItem(uRL = url)
        if (video) {
            // The key is a CFString, which Kotlin sees as a pointer: put into a dictionary as it
            // is, it is no string the output knows, the format is not asked for, and the
            // pictures come in the decoder's own two-plane YUV. Bridged, it is the NSString.
            val formatKey = CFBridgingRelease(CFRetain(kCVPixelBufferPixelFormatTypeKey))
            // IOSurface-backed, with no properties of its own: the buffer's memory is then
            // one mapping that stays where it is for as long as the buffer lives, which is
            // what lets a frame lend it to Skia instead of copying it.
            val surfaceKey = CFBridgingRelease(CFRetain(kCVPixelBufferIOSurfacePropertiesKey))
            val attributes = mapOf<Any?, Any?>(
                formatKey to NSNumber(unsignedInt = kCVPixelFormatType_32BGRA),
                surfaceKey to emptyMap<Any?, Any?>(),
            )
            val made = AVPlayerItemVideoOutput(pixelBufferAttributes = attributes)
            item.addOutput(made)
            output = made
        }
        player.replaceCurrentItemWithPlayerItem(item)
        val center = NSNotificationCenter.defaultCenter
        observers += center.addObserverForName(AVPlayerItemDidPlayToEndTimeNotification, item, NSOperationQueue.mainQueue) { _ ->
            if (looping) {
                player.seekToTime(CMTimeMakeWithSeconds(0.0, 600))
                player.play()
                player.setRate(rate)
            } else {
                wantPlaying = false
                reportedPlaying = false
                events.ended()
            }
        }
        observers += center.addObserverForName(AVPlayerItemFailedToPlayToEndTimeNotification, item, NSOperationQueue.mainQueue) { _ ->
            events.failed(MediaErrorCode.Network, "playback stopped before the end")
        }
    }

    private fun writeTemporary(bytes: ByteArray): NSURL? {
        // AVFoundation chooses how to read a file by its name and does not look inside: the
        // same bytes open as "clip.mp4" and are refused ("Cannot Open") with no extension.
        val path = NSTemporaryDirectory() + "compose-rust-media-" + NSUUID().UUIDString +
            (mediaFileExtension(bytes)?.let { ".$it" } ?: "")
        val data = bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }
        if (!data.writeToFile(path, atomically = true)) return null
        temporaryFile = path
        return NSURL.fileURLWithPath(path)
    }

    override fun poll() {
        val item = player.currentItem ?: return
        when (item.status) {
            AVPlayerItemStatusFailed -> {
                // A failed item stays failed, so it is reported once.
                if (reportedFailed) return
                reportedFailed = true
                val message = item.error?.localizedDescription ?: "AVPlayer could not open the media"
                // Not reaching the media (a URL that does not answer, a file that is not there)
                // comes from the URL, Cocoa or POSIX error domains, on the error or on the one
                // under it; AVFoundation's own domain is media it reached and could not decode.
                // A file that is not there is the exception: AVFoundation reports it in its own
                // domain with a status code under it, so the file is looked for.
                val unreached = setOf("NSURLErrorDomain", "NSCocoaErrorDomain", "NSPOSIXErrorDomain")
                val under = item.error?.userInfo?.get(NSUnderlyingErrorKey) as? NSError
                val missingFile = opened?.let { url ->
                    url.scheme == "file" && url.path?.let { NSFileManager.defaultManager.fileExistsAtPath(it) } == false
                } == true
                val code = if (item.error?.domain in unreached || under?.domain in unreached || missingFile) {
                    MediaErrorCode.Network
                } else {
                    MediaErrorCode.Decode
                }
                events.failed(code, message)
                return
            }
            AVPlayerItemStatusReadyToPlay -> if (!reportedReady) {
                reportedReady = true
                events.ready()
            }
            else -> return
        }
        item.presentationSize.useContents {
            val w = width.toInt()
            val h = height.toInt()
            if (w > 0 && h > 0 && (w != lastWidth || h != lastHeight)) {
                lastWidth = w
                lastHeight = h
                events.videoSize(w, h)
            }
        }
        when (player.timeControlStatus) {
            AVPlayerTimeControlStatusPlaying -> if (!reportedPlaying) {
                reportedPlaying = true
                events.playing()
            }
            AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate -> if (!reportedPlaying) events.buffering()
            else -> if (reportedPlaying && !wantPlaying) {
                reportedPlaying = false
                events.paused()
            }
        }
    }

    override fun play() {
        wantPlaying = true
        player.play()
        player.setRate(rate)
    }

    override fun pause() {
        wantPlaying = false
        player.pause()
        if (reportedPlaying) {
            reportedPlaying = false
            events.paused()
        }
    }

    override fun seek(positionMs: Long) {
        player.seekToTime(CMTimeMakeWithSeconds(positionMs / 1000.0, 600))
    }

    override fun setMuted(muted: Boolean) = player.setMuted(muted)
    override fun setVolume(volume: Float) = player.setVolume(volume)
    override fun setLooping(looping: Boolean) { this.looping = looping }

    override fun setRate(rate: Float) {
        this.rate = rate
        if (wantPlaying) player.setRate(rate)
    }

    override val positionMs: Long
        get() = seconds(CMTimeGetSeconds(player.currentTime())) ?: 0L

    override val durationMs: Long
        get() = player.currentItem?.let { seconds(CMTimeGetSeconds(it.duration)) } ?: -1L

    private fun seconds(value: Double): Long? =
        if (value.isNaN() || value.isInfinite() || value < 0) null else (value * 1000).roundToLong()

    override fun frame(): MediaFrame? {
        PixelBufferFrame.freeUnused()
        val output = output ?: return null
        val time = output.itemTimeForHostTime(platform.QuartzCore.CACurrentMediaTime())
        if (!output.hasNewPixelBufferForItemTime(time)) return null
        val buffer = output.copyPixelBufferForItemTime(time, itemTimeForDisplay = null) ?: return null
        val made = PixelBufferFrame.of(buffer)
        // Only the format asked for is read as BGRA rows; anything else is no picture.
        if (made == null) {
            CVPixelBufferRelease(buffer)
            return null
        }
        current?.retire()
        current = made
        return made
    }

    override fun release() {
        opened = null
        // The node stops drawing when its player is released; whatever still holds a frame
        // then is a picture about to be dropped, and the buffers go when it has been.
        current?.retire()
        current = null
        PixelBufferFrame.freeUnused()
        observers.forEach { NSNotificationCenter.defaultCenter.removeObserver(it) }
        observers.clear()
        player.pause()
        player.replaceCurrentItemWithPlayerItem(null)
        temporaryFile?.let { NSFileManager.defaultManager.removeItemAtPath(it, null) }
        temporaryFile = null
    }
}

/**
 * A picture AVPlayer decoded, drawn from its pixel buffer's own memory.
 *
 * The buffer stays locked for reading and retained for as long as the frame lives, and the
 * Skia image is a view of that memory: nothing copies the eight megabytes of a 1080p picture.
 * It is drawn straight to Skia's canvas, because an `ImageBitmap` of it would be a copy. Skia
 * uploads the pixels to the GPU itself when the picture is drawn.
 */
internal class PixelBufferFrame private constructor(
    private val buffer: CVPixelBufferRef,
    private val image: Image,
    override val width: Int,
    override val height: Int,
) : MediaFrame {
    private var seenUnused = false

    /** Whether this object holds the only reference to the image: no picture draws it. */
    private val unused: Boolean get() = image.refCount == 1

    /** The player has a newer frame, or is gone: the buffer goes back once nothing draws this. */
    fun retire() {
        retired += this
    }

    override fun DrawScope.draw(dstOffset: IntOffset, dstSize: IntSize) {
        drawIntoCanvas { canvas ->
            canvas.nativeCanvas.drawImageRect(
                image,
                Rect.makeWH(width.toFloat(), height.toFloat()),
                Rect.makeXYWH(dstOffset.x.toFloat(), dstOffset.y.toFloat(), dstSize.width.toFloat(), dstSize.height.toFloat()),
                SamplingMode.LINEAR,
                null,
                true,
            )
        }
    }

    override fun toImageBitmap(): ImageBitmap = image.toComposeImageBitmap()

    /** Lets the image go and gives the buffer back to the player's pool. */
    private fun free() {
        image.close()
        CVPixelBufferUnlockBaseAddress(buffer, kCVPixelBufferLock_ReadOnly)
        CVPixelBufferRelease(buffer)
    }

    companion object {
        /** Frames no player shows any more, whose buffers are not given back yet. */
        private val retired = ArrayList<PixelBufferFrame>()

        /** How many frames wait to give their buffer back. */
        val waiting: Int get() = retired.size

        /**
         * Gives back the pixel buffers of the retired frames nothing draws any more.
         *
         * A frame lends its buffer's memory to Skia, so the buffer has to outlive every
         * reader of it: the recorded pictures that hold the image, and the upload Skia makes
         * of it when one of them is drawn. The image's reference count says when the pictures
         * have let go. The upload is made in the pass that draws the picture, before the next
         * frame begins, so a frame seen unused is freed on the call after, never on the same
         * one. Called whenever a player asks for a frame and when one is released; the last
         * frames of the last player wait here until the next player's first frame.
         */
        fun freeUnused() {
            val each = retired.iterator()
            while (each.hasNext()) {
                val frame = each.next()
                if (frame.seenUnused) {
                    frame.free()
                    each.remove()
                } else if (frame.unused) {
                    frame.seenUnused = true
                }
            }
        }

        /** A frame over [buffer], which it takes over; null when the buffer is not BGRA rows. */
        fun of(buffer: CVPixelBufferRef): PixelBufferFrame? {
            if (CVPixelBufferGetPixelFormatType(buffer) != kCVPixelFormatType_32BGRA) return null
            CVPixelBufferLockBaseAddress(buffer, kCVPixelBufferLock_ReadOnly)
            val width = CVPixelBufferGetWidth(buffer).toInt()
            val height = CVPixelBufferGetHeight(buffer).toInt()
            val rowBytes = CVPixelBufferGetBytesPerRow(buffer).toInt()
            val base = CVPixelBufferGetBaseAddress(buffer)
            if (base == null || width <= 0 || height <= 0) {
                CVPixelBufferUnlockBaseAddress(buffer, kCVPixelBufferLock_ReadOnly)
                return null
            }
            val info = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
            // The data is a view with no owner of its own; the image keeps Skia's reference
            // to it, and this frame keeps the memory.
            val data = Data.makeWithoutCopy(base.rawValue, rowBytes * height, NoOwner)
            val image = Image.makeRaster(info, data, rowBytes)
            data.close()
            return PixelBufferFrame(buffer, image, width, height)
        }

        /** `Data.makeWithoutCopy` wants an object to keep alive; the frame is what does. */
        private val NoOwner = Data.makeEmpty()
    }
}

/**
 * The now playing display and the media keys: MPNowPlayingInfoCenter and
 * MPRemoteCommandCenter, which are the Control Centre and lock screen on iOS and the media
 * keys and menu bar's Now Playing on macOS.
 */
class AppleMediaSystem(private val ios: Boolean) : MediaSystemControls {
    private var owner: MediaSystemCommands? = null
    private val targets = ArrayList<Pair<platform.MediaPlayer.MPRemoteCommand, Any>>()

    override fun claim(commands: MediaSystemCommands, title: String, video: Boolean) {
        owner = commands
        if (targets.isNotEmpty()) return
        val center = MPRemoteCommandCenter.sharedCommandCenter()
        fun add(command: platform.MediaPlayer.MPRemoteCommand, act: (Any?) -> Boolean) {
            command.enabled = true
            val target = command.addTargetWithHandler { event ->
                if (act(event)) MPRemoteCommandHandlerStatusSuccess else MPRemoteCommandHandlerStatusCommandFailed
            }
            targets += command to target
        }
        add(center.playCommand) { owner?.play() != null }
        add(center.pauseCommand) { owner?.pause() != null }
        add(center.togglePlayPauseCommand) { owner?.toggle() != null }
        add(center.changePlaybackPositionCommand) { event ->
            val at = (event as? MPChangePlaybackPositionCommandEvent)?.positionTime ?: return@add false
            owner?.seek((at * 1000).roundToLong()) != null
        }
        center.skipForwardCommand.preferredIntervals = listOf(NSNumber(double = 15.0))
        center.skipBackwardCommand.preferredIntervals = listOf(NSNumber(double = 15.0))
        add(center.skipForwardCommand) { event ->
            val by = (event as? MPSkipIntervalCommandEvent)?.interval ?: 15.0
            owner?.skipBy((by * 1000).roundToLong()) != null
        }
        add(center.skipBackwardCommand) { event ->
            val by = (event as? MPSkipIntervalCommandEvent)?.interval ?: 15.0
            owner?.skipBy(-(by * 1000).roundToLong()) != null
        }
        if (ios) activateAudioSession()
    }

    override fun update(title: String, playing: Boolean, positionMs: Long, durationMs: Long, rate: Float) {
        val info = mutableMapOf<Any?, Any?>(
            MPMediaItemPropertyTitle to title,
            MPNowPlayingInfoPropertyElapsedPlaybackTime to NSNumber(double = positionMs / 1000.0),
            MPNowPlayingInfoPropertyPlaybackRate to NSNumber(double = if (playing) rate.toDouble() else 0.0),
        )
        if (durationMs >= 0) info[MPMediaItemPropertyPlaybackDuration] = NSNumber(double = durationMs / 1000.0)
        MPNowPlayingInfoCenter.defaultCenter().nowPlayingInfo = info
    }

    override fun release(commands: MediaSystemCommands) {
        if (owner !== commands) return
        owner = null
        for ((command, target) in targets) command.removeTarget(target)
        targets.clear()
        MPNowPlayingInfoCenter.defaultCenter().nowPlayingInfo = null
    }

    /** iOS keeps playing in the background only for an application that declares audio. */
    override fun backgroundAllowed(): Boolean {
        if (!ios) return true
        val modes = NSBundle.mainBundle.objectForInfoDictionaryKey("UIBackgroundModes") as? List<*>
        return modes?.contains("audio") == true
    }

    private fun activateAudioSession() {
        appleActivatePlaybackSession()
    }
}

/** Installs AVPlayer and the system controls as the renderer's media. */
fun installAppleMedia(ios: Boolean) {
    MediaPlatform.engines = MediaEngineFactory { video, events -> AppleMediaEngine(video, events) }
    MediaPlatform.system = AppleMediaSystem(ios)
}

/**
 * The file extension of the container [bytes] begin with, or null when they begin like none
 * AVFoundation reads. It is what a temporary file is named with, because AVFoundation reads a
 * file by its name.
 */
internal fun mediaFileExtension(bytes: ByteArray): String? {
    fun at(offset: Int, text: String): Boolean =
        bytes.size >= offset + text.length && text.indices.all { bytes[offset + it] == text[it].code.toByte() }
    return when {
        // ISO base media: MP4, M4A, M4V and QuickTime all open under this name.
        at(4, "ftyp") -> "mp4"
        at(0, "ID3") -> "mp3"
        // An MPEG audio frame with no tag before it: eleven set bits.
        bytes.size >= 2 && bytes[0] == 0xFF.toByte() && (bytes[1].toInt() and 0xE0) == 0xE0 -> "mp3"
        at(0, "RIFF") && at(8, "WAVE") -> "wav"
        at(0, "FORM") && (at(8, "AIFF") || at(8, "AIFC")) -> "aiff"
        at(0, "caff") -> "caf"
        at(0, "fLaC") -> "flac"
        else -> null
    }
}
