package dev.silas.glassvm.audio

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder

/** What the phone's microphone hears, in [CHUNK_BYTES] pieces. */
interface MicSource {
    /** Blocks for the next piece; null once closed or broken. */
    fun read(): ByteArray?
    fun close()

    companion object {
        const val RATE = 48000
        const val CHUNK_BYTES = RATE / 50 * 2 // 20 ms of 16-bit mono
    }
}

/**
 * 48 kHz mono from the [wanted] microphone. Recorded for calls, so Android removes the echo of what the
 * speakers play, which Linux would otherwise hear again.
 */
@SuppressLint("MissingPermission") // checked by the caller; without it AudioRecord throws, which is reported
class RecordInput(wanted: AudioDeviceInfo?, log: (String) -> Unit) : MicSource {
    private val record = AudioRecord.Builder()
        .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
        .setAudioFormat(
            AudioFormat.Builder().setSampleRate(MicSource.RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build(),
        )
        .setBufferSizeInBytes(
            maxOf(
                MicSource.CHUNK_BYTES * 10,
                AudioRecord.getMinBufferSize(MicSource.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT),
            ),
        )
        .build()

    @Volatile
    private var closed = false

    init {
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("Android did not open the microphone")
        }
        if (wanted != null && !record.setPreferredDevice(wanted)) log("Android refused the microphone ${AudioDevices.describe(wanted)}")
        record.startRecording()
        record.routedDevice?.let { log("the microphone records from ${AudioDevices.describe(it)}") }
    }

    override fun read(): ByteArray? {
        val chunk = ByteArray(MicSource.CHUNK_BYTES)
        var filled = 0
        while (filled < chunk.size) {
            if (closed) return null
            val read = record.read(chunk, filled, chunk.size - filled)
            if (read <= 0) return null
            filled += read
        }
        return chunk
    }

    override fun close() {
        closed = true
        record.stop()
        record.release()
    }
}
