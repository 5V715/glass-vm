package dev.silas.glassvm.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** A sound device as the settings list it. [key] stays the same when the device comes back. */
data class AudioChoice(val key: String, val label: String, val type: Int)

/**
 * The phone's sound outputs and microphones, and which ones Linux uses. Android often keeps playing on
 * the phone when a display is connected, so the app has to ask for the display's speakers.
 */
class AudioDevices(
    context: Context,
    private val log: (String) -> Unit,
    private val outputSetting: () -> String,
    private val inputSetting: () -> String,
) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val mutableOutputs = MutableStateFlow<List<AudioChoice>>(emptyList())
    private val mutableInputs = MutableStateFlow<List<AudioChoice>>(emptyList())
    val outputs: StateFlow<List<AudioChoice>> = mutableOutputs
    val inputs: StateFlow<List<AudioChoice>> = mutableInputs

    @Volatile
    private var outputDevices = emptyList<AudioDeviceInfo>()

    @Volatile
    private var inputDevices = emptyList<AudioDeviceInfo>()

    private var lastLog = ""

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = update()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = update()
    }

    init {
        update()
        manager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
    }

    /** Null means Android decides, as for any other app. */
    fun output(): AudioDeviceInfo? = pick(outputSetting(), outputDevices.map(::choice), EXTERNAL_OUTPUTS)?.let(outputDevices::get)

    /** Null means Android decides, usually the phone's own microphone. */
    fun input(): AudioDeviceInfo? = pick(inputSetting(), inputDevices.map(::choice), EXTERNAL_INPUTS)?.let(inputDevices::get)

    /** For a new log, which should say what there is. */
    @Synchronized
    fun logAgain() {
        lastLog = ""
        update()
    }

    @Synchronized
    private fun update() {
        outputDevices = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.type !in IGNORED }
        inputDevices = manager.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.type !in IGNORED }
        mutableOutputs.value = unique(outputDevices.map(::choice))
        mutableInputs.value = unique(inputDevices.map(::choice))
        val text = "sound outputs: ${outputDevices.joinToString { describe(it) }}; chosen: " +
            (output()?.let(::describe) ?: "Android's choice") +
            "; microphones: ${inputDevices.joinToString { describe(it) }}; chosen: " +
            (if (inputSetting() == OFF) "off" else input()?.let(::describe) ?: "Android's choice")
        if (text != lastLog) log(text)
        lastLog = text
    }

    companion object {
        /** Follows the external display, and the phone without one. */
        const val AUTOMATIC = "auto"

        /** Whatever Android uses for other apps. */
        const val PHONE = "phone"

        /** For the microphone: Linux hears silence. */
        const val OFF = "off"

        /** Best first. Display glasses connect as a display, and some also as a USB sound card. */
        private val EXTERNAL_OUTPUTS = listOf(
            AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY,
        )
        private val EXTERNAL_INPUTS = listOf(
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY,
            AudioDeviceInfo.TYPE_HDMI,
        )

        /** Hidden from apps, but listed among the inputs. */
        private const val TYPE_ECHO_REFERENCE = 28

        /** Not for sound a person hears or says. */
        private val IGNORED = setOf(
            AudioDeviceInfo.TYPE_TELEPHONY, AudioDeviceInfo.TYPE_REMOTE_SUBMIX, TYPE_ECHO_REFERENCE,
            AudioDeviceInfo.TYPE_FM_TUNER, AudioDeviceInfo.TYPE_BUS, AudioDeviceInfo.TYPE_IP,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE,
        )

        /**
         * The index of the device that [setting] means among [devices], or null for Android's choice.
         * A chosen device that is not there falls back to automatic, so sound never goes nowhere.
         */
        fun pick(setting: String, devices: List<AudioChoice>, external: List<Int>): Int? {
            if (setting == PHONE || setting == OFF) return null
            if (setting != AUTOMATIC) devices.indexOfFirst { it.key == setting }.takeIf { it >= 0 }?.let { return it }
            return external.firstNotNullOfOrNull { wanted -> devices.indexOfFirst { it.type == wanted }.takeIf { it >= 0 } }
        }

        fun choice(device: AudioDeviceInfo) = AudioChoice(
            "${device.type}/${device.productName}/${device.address}",
            "${typeName(device.type)}${device.productName.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""}" +
                (device.address.takeIf { it.isNotBlank() && device.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }?.let { " ($it)" } ?: ""),
            device.type,
        )

        /** One entry per key; Android lists some devices twice, for example a headset's two profiles. */
        fun unique(choices: List<AudioChoice>) = choices.distinctBy { it.key }

        fun describe(device: AudioDeviceInfo) = "${device.productName} (type ${device.type})"

        fun typeName(type: Int) = when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone speaker"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Phone earpiece"
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Phone microphone"
            AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC -> "External display"
            AudioDeviceInfo.TYPE_USB_HEADSET -> "USB headset"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB audio"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headset"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired headphones"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth headset (call quality)"
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth LE"
            AudioDeviceInfo.TYPE_DOCK, AudioDeviceInfo.TYPE_DOCK_ANALOG -> "Dock"
            AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL -> "Line"
            else -> "Device type $type"
        }
    }
}
