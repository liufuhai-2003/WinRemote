package com.winremote.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.View
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Hardware-accelerated Remote Desktop View supporting:
 * - Dirty-tile delta JPEG decoding (0x01 full, 0x02 dirty tiles)
 * - Ultra-low-latency 5-byte cursor position stream (0x03) drawn at 60 FPS
 * - Toggleable local Android cursor (single vs dual cursor mode)
 * - 1:1 external mouse & stylus tracking + finger touch (Trackpad / Direct Touch)
 */
class DesktopView(context: Context) : View(context) {

    interface InputListener {
        fun onMoveAbs(nx: Float, ny: Float)
        fun onMoveRel(dx: Int, dy: Int)
        fun onMouseBtn(button: String, action: String, nx: Float? = null, ny: Float? = null)
        fun onWheel(dy: Int, dx: Int = 0)
        fun onFrameRendered(seq: Int, decMs: Float)
        fun onCanvasInteracted()
    }

    var inputListener: InputListener? = null
    var trackpadMode: Boolean = false // Default to Direct Touch per user preference!
    var h264OverlayMode: Boolean = false
        set(value) {
            field = value
            setBackgroundColor(if (value) Color.TRANSPARENT else Color.parseColor("#020617"))
            postInvalidate()
        }
    var videoWidth: Int = 1920
    var videoHeight: Int = 1080
    var hideLocalCursor: Boolean = false // Default false (dual cursor visible) per user preference; 1-tap toggleable!
        set(value) {
            field = value
            updatePointerIcon()
        }

    private val bitmapLock = Any()
    private var frameBitmap: Bitmap? = null
    private var frameCanvas: Canvas? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dstRect = RectF()
    private val srcRect = Rect()

    // Remote cursor state (normalized 0..1)
    @Volatile
    private var remoteCursorX = -1f
    @Volatile
    private var remoteCursorY = -1f

    private val cursorFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val cursorStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = 2.2f
    }
    private val cursorPath = Path()

    private val uiHandler = Handler(Looper.getMainLooper())

    // Touch state
    private var touchCount = 0
    private var startX = 0f
    private var startY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var moved = false
    private var twoFingerMoved = false
    private var touchStartTime = 0L
    private var longPressed = false
    private val longPressRunnable = Runnable {
        if (!moved && !trackpadMode && touchCount == 1) {
            longPressed = true
            inputListener?.onMouseBtn("right", "click")
        }
    }

    // External mouse state (single clean event source in onTouchEvent — zero double-click!)
    private var lastHoverSent = 0L
    private var activeMouseButton: String? = null
    // Double-tap-and-drag state for phone/tablet direct-touch dragging
    private var lastTapUpTime = 0L
    private var lastTapUpX = 0f
    private var lastTapUpY = 0f
    private var fingerDragHeld = false

    init {
        setBackgroundColor(Color.parseColor("#020617"))
        isClickable = true
        updatePointerIcon()
    }

    private fun updatePointerIcon() {
        pointerIcon = if (hideLocalCursor) {
            PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL)
        } else {
            PointerIcon.getSystemIcon(context, PointerIcon.TYPE_ARROW)
        }
    }

    /** Decode a binary packet (0x01/0x07 Full JPEG, 0x02/0x08 Dirty Tiles JPEG, 0x03 Cursor). */
    fun applyBinaryPacket(bytes: ByteArray) {
        if (bytes.size < 5) return
        val frameType = bytes[0].toInt() and 0xFF

        // Fast 5-byte cursor position packet [0x03][ux:u16][uy:u16]
        if (frameType == 0x03) {
            val ux = ((bytes[1].toInt() and 0xFF) shl 8) or (bytes[2].toInt() and 0xFF)
            val uy = ((bytes[3].toInt() and 0xFF) shl 8) or (bytes[4].toInt() and 0xFF)
            remoteCursorX = ux / 65535f
            remoteCursorY = uy / 65535f
            postInvalidateOnAnimation()
            return
        }

        val t0 = System.nanoTime()
        val isV2 = frameType == 0x07 || frameType == 0x08
        val minHdr = if (isV2) 12 else 5
        if (bytes.size <= minHdr) return

        val w: Int
        val h: Int
        val seq: Int
        var payloadOff: Int
        if (isV2) {
            w = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
            h = ((bytes[4].toInt() and 0xFF) shl 8) or (bytes[5].toInt() and 0xFF)
            seq = ((bytes[6].toInt() and 0xFF) shl 8) or (bytes[7].toInt() and 0xFF)
            payloadOff = 12
        } else {
            val buf = ByteBuffer.wrap(bytes)
            buf.get()
            w = buf.short.toInt() and 0xFFFF
            h = buf.short.toInt() and 0xFFFF
            seq = 0
            payloadOff = 5
        }
        if (w <= 0 || h <= 0) return

        synchronized(bitmapLock) {
            if (frameBitmap == null || frameBitmap!!.width != w || frameBitmap!!.height != h) {
                frameBitmap?.recycle()
                frameBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                frameCanvas = Canvas(frameBitmap!!)
            }

            if (frameType == 0x01 || frameType == 0x07) {
                val bmp = BitmapFactory.decodeByteArray(bytes, payloadOff, bytes.size - payloadOff) ?: return
                frameCanvas?.drawBitmap(bmp, 0f, 0f, null)
                bmp.recycle()
            } else if (frameType == 0x02 || frameType == 0x08) {
                if (bytes.size < payloadOff + 2) return
                val count = ((bytes[payloadOff].toInt() and 0xFF) shl 8) or (bytes[payloadOff + 1].toInt() and 0xFF)
                var pos = payloadOff + 2
                for (i in 0 until count) {
                    if (pos + 12 > bytes.size) break
                    val tx = ((bytes[pos].toInt() and 0xFF) shl 8) or (bytes[pos + 1].toInt() and 0xFF)
                    val ty = ((bytes[pos + 2].toInt() and 0xFF) shl 8) or (bytes[pos + 3].toInt() and 0xFF)
                    val tLen = ((bytes[pos + 8].toInt() and 0xFF) shl 24) or
                        ((bytes[pos + 9].toInt() and 0xFF) shl 16) or
                        ((bytes[pos + 10].toInt() and 0xFF) shl 8) or
                        (bytes[pos + 11].toInt() and 0xFF)
                    pos += 12
                    if (tLen <= 0 || pos + tLen > bytes.size) break
                    val tileBmp = BitmapFactory.decodeByteArray(bytes, pos, tLen)
                    if (tileBmp != null) {
                        frameCanvas?.drawBitmap(tileBmp, tx.toFloat(), ty.toFloat(), null)
                        tileBmp.recycle()
                    }
                    pos += tLen
                }
            }
        }

        val decMs = (System.nanoTime() - t0) / 1_000_000f
        postInvalidateOnAnimation()
        inputListener?.onFrameRendered(seq, decMs)
    }

    fun updateVideoDimensions(w: Int, h: Int) {
        if (w > 0 && h > 0 && (videoWidth != w || videoHeight != h)) {
            videoWidth = w
            videoHeight = h
            postInvalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return

        if (h264OverlayMode) {
            val bw = videoWidth.toFloat().coerceAtLeast(1f)
            val bh = videoHeight.toFloat().coerceAtLeast(1f)
            val scale = minOf(vw / bw, vh / bh)
            val dw = bw * scale
            val dh = bh * scale
            val left = (vw - dw) / 2f
            val top = (vh - dh) / 2f
            dstRect.set(left, top, left + dw, top + dh)
        } else {
            synchronized(bitmapLock) {
                val bmp = frameBitmap ?: return
                val bw = bmp.width.toFloat()
                val bh = bmp.height.toFloat()
                if (bw <= 0f || bh <= 0f) return

                val scale = minOf(vw / bw, vh / bh)
                val dw = bw * scale
                val dh = bh * scale
                val left = (vw - dw) / 2f
                val top = (vh - dh) / 2f
                dstRect.set(left, top, left + dw, top + dh)
                srcRect.set(0, 0, bmp.width, bmp.height)
                canvas.drawBitmap(bmp, srcRect, dstRect, paint)
            }
        }

        val rcx = remoteCursorX
        val rcy = remoteCursorY
        if (rcx >= 0f && rcy >= 0f && dstRect.width() > 0f) {
            val cx = dstRect.left + rcx * dstRect.width()
            val cy = dstRect.top + rcy * dstRect.height()
            val s = resources.displayMetrics.density * 0.95f
            cursorPath.reset()
            cursorPath.moveTo(cx, cy)
            cursorPath.lineTo(cx, cy + 18f * s)
            cursorPath.lineTo(cx + 4.8f * s, cy + 14f * s)
            cursorPath.lineTo(cx + 8.5f * s, cy + 21f * s)
            cursorPath.lineTo(cx + 11.2f * s, cy + 19.5f * s)
            cursorPath.lineTo(cx + 7.5f * s, cy + 12.5f * s)
            cursorPath.lineTo(cx + 13.5f * s, cy + 12.5f * s)
            cursorPath.close()
            canvas.drawPath(cursorPath, cursorFillPaint)
            canvas.drawPath(cursorPath, cursorStrokePaint)
        }
    }

    private fun toNorm(x: Float, y: Float): Pair<Float, Float>? {
        if (dstRect.width() <= 0f || dstRect.height() <= 0f) return null
        val nx = ((x - dstRect.left) / dstRect.width()).coerceIn(0f, 1f)
        val ny = ((y - dstRect.top) / dstRect.height()).coerceIn(0f, 1f)
        return Pair(nx, ny)
    }

    private fun isPointerDeviceEvent(event: MotionEvent): Boolean {
        val tool = event.getToolType(0)
        if (tool == MotionEvent.TOOL_TYPE_MOUSE || tool == MotionEvent.TOOL_TYPE_STYLUS) return true
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) return true
        if (event.isFromSource(InputDevice.SOURCE_TOUCHPAD) && event.buttonState != 0) return true
        if ((event.buttonState and (MotionEvent.BUTTON_PRIMARY or MotionEvent.BUTTON_SECONDARY or MotionEvent.BUTTON_TERTIARY)) != 0) return true
        return false
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (isPointerDeviceEvent(event) || event.isFromSource(InputDevice.SOURCE_TOUCHPAD)) {
            when (event.actionMasked) {
                MotionEvent.ACTION_HOVER_MOVE -> {
                    val now = System.currentTimeMillis()
                    if (now - lastHoverSent >= 10) {
                        lastHoverSent = now
                        toNorm(event.x, event.y)?.let { (nx, ny) ->
                            inputListener?.onMoveAbs(nx, ny)
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_SCROLL -> {
                    val vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                    val hScroll = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
                    val dy = (vScroll * 120f).roundToInt()
                    val dx = (hScroll * 120f).roundToInt()
                    if (dy != 0 || dx != 0) {
                        inputListener?.onWheel(dy, dx)
                    }
                    return true
                }
            }
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            inputListener?.onCanvasInteracted()
        }
        if (activeMouseButton != null || isPointerDeviceEvent(event)) {
            return handleExternalMouseTouch(event)
        }
        return handleFingerTouch(event)
    }

    private fun handleExternalMouseTouch(event: MotionEvent): Boolean {
        val norm = toNorm(event.x, event.y)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val btn = when {
                    (event.buttonState and MotionEvent.BUTTON_SECONDARY) != 0 -> "right"
                    (event.buttonState and MotionEvent.BUTTON_TERTIARY) != 0 -> "middle"
                    else -> "left"
                }
                activeMouseButton = btn
                if (norm != null) {
                    inputListener?.onMouseBtn(btn, "down", norm.first, norm.second)
                } else {
                    inputListener?.onMouseBtn(btn, "down")
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val now = System.currentTimeMillis()
                if (now - lastHoverSent >= 10 && norm != null) {
                    lastHoverSent = now
                    inputListener?.onMoveAbs(norm.first, norm.second)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val btn = activeMouseButton
                activeMouseButton = null
                if (btn != null) {
                    if (norm != null) {
                        inputListener?.onMouseBtn(btn, "up", norm.first, norm.second)
                    } else {
                        inputListener?.onMouseBtn(btn, "up")
                    }
                }
                return true
            }
        }
        return true
    }

    private fun handleFingerTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                uiHandler.removeCallbacks(longPressRunnable)
                touchCount = 1
                moved = false
                twoFingerMoved = false
                longPressed = false
                touchStartTime = System.currentTimeMillis()
                startX = event.x
                startY = event.y
                lastX = event.x
                lastY = event.y
                fingerDragHeld = false
                if (!trackpadMode) {
                    val norm = toNorm(event.x, event.y)
                    val tapSlop = 28f * resources.displayMetrics.density
                    if (touchStartTime - lastTapUpTime < 280L &&
                        hypot((event.x - lastTapUpX).toDouble(), (event.y - lastTapUpY).toDouble()) < tapSlop &&
                        norm != null
                    ) {
                        // Double-tap-and-hold -> UU-Remote style left-button drag!
                        fingerDragHeld = true
                        inputListener?.onMouseBtn("left", "down", norm.first, norm.second)
                    } else {
                        norm?.let { (nx, ny) -> inputListener?.onMoveAbs(nx, ny) }
                        uiHandler.postDelayed(longPressRunnable, 450)
                    }
                }
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                uiHandler.removeCallbacks(longPressRunnable)
                if (event.pointerCount == 2) {
                    touchCount = 2
                    lastX = (event.getX(0) + event.getX(1)) / 2f
                    lastY = (event.getY(0) + event.getY(1)) / 2f
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount == 1 && touchCount == 1) {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    val tapSlop = 12f * resources.displayMetrics.density
                    if (hypot((event.x - startX).toDouble(), (event.y - startY).toDouble()) > tapSlop) {
                        moved = true
                        uiHandler.removeCallbacks(longPressRunnable)
                    }
                    lastX = event.x
                    lastY = event.y
                    if (trackpadMode) {
                        val sens = 1.6f
                        inputListener?.onMoveRel((dx * sens).roundToInt(), (dy * sens).roundToInt())
                    } else {
                        toNorm(event.x, event.y)?.let { (nx, ny) ->
                            inputListener?.onMoveAbs(nx, ny)
                        }
                    }
                } else if (event.pointerCount == 2) {
                    val cx = (event.getX(0) + event.getX(1)) / 2f
                    val cy = (event.getY(0) + event.getY(1)) / 2f
                    val dx = cx - lastX
                    val dy = cy - lastY
                    if (hypot(dx.toDouble(), dy.toDouble()) > 6.0) {
                        twoFingerMoved = true
                        if (abs(dy) > 4f) {
                            inputListener?.onWheel((dy * 3.5f).roundToInt())
                        }
                        lastX = cx
                        lastY = cy
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                uiHandler.removeCallbacks(longPressRunnable)
                val now = System.currentTimeMillis()
                val dt = now - touchStartTime
                if (fingerDragHeld) {
                    fingerDragHeld = false
                    toNorm(event.x, event.y)?.let { (nx, ny) ->
                        inputListener?.onMouseBtn("left", "up", nx, ny)
                    } ?: inputListener?.onMouseBtn("left", "up")
                } else if (touchCount == 2 && !twoFingerMoved && dt < 350) {
                    inputListener?.onMouseBtn("right", "click")
                } else if (touchCount == 1 && !moved && !longPressed && dt < 350) {
                    lastTapUpTime = now
                    lastTapUpX = startX
                    lastTapUpY = startY
                    if (trackpadMode) {
                        inputListener?.onMouseBtn("left", "click")
                    } else {
                        toNorm(startX, startY)?.let { (nx, ny) ->
                            inputListener?.onMouseBtn("left", "click", nx, ny)
                        }
                    }
                }
                touchCount = 0
                return true
            }
        }
        return true
    }

    fun releaseBitmap() {
        synchronized(bitmapLock) {
            frameBitmap?.recycle()
            frameBitmap = null
            frameCanvas = null
        }
    }
}
