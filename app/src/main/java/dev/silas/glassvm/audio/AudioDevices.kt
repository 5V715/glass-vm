package dev.silas.glassvm.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper

/**
 * Finds the speakers of the external display. Android often keeps playing on the phone when a display
 * is connected, so the app has to ask for them.
 */
class AudioDevices(context: Context, private val log: (String) -> Unit) {
    private val manager = context.getSystemService(AudioManager::class.java)

    /** Null if there is none. Android then decides, as for any other app. */
    @Volatile
    var external: AudioDeviceInfo? = null
        private set

    private var lastList = ""

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = update()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = update()
    }

    fun start() {
        update()
        manager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
    }

    fun close() = manager.unregisterAudioDeviceCallback(callback)

    @Synchronized
    private fun update() {
        val devices = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        external = pick(devices.map { it.type })?.let(devices::get)
        val list = devices.joinToString { describe(it) }
        if (list != lastList) log("sound outputs: $list; chosen: ${external?.let(::describe) ?: "Android's choice"}")
        lastList = list
    }

    companion object {
        /** Best first. Glasses connect as a display, and some also as a USB sound card. */
        private val EXTERNAL = listOf(
            AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY,
        )

        /** The index of the external display among these device types. */
        fun pick(types: List<Int>): Int? =
            EXTERNAL.firstNotNullOfOrNull { wanted -> types.indexOf(wanted).takeIf { it >= 0 } }

        fun describe(device: AudioDeviceInfo) = "${device.productName} (type ${device.type})"
    }
}
