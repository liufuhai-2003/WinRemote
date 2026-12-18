package com.winremote.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack

/**
 * On-demand low-latency PCM16 mono AudioTrack player (zero RAM when audio is toggled OFF).
 */
class AudioPlayer {
    private val lock = Any()
    private var track: AudioTrack? = null
    private var sampleRate = 0

    fun playPacket(bytes: ByteArray) {
        if (bytes.size <= 4) return
        val rate = ((bytes[1].toInt() and 0xFF) shl 8) or (bytes[2].toInt() and 0xFF)
        if (rate < 8000 || rate > 48000) return

        synchronized(lock) {
            if (track == null || sampleRate != rate) {
                stopLocked()
                try {
                    val minBuf = AudioTrack.getMinBufferSize(
                        rate,
                        AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT
                    ).coerceAtLeast(4096)
                    val at = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(rate)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes(minBuf)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                        .build()
                    at.play()
                    track = at
                    sampleRate = rate
                } catch (_: Exception) {
                    stopLocked()
                    return
                }
            }
            try {
                track?.write(bytes, 4, bytes.size - 4, AudioTrack.WRITE_NON_BLOCKING)
            } catch (_: Exception) {
            }
        }
    }

    private fun stopLocked() {
        try {
            track?.stop()
        } catch (_: Exception) {
        }
        try {
            track?.release()
        } catch (_: Exception) {
        }
        track = null
        sampleRate = 0
    }

    fun release() {
        synchronized(lock) { stopLocked() }
    }
}
