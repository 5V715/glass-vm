package dev.silas.glassvm

import android.media.AudioDeviceInfo
import dev.silas.glassvm.audio.AudioChoice
import dev.silas.glassvm.audio.AudioDevices
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioDevicesTest {
    private val speaker = AudioChoice("2/Pixel 9a/", "Phone speaker", AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
    private val bluetooth = AudioChoice("8/Buds/aa:bb", "Bluetooth · Buds", AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
    private val usb = AudioChoice("11/Glasses/card=1", "USB audio · Glasses", AudioDeviceInfo.TYPE_USB_DEVICE)
    private val hdmi = AudioChoice("9/Glasses/", "External display · Glasses", AudioDeviceInfo.TYPE_HDMI)
    private val external = listOf(AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_USB_DEVICE)

    @Test
    fun `automatic prefers the display`() {
        assertEquals(3, AudioDevices.pick(AudioDevices.AUTOMATIC, listOf(speaker, bluetooth, usb, hdmi), external))
        assertEquals(2, AudioDevices.pick(AudioDevices.AUTOMATIC, listOf(speaker, bluetooth, usb), external))
        assertNull(AudioDevices.pick(AudioDevices.AUTOMATIC, listOf(speaker, bluetooth), external))
    }

    @Test
    fun `a chosen device is used while it is there`() {
        assertEquals(1, AudioDevices.pick(bluetooth.key, listOf(speaker, bluetooth, hdmi), external))
        assertEquals(1, AudioDevices.pick(bluetooth.key, listOf(speaker, hdmi), external)) // gone: automatic
    }

    @Test
    fun `phone and off leave it to Android`() {
        assertNull(AudioDevices.pick(AudioDevices.PHONE, listOf(speaker, hdmi), external))
        assertNull(AudioDevices.pick(AudioDevices.OFF, listOf(speaker, hdmi), external))
    }
}
