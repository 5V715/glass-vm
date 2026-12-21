package dev.silas.glassvm.audio

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper

/** The part of [AudioTrack] that [AudioPlayer] needs. */
interface AudioOutput {
    val underruns: Int

    /** Never blocks. Returns how many bytes fitted, or a negative error when the output is dead. */
    fun write(pcm: ByteArray, offset: Int, length: Int): Int
    fun play()
    fun pause()

    /** Plays what is still buffered, then stays silent. */
    fun drain()
    fun release()
}

/**
 * Plays sound as it arrives from Linux. Not thread-safe.
 *
 * Linux and the phone's audio chip run on different clocks. If Linux is slightly faster the buffer
 * fills up, and what doesn't fit is dropped. That also limits the delay. If it is slower the buffer
 * runs empty, and playback waits until there is a small reserve again.
 */
class AudioPlayer(private val create: () -> AudioOutput) {
    private var output: AudioOutput? = null
    private var playing = false
    private var reserve = 0
    private var underruns = 0

    fun feed(pcm: ByteArray) {
        val out = output ?: create().also {
            output = it
            playing = false
            reserve = 0
            underruns = it.underruns
        }
        if (playing && out.underruns != underruns) {
            out.pause()
            playing = false
            reserve = 0
        }
        underruns = out.underruns
        val written = out.write(pcm, 0, pcm.size)
        if (written < 0) {
            // For example after the glasses were unplugged. The next call opens a new output.
            close()
            return
        }
        reserve += written
        if (!playing && (reserve >= RESERVE_BYTES || written < pcm.size)) {
            out.play()
            playing = true
        }
    }

    /** Linux has gone silent. Lets the phone's audio hardware sleep. */
    fun idle() {
        output?.drain()
        playing = false
        reserve = 0
    }

    fun close() {
        output?.release()
        output = null
        playing = false
    }

    companion object {
        const val RATE = 48_000
        const val FRAME_BYTES = 4
        const val RESERVE_BYTES = RATE / 1000 * 40 * FRAME_BYTES
        const val BUFFER_BYTES = RATE / 1000 * 100 * FRAME_BYTES
    }
}

/** 48 kHz stereo on the [wanted] device, or without one on whatever Android currently uses for media. */
class TrackOutput(private val wanted: () -> AudioDeviceInfo?, private val log: (String) -> Unit) : AudioOutput {
    private var asked: AudioDeviceInfo? = null

    private val track = AudioTrack.Builder()
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build(),
        )
        .setAudioFormat(
            AudioFormat.Builder().setSampleRate(AudioPlayer.RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build(),
        )
        .setBufferSizeInBytes(
            maxOf(
                AudioPlayer.BUFFER_BYTES,
                AudioTrack.getMinBufferSize(AudioPlayer.RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT),
            ),
        )
        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        .build()
        .apply {
            setStartThresholdInFrames(1)
            addOnRoutingChangedListener(
                AudioRouting.OnRoutingChangedListener { routing ->
                    routing.routedDevice?.let { log("sound plays on ${AudioDevices.describe(it)}") }
                },
                Handler(Looper.getMainLooper()),
            )
        }

    init {
        followWanted()
    }

    private fun followWanted() {
        val device = wanted()
        if (device?.id == asked?.id) return
        if (device != null && !track.setPreferredDevice(device)) log("Android refused the sound output ${AudioDevices.describe(device)}")
        if (device == null) track.setPreferredDevice(null)
        asked = device
    }

    override val underruns get() = track.underrunCount

    override fun write(pcm: ByteArray, offset: Int, length: Int): Int {
        followWanted()
        return track.write(pcm, offset, length, AudioTrack.WRITE_NON_BLOCKING)
    }

    override fun play() = track.play()

    override fun pause() = track.pause()

    override fun drain() = track.stop()

    override fun release() = track.release()
}
