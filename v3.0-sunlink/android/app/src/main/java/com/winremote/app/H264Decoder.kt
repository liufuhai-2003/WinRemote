package com.winremote.app

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface

/**
 * Hardware-accelerated H.264 Annex-B decoder using Android MediaCodec rendering directly to a Surface.
 */
class H264Decoder(private val onDecoded: () -> Unit) {

    private val lock = Any()
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var curWidth = 0
    private var curHeight = 0
    private var waitingForKey = true
    private var ptsUs = 0L

    fun setSurface(s: Surface?) {
        synchronized(lock) {
            surface = s
            if (s == null) {
                releaseCodecLocked()
            } else {
                waitingForKey = true
            }
        }
    }

    fun decodePacket(bytes: ByteArray): Boolean {
        if (bytes.size <= 6) return false
        val isKey = bytes[1].toInt() == 1
        val w = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
        val h = ((bytes[4].toInt() and 0xFF) shl 8) or (bytes[5].toInt() and 0xFF)
        if (w < 64 || h < 64) return false

        synchronized(lock) {
            val surf = surface ?: return false
            if (!surf.isValid) return false

            if (codec == null || curWidth != w || curHeight != h) {
                if (!isKey) return true // wait for first IDR with SPS/PPS
                releaseCodecLocked()
                try {
                    val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
                    fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, w * h)
                    // Enable Qualcomm/Android zero-reorder low-latency hardware decoding!
                    fmt.setInteger(MediaFormat.KEY_PRIORITY, 0)
                    fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                    val mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    mc.configure(fmt, surf, null, 0)
                    mc.start()
                    codec = mc
                    curWidth = w
                    curHeight = h
                    waitingForKey = false
                } catch (_: Exception) {
                    releaseCodecLocked()
                    return false
                }
            }

            if (waitingForKey) {
                if (!isKey) return true
                waitingForKey = false
            }

            val mc = codec ?: return false
            try {
                val inIdx = mc.dequeueInputBuffer(15_000)
                if (inIdx >= 0) {
                    val inBuf = mc.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        inBuf.put(bytes, 6, bytes.size - 6)
                        val flags = if (isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        mc.queueInputBuffer(inIdx, 0, bytes.size - 6, ptsUs, flags)
                        ptsUs += 33_333L
                    }
                }

                val info = MediaCodec.BufferInfo()
                var rendered = false
                while (true) {
                    val outIdx = mc.dequeueOutputBuffer(info, 2_000)
                    if (outIdx >= 0) {
                        mc.releaseOutputBuffer(outIdx, true)
                        rendered = true
                    } else {
                        break
                    }
                }
                if (rendered) onDecoded()
                return true
            } catch (_: Exception) {
                releaseCodecLocked()
                waitingForKey = true
                return false
            }
        }
    }

    private fun releaseCodecLocked() {
        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        codec = null
        curWidth = 0
        curHeight = 0
    }

    fun release() {
        synchronized(lock) {
            releaseCodecLocked()
            surface = null
        }
    }
}
