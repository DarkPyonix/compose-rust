@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.darkpyonix.composerust.ui.platform

import dev.darkpyonix.composerust.protocol.PowerMode
import dev.darkpyonix.composerust.runtime.ComposeRustHost
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.staticCFunction
import platform.windows.GetProcAddress
import platform.windows.GetSystemPowerStatus
import platform.windows.LoadLibraryW

/**
 * Windows' energy saver (battery saver before Windows 11), and how the renderer hears it
 * change.
 *
 * The state is the `SystemStatusFlag` byte of `SYSTEM_POWER_STATUS`: 1 while the saver is on.
 * The byte is read by its place in the record, the fourth, because older MinGW headers still
 * call it `Reserved1`.
 *
 * The change arrives through `PowerSettingRegisterNotification` for `GUID_POWER_SAVING_STATUS`
 * with a callback, which needs no window: the window is the fork's, and this asks nothing of
 * it. The callback runs on a thread of the system's, where the Host cannot be called. So it
 * leaves the new value for the next frame and asks for that frame, and the frame tells the
 * Host on the Host's thread ([ComposeRustHost.powerModeChanges]).
 */
internal fun win32PowerMode(): PowerMode = memScoped {
    val status = allocArray<UByteVar>(SYSTEM_POWER_STATUS_SIZE)
    if (GetSystemPowerStatus(status.reinterpret()) == 0) return@memScoped PowerMode.Unknown
    when (status[SYSTEM_STATUS_FLAG_OFFSET].toInt()) {
        0 -> PowerMode.Normal
        1 -> PowerMode.Low
        else -> PowerMode.Unknown
    }
}

/** The mode the system's thread left for the next frame, as its wire tag, or 0 for none. */
@kotlin.concurrent.Volatile
private var waitingPowerMode: Int = 0

/** Takes what [onPowerSettingChange] left, on the Host's thread. */
internal fun takeWaitingPowerMode(): PowerMode? {
    val tag = waitingPowerMode
    if (tag == 0) return null
    waitingPowerMode = 0
    return when (tag) {
        TAG_NORMAL -> PowerMode.Normal
        TAG_LOW -> PowerMode.Low
        else -> PowerMode.Unknown
    }
}

/**
 * `DEVICE_NOTIFY_CALLBACK_ROUTINE`. `setting` is a `POWERBROADCAST_SETTING`: the GUID, a
 * `DWORD` length, then the data, which for this setting is a `DWORD` that is 1 while the saver
 * is on. Read again from `GetSystemPowerStatus` rather than trusted alone, so the value the
 * Host hears is the one it would read at start.
 */
private fun onPowerSettingChange(context: COpaquePointer?, type: UInt, setting: COpaquePointer?): UInt {
    if (type == PBT_POWERSETTINGCHANGE) {
        waitingPowerMode = tagOf(win32PowerMode())
        RendererApi.requestFrame()
    }
    return 0u
}

/**
 * Tells the Host the power mode before the first frame and listens for changes. A Windows
 * without `PowerSettingRegisterNotification` (before 8) still gets the first report.
 */
internal fun installWindowsPowerMode(host: ComposeRustHost, read: () -> PowerMode = ::win32PowerMode) {
    host.reportPowerMode(read())
    host.powerModeChanges = ::takeWaitingPowerMode
    if (registered) return
    val register = powerSettingRegisterNotification ?: return
    // Kept for the life of the process: the system holds the pointer for as long as the
    // registration lasts, and it lasts as long as the process does.
    val guid = nativeHeap.allocArray<ByteVar>(GUID_POWER_SAVING_STATUS.size)
    GUID_POWER_SAVING_STATUS.forEachIndexed { index, byte -> guid[index] = byte }
    // DEVICE_NOTIFY_SUBSCRIBE_PARAMETERS: the callback, then a context pointer.
    val parameters = nativeHeap.allocArray<COpaquePointerHolder>(2)
    parameters[0] = staticCFunction(::onPowerSettingChange)
    parameters[1] = null
    val handle = nativeHeap.allocArray<COpaquePointerHolder>(1)
    registered = register(guid, DEVICE_NOTIFY_CALLBACK, parameters, handle) == 0u
}

private typealias COpaquePointerHolder = kotlinx.cinterop.COpaquePointerVar

private var registered = false

/** `PowerSettingRegisterNotification` from powrprof.dll, looked up so nothing new is linked. */
private val powerSettingRegisterNotification:
    CPointer<CFunction<(COpaquePointer?, UInt, COpaquePointer?, COpaquePointer?) -> UInt>>? by lazy {
        val module = LoadLibraryW("powrprof.dll") ?: return@lazy null
        GetProcAddress(module, "PowerSettingRegisterNotification")?.reinterpret()
    }

/** The size of `SYSTEM_POWER_STATUS`: four bytes, then two `DWORD`s. */
private const val SYSTEM_POWER_STATUS_SIZE = 12

/** Where `SystemStatusFlag` is in it. */
private const val SYSTEM_STATUS_FLAG_OFFSET = 3

private const val DEVICE_NOTIFY_CALLBACK = 2u
private const val PBT_POWERSETTINGCHANGE = 0x8013u

private const val TAG_NORMAL = 1
private const val TAG_LOW = 2
private const val TAG_UNKNOWN = 3

/** `GUID_POWER_SAVING_STATUS`, {E00958C0-C213-4ACE-AC77-FECCED2EEEA5}, as it sits in memory. */
private val GUID_POWER_SAVING_STATUS = byteArrayOf(
    0xC0.toByte(), 0x58, 0x09, 0xE0.toByte(), // Data1, little endian
    0x13, 0xC2.toByte(), // Data2
    0xCE.toByte(), 0x4A, // Data3
    0xAC.toByte(), 0x77, 0xFE.toByte(), 0xCC.toByte(), 0xED.toByte(), 0x2E, 0xEE.toByte(), 0xA5.toByte(),
)

/** Leaves `mode` for the next frame as the system's callback does, for a test. */
internal fun leaveWindowsPowerModeForTest(mode: PowerMode) {
    waitingPowerMode = tagOf(mode)
}

private fun tagOf(mode: PowerMode): Int = when (mode) {
    PowerMode.Normal -> TAG_NORMAL
    PowerMode.Low -> TAG_LOW
    PowerMode.Unknown -> TAG_UNKNOWN
}
