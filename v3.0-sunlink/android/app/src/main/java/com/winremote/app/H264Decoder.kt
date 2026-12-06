package com.winremote.app

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface

/**
 * True zero-latency asynchronous H.264 Annex-B hardware decoder using MediaCodec.Callback.
 * Every decoded frame is rendered to Surface immediately on hardware completion with zero polling stall.
 */
class H264Decoder(private val onDecoded: () -> Unit) {

    private data class QueuedFrame(val data: ByteArray, val isKey: Boolean)

    private val lock = Any()
    private val callbackThread = HandlerThread("SunLinkH264").apply { start() }
    private val callbackHandler = Handler(callbackThread.looper)

    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var curWidth = 0
    private var curHeight = 0
    private var waitingForKey = true
    private var ptsUs = 0L

    private val inputIndices = ArrayDeque<Int>()
    private val pendingFrames = ArrayDeque<QueuedFrame>()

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

        val payload = bytes.copyOfRange(6, bytes.size)

        synchronized(lock) {
            val surf = surface ?: return true
            if (!surf.isValid) return true

            if (codec == null || curWidth != w || curHeight != h) {
                if (!isKey) return true // wait for IDR keyframe with SPS/PPS
                if (!configureCodecLocked(w, h, surf)) return false
            }

            if (waitingForKey) {
                if (!isKey) return true
                waitingForKey = false
            }

            // Cap pending queue to 2 frames so network bursts NEVER accumulate latency
            if (isKey) {
                pendingFrames.clear()
            } else if (pendingFrames.size >= 2) {
                pendingFrames.removeFirst()
            }
            pendingFrames.addLast(QueuedFrame(payload, isKey))
            drainInputsLocked()
            return true
        }
    }

    private fun configureCodecLocked(w: Int, h: Int, surf: Surface): Boolean {
        releaseCodecLocked()
        try {
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, w * h)
            fmt.setInteger(MediaFormat.KEY_PRIORITY, 0)
            fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }

            val mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            mc.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(c: MediaCodec, index: Int) {
                    synchronized(lock) {
                        if (codec !== c) return
                        inputIndices.addLast(index)
                        drainInputsLocked()
                    }
                }

                override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    try {
                        c.releaseOutputBuffer(index, true)
                    } catch (_: Exception) {
                        return
                    }
                    onDecoded()
                }

                override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
                    synchronized(lock) {
                        if (codec === c) {
                            releaseCodecLocked()
                            waitingForKey = true
                        }
                    }
                }

                override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) {}
            }, callbackHandler)

            mc.configure(fmt, surf, null, 0)
            mc.start()
            codec = mc
            curWidth = w
            curHeight = h
            waitingForKey = false
            return true
        } catch (_: Exception) {
            releaseCodecLocked()
            return false
        }
    }

    private fun drainInputsLocked() {
        val mc = codec ?: return
        while (inputIndices.isNotEmpty() && pendingFrames.isNotEmpty()) {
            val idx = inputIndices.removeFirst()
            val frame = pendingFrames.removeFirst()
            try {
                val buf = mc.getInputBuffer(idx)
                if (buf != null) {
                    buf.clear()
                    buf.put(frame.data)
                    val flags = if (frame.isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    mc.queueInputBuffer(idx, 0, frame.data.size, ptsUs, flags)
                    ptsUs += 33_333L
                }
            } catch (_: Exception) {
                releaseCodecLocked()
                waitingForKey = true
                return
            }
        }
    }

    private fun releaseCodecLocked() {
        inputIndices.clear()
        pendingFrames.clear()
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
        try {
            callbackThread.quitSafely()
        } catch (_: Exception) {
        }
    }
}
