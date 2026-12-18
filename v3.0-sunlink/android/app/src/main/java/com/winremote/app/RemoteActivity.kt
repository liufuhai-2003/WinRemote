package com.winremote.app

import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import kotlin.concurrent.thread
import kotlin.math.roundToInt

class RemoteActivity : AppCompatActivity() {

    private lateinit var hostId: String
    private lateinit var baseUrl: String
    private lateinit var sessionToken: String
    private lateinit var hostName: String

    // Single unified compact top bar
    private lateinit var topBarScroll: HorizontalScrollView
    private lateinit var desktopToolsGroup: LinearLayout
    private lateinit var virtualMousePad: LinearLayout
    private lateinit var btnQuickUnlock: Button
    private var virtualMouseVisible = false
    private var syncedOffBeforeResume = false

    // Tab buttons for visual active state
    private lateinit var tabBtnDesktop: Button
    private lateinit var tabBtnFiles: Button
    private lateinit var tabBtnTerminal: Button

    private lateinit var desktopView: DesktopView
    private lateinit var videoStage: FrameLayout
    private lateinit var videoSurfaceView: SurfaceView
    private lateinit var h264Decoder: H264Decoder
    private val audioPlayer = AudioPlayer()
    private var videoW = 0
    private var videoH = 0

    private lateinit var statusLabel: TextView
    private lateinit var kbdBar: LinearLayout
    private lateinit var imeInput: EditText
    private lateinit var imeProxy: EditText // Invisible hardware-keyboard Chinese IME bridge!
    private var suppressProxyWatcher = false

    // Panels
    private lateinit var panelDesktop: FrameLayout
    private lateinit var panelFiles: LinearLayout
    private lateinit var panelTerminal: LinearLayout

    // Files UI
    private lateinit var drivesRow: LinearLayout
    private lateinit var pathLabel: TextView
    private lateinit var filesList: LinearLayout
    private var currentDir = ""
    private var parentDir = ""

    // Terminal UI
    private lateinit var termOutput: TextView
    private lateinit var termScroll: ScrollView
    private lateinit var termInput: EditText
    private var termWs: WebSocket? = null

    // Desktop WS, UDP P2P & Live Telemetry State
    private var desktopWs: WebSocket? = null
    private var p2pClient: UdpP2pClient? = null
    @Volatile private var wsConnected = false
    @Volatile private var wsConnecting = false
    @Volatile private var lastRxAtMs = 0L
    private var monitorId = 0
    private var scale = 0.85
    private var quality = 68
    private var fps = 45
    private var bitrateKbps = 2500
    private var useH264 = true
    private var audioEnabled = false
    private var privacyEnabled = false
    private var syncScreenOff = true
    private var showHud = true
    private var desktopPaused = false
    private var monitors = mutableListOf<Pair<Int, String>>()

    private lateinit var hudLabel: TextView
    @Volatile private var statTransport = "WS/Frp"
    @Volatile private var statMode = "x264零延迟"
    @Volatile private var statCapMs = 0f
    @Volatile private var statEncMs = 0f
    @Volatile private var statDecMs = 0f
    @Volatile private var statInCodec = 0
    @Volatile private var statFrameKB = 0f
    @Volatile private var statRttMs = 0L
    private val renderedCounter = java.util.concurrent.atomic.AtomicInteger(0)
    private val rxBytesCounter = java.util.concurrent.atomic.AtomicLong(0)
    private var lastHudTickMs = System.currentTimeMillis()

    private val ui = Handler(Looper.getMainLooper())
    private var reconnectDelayMs = 600L
    private var destroyed = false
    private val reconnectRunnable = Runnable { connectDesktopWS() }

    private val hudTicker = object : Runnable {
        override fun run() {
            if (destroyed) return
            val now = System.currentTimeMillis()
            val p2p = p2pClient
            val udpLive = p2p != null && p2p.isActive()
            if (udpLive) {
                statTransport = p2p!!.activeLabel()
            } else if (wsConnected) {
                statTransport = "WS/Frp"
                if (!desktopPaused) {
                    sendDesktopJson(JSONObject().put("type", "ping_rtt").put("t", now))
                }
            }
            if (wsConnected) {
                statusLabel.text = if (udpLive) "🟢 $hostName [${statTransport}]" else "🟢 $hostName"
            }
            if (showHud && ::hudLabel.isInitialized && hudLabel.visibility == View.VISIBLE) {
                val dtSec = ((now - lastHudTickMs).coerceAtLeast(100L)) / 1000f
                lastHudTickMs = now
                val frames = renderedCounter.getAndSet(0)
                val bytes = rxBytesCounter.getAndSet(0L)
                val realFps = (frames / dtSec).toInt()
                val mbps = (bytes * 8f) / (dtSec * 1_000_000f)
                val res = if (videoW > 0 && videoH > 0) "${videoW}x${videoH}" else "--"
                val qInfo = if (useH264) "(滞${statInCodec}帧)" else ""
                hudLabel.text = String.format(
                    "[%s] %s %s | %d FPS | RTT %dms\n抓屏 %.1fms | 编码 %.1fms | 解码 %.1fms%s | %.1fKB (%.2fMbps)",
                    statTransport, statMode, res, realFps, statRttMs,
                    statCapMs, statEncMs, statDecMs, qInfo, statFrameKB, mbps
                )
            } else {
                lastHudTickMs = now
                renderedCounter.set(0)
                rxBytesCounter.set(0L)
            }
            ui.postDelayed(this, 800L)
        }
    }

    private val uploadPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) uploadSelectedUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        hostId = intent.getStringExtra("host_id") ?: ""
        hostName = intent.getStringExtra("host_name") ?: "Windows"
        baseUrl = intent.getStringExtra("base_url") ?: ""
        sessionToken = intent.getStringExtra("session_token") ?: ""

        h264Decoder = H264Decoder { seq, decMs, inCodec ->
            statDecMs = decMs
            statInCodec = inCodec
            renderedCounter.incrementAndGet()
            sendFrameAck(seq)
        }

        buildUI()
        focusImeProxy()
        // Note: onResume() runs right after onCreate() and starts connectDesktopWS() once cleanly!
        ui.postDelayed(hudTicker, 800L)
        registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
    }

    private var isActivityForeground = false

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                if (isActivityForeground && syncScreenOff && !syncedOffBeforeResume && !isFinishing) {
                    syncedOffBeforeResume = true
                    sendDesktopJson(JSONObject().put("type", "power").put("action", "sync_off"))
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        isActivityForeground = true
        val wokeFromSync = syncedOffBeforeResume
        syncedOffBeforeResume = false
        if (!wsConnecting) {
            val stale = !wsConnected || desktopWs == null || (System.currentTimeMillis() - lastRxAtMs > 12_000L)
            if (stale) {
                ui.removeCallbacks(reconnectRunnable)
                reconnectDelayMs = 600L
                connectDesktopWS()
            } else {
                sendDesktopJson(JSONObject().put("type", "power").put("action", "wake_display"))
                sendDesktopConfig()
            }
        }
        if (wokeFromSync && HostStore.getWinPassword(this, hostId).isNotEmpty()) {
            btnQuickUnlock.visibility = View.VISIBLE
            ui.postDelayed({ triggerFingerprintUnlock() }, 450L)
        }
        focusImeProxy()
    }

    override fun onStop() {
        super.onStop()
        isActivityForeground = false
        // Lock & darken PC when:
        // 1) Tablet/phone screen actually turns OFF (power button / folio cover), OR
        // 2) User is directly exiting RemoteActivity (Back key / X button).
        // Simply switching SunLink to background while screen stays on leaves the PC completely untouched!
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val screenOff = pm != null && !pm.isInteractive
        if ((screenOff || isFinishing) && syncScreenOff && !syncedOffBeforeResume && !isChangingConfigurations) {
            syncedOffBeforeResume = true
            sendDesktopJson(JSONObject().put("type", "power").put("action", "sync_off"))
        }
    }

    private fun buildUI() {
        val outerFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0B1120"))
        }

        val mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // --- Unified Single-Row Top Bar (Scrollable on phones, fits 1 line on tablets!) ---
        topBarScroll = HorizontalScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#131C31"))
            isHorizontalScrollBarEnabled = false
        }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }

        statusLabel = TextView(this).apply {
            text = "● $hostName"
            setTextColor(Color.parseColor("#4ADE80"))
            textSize = 12f
            setPadding(0, 0, dp(8), 0)
        }
        topRow.addView(statusLabel)

        tabBtnDesktop = makeChip("🖥️桌面", "#2563EB") { switchTab("desktop") }
        tabBtnFiles = makeChip("📁文件", "#1E293B") { switchTab("files") }
        tabBtnTerminal = makeChip("⌨️终端", "#1E293B") { switchTab("terminal") }
        topRow.addView(tabBtnDesktop)
        topRow.addView(tabBtnFiles)
        topRow.addView(tabBtnTerminal)

        // Desktop-specific controls placed right in the SAME single row (decluttered!)
        desktopToolsGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        lateinit var audioBtn: Button
        audioBtn = makeChip("🔇音频:关", "#1E293B") {
            audioEnabled = !audioEnabled
            sendDesktopJson(JSONObject().put("type", "audio").put("enabled", audioEnabled))
            if (!audioEnabled) audioPlayer.release()
            audioBtn.text = if (audioEnabled) "🔊音频:开" else "🔇音频:关"
            audioBtn.background = chipBg(if (audioEnabled) "#1D4ED8" else "#1E293B")
            focusImeProxy()
        }
        desktopToolsGroup.addView(audioBtn)

        lateinit var privBtn: Button
        privBtn = makeChip("🕶️防窥:关", "#1E293B") {
            privacyEnabled = !privacyEnabled
            sendDesktopJson(JSONObject().put("type", "privacy").put("enabled", privacyEnabled))
            privBtn.text = if (privacyEnabled) "🕶️防窥:开" else "🕶️防窥:关"
            privBtn.background = chipBg(if (privacyEnabled) "#92400E" else "#1E293B")
            toast(if (privacyEnabled) "已开启电脑端防窥黑屏" else "已关闭电脑端防窥黑屏")
            focusImeProxy()
        }
        desktopToolsGroup.addView(privBtn)

        desktopToolsGroup.addView(makeChip("⚡电源", "#1E293B") { openPowerDialog() })

        lateinit var cursorBtn: Button
        cursorBtn = makeChip("🖱️双光标", "#1D4ED8") {
            desktopView.hideLocalCursor = !desktopView.hideLocalCursor
            cursorBtn.text = if (desktopView.hideLocalCursor) "🖱️单光标" else "🖱️双光标"
            cursorBtn.background = chipBg(if (desktopView.hideLocalCursor) "#1E293B" else "#1D4ED8")
            focusImeProxy()
        }
        desktopToolsGroup.addView(cursorBtn)

        lateinit var vMouseBtn: Button
        vMouseBtn = makeChip("🖱️虚拟鼠标", "#1E293B") {
            virtualMouseVisible = !virtualMouseVisible
            virtualMousePad.visibility = if (virtualMouseVisible) View.VISIBLE else View.GONE
            vMouseBtn.background = chipBg(if (virtualMouseVisible) "#1D4ED8" else "#1E293B")
            focusImeProxy()
        }
        desktopToolsGroup.addView(vMouseBtn)

        desktopToolsGroup.addView(makeChip("右键", "#1E293B") { sendMouseBtn("right", "click"); focusImeProxy() })
        desktopToolsGroup.addView(makeChip("双击", "#1E293B") { sendMouseBtn("left", "dblclick"); focusImeProxy() })
        desktopToolsGroup.addView(makeChip("Esc", "#1E293B") { sendKey("escape"); focusImeProxy() })

        lateinit var hudBtn: Button
        hudBtn = makeChip("📊诊断", "#1D4ED8") {
            showHud = !showHud
            hudLabel.visibility = if (showHud) View.VISIBLE else View.GONE
            hudBtn.background = chipBg(if (showHud) "#1D4ED8" else "#1E293B")
            focusImeProxy()
        }
        desktopToolsGroup.addView(hudBtn)
        desktopToolsGroup.addView(makeChip("⌨️软键盘", "#1E293B") {
            kbdBar.visibility = if (kbdBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            if (kbdBar.visibility == View.VISIBLE) {
                imeInput.requestFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(imeInput, InputMethodManager.SHOW_IMPLICIT)
            } else {
                focusImeProxy()
            }
        })
        desktopToolsGroup.addView(makeChip("📋剪贴板", "#1E293B") { openClipboardDialog() })
        desktopToolsGroup.addView(makeChip("⚙️设置", "#1E293B") { openSettingsDialog() })

        topRow.addView(desktopToolsGroup)
        topRow.addView(makeChip("✕", "#7F1D1D") {
            if (syncScreenOff && !syncedOffBeforeResume) {
                syncedOffBeforeResume = true
                sendDesktopJson(JSONObject().put("type", "power").put("action", "sync_off"))
                ui.postDelayed({ finish() }, 120L)
            } else {
                finish()
            }
        })
        topBarScroll.addView(topRow)
        mainCol.addView(topBarScroll)

        // Content container
        val content = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        panelDesktop = buildDesktopPanel()
        panelFiles = buildFilesPanel().apply { visibility = View.GONE }
        panelTerminal = buildTerminalPanel().apply { visibility = View.GONE }

        content.addView(panelDesktop)
        content.addView(panelFiles)
        content.addView(panelTerminal)
        mainCol.addView(content)
        outerFrame.addView(mainCol)

        // Floating Fingerprint Quick-Unlock Pill (shown automatically when waking from sync lock!)
        btnQuickUnlock = Button(this).apply {
            text = "🔓 指纹一键解锁电脑"
            setTextColor(Color.WHITE)
            textSize = 13f
            isAllCaps = false
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#DD1D4ED8"))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.parseColor("#93C5FD"))
            }
            setPadding(dp(16), dp(8), dp(16), dp(8))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = dp(28)
            }
            visibility = View.GONE
            setOnClickListener { triggerFingerprintUnlock() }
        }
        outerFrame.addView(btnQuickUnlock)

        // UU-Remote Style Floating Virtual Mouse Widget (toggleable via 🖱️虚拟鼠标)
        virtualMousePad = buildVirtualMouseWidget()
        outerFrame.addView(virtualMousePad)

        setContentView(outerFrame)
    }

    private fun buildVirtualMouseWidget(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#B80F172A"))
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), Color.parseColor("#8860A5FA"))
            }
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = FrameLayout.LayoutParams(dp(136), dp(160), Gravity.BOTTOM or Gravity.END).apply {
                rightMargin = dp(20)
                bottomMargin = dp(24)
            }
            visibility = View.GONE
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48))
        }

        val leftBtn = TextView(this).apply {
            text = "左键"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 12f
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC1E293B"))
                cornerRadius = dp(12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply { rightMargin = dp(3) }
            setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { sendMouseBtn("left", "down"); true }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { sendMouseBtn("left", "up"); true }
                    else -> true
                }
            }
        }

        var wheelLastY = 0f
        val wheelBtn = TextView(this).apply {
            text = "滚\n轮"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#93C5FD"))
            textSize = 10f
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC172554"))
                cornerRadius = dp(10).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(28), LinearLayout.LayoutParams.MATCH_PARENT).apply { rightMargin = dp(3) }
            setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { wheelLastY = ev.y; true }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = ev.y - wheelLastY
                        if (kotlin.math.abs(dy) > 6f) {
                            sendDesktopJson(JSONObject().put("type", "wheel").put("dy", (dy * 5f).roundToInt()).put("dx", 0))
                            wheelLastY = ev.y
                        }
                        true
                    }
                    else -> true
                }
            }
        }

        val rightBtn = TextView(this).apply {
            text = "右键"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 12f
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC1E293B"))
                cornerRadius = dp(12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { sendMouseBtn("right", "down"); true }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { sendMouseBtn("right", "up"); true }
                    else -> true
                }
            }
        }

        btnRow.addView(leftBtn)
        btnRow.addView(wheelBtn)
        btnRow.addView(rightBtn)
        box.addView(btnRow)

        var padLastX = 0f
        var padLastY = 0f
        var padStartX = 0f
        var padStartY = 0f
        var padMoved = false
        val body = TextView(this).apply {
            text = "🖱️ 滑动移动光标\n轻点=左键"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11f
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#88020617"))
                cornerRadius = dp(16).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(5)
            }
            setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        padLastX = ev.rawX; padLastY = ev.rawY
                        padStartX = ev.rawX; padStartY = ev.rawY
                        padMoved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.rawX - padLastX
                        val dy = ev.rawY - padLastY
                        if (kotlin.math.hypot((ev.rawX - padStartX).toDouble(), (ev.rawY - padStartY).toDouble()) > dp(6)) {
                            padMoved = true
                        }
                        padLastX = ev.rawX; padLastY = ev.rawY
                        val sens = 1.8f
                        sendDesktopJson(JSONObject().put("type", "move_rel").put("dx", (dx * sens).roundToInt()).put("dy", (dy * sens).roundToInt()))
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!padMoved) sendMouseBtn("left", "click")
                        true
                    }
                    else -> true
                }
            }
        }
        box.addView(body)
        return box
    }

    private fun buildDesktopPanel(): FrameLayout {
        val frame = FrameLayout(this)

        // Invisible 1x1 EditText that gives Xiaomi Pad's physical keyboard a real Android InputConnection
        // so Chinese Pinyin IME candidate bar works natively on the remote desktop!
        imeProxy = EditText(this).apply {
            layoutParams = FrameLayout.LayoutParams(1, 1)
            alpha = 0f
            isFocusable = true
            isFocusableInTouchMode = true
            showSoftInputOnFocus = false // Suppress virtual keyboard popup on finger tap!
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_NONE

            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (suppressProxyWatcher || s == null || s.isEmpty()) return
                    // Wait while Chinese IME is still composing pinyin!
                    if (BaseInputConnection.getComposingSpanStart(s) != -1) return

                    val committed = s.toString()
                    suppressProxyWatcher = true
                    s.clear()
                    suppressProxyWatcher = false

                    if (committed.isNotEmpty()) {
                        sendDesktopJson(JSONObject().put("type", "text").put("text", committed))
                    }
                }
            })
        }
        frame.addView(imeProxy)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        videoStage = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            setBackgroundColor(Color.parseColor("#020617"))
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                applySurfaceAspectFit()
            }
        }

        // Hardware zero-copy SurfaceView (eliminates TextureView's ~16ms 1-frame GPU composition copy!)
        videoSurfaceView = SurfaceView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    h264Decoder.setSurface(holder.surface)
                    applySurfaceAspectFit()
                }
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    h264Decoder.setSurface(holder.surface)
                }
                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    h264Decoder.setSurface(null)
                }
            })
        }
        videoStage.addView(videoSurfaceView)

        desktopView = DesktopView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            inputListener = object : DesktopView.InputListener {
                override fun onMoveAbs(nx: Float, ny: Float) {
                    if (p2pClient?.sendMoveAbs(nx, ny) != true) {
                        sendDesktopJson(JSONObject().put("type", "move_abs").put("x", nx).put("y", ny))
                    }
                }
                override fun onMoveRel(dx: Int, dy: Int) {
                    sendDesktopJson(JSONObject().put("type", "move_rel").put("dx", dx).put("dy", dy))
                }
                override fun onMouseBtn(button: String, action: String, nx: Float?, ny: Float?) {
                    val o = JSONObject().put("type", "mouse_btn").put("button", button).put("action", action)
                    if (nx != null && ny != null) {
                        o.put("x", nx).put("y", ny)
                    }
                    sendDesktopJson(o)
                }
                override fun onWheel(dy: Int, dx: Int) {
                    sendDesktopJson(JSONObject().put("type", "wheel").put("dy", dy).put("dx", dx))
                }
                override fun onFrameRendered(seq: Int, decMs: Float) {
                    statDecMs = decMs
                    statInCodec = 0
                    renderedCounter.incrementAndGet()
                    sendFrameAck(seq)
                }
                override fun onCanvasInteracted() {
                    if (::btnQuickUnlock.isInitialized && btnQuickUnlock.visibility == View.VISIBLE) {
                        btnQuickUnlock.visibility = View.GONE
                    }
                    if (kbdBar.visibility != View.VISIBLE && currentFocus != imeProxy) {
                        focusImeProxy()
                    }
                }
            }
        }
        videoStage.addView(desktopView)

        hudLabel = TextView(this).apply {
            text = "正在测量实时延迟与帧率..."
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            isClickable = false
            isFocusable = false
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#B80F172A"))
                cornerRadius = dp(6).toFloat()
                setStroke(dp(1), Color.parseColor("#4438BDF8"))
            }
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                topMargin = dp(8)
                leftMargin = dp(8)
            }
            visibility = if (showHud) View.VISIBLE else View.GONE
        }
        videoStage.addView(hudLabel)
        col.addView(videoStage)

        // Optional On-Screen Soft Keyboard & Hotkey Drawer (for phone use without physical keyboard)
        kbdBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#131C31"))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            visibility = View.GONE
        }
        val inputRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        imeInput = EditText(this).apply {
            hint = "手机软键盘输入中文/英文..."
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        inputRow.addView(imeInput)
        inputRow.addView(makeChip("发送", "#2563EB") {
            val txt = imeInput.text.toString()
            if (txt.isNotEmpty()) {
                sendDesktopJson(JSONObject().put("type", "text").put("text", txt))
                imeInput.setText("")
            }
        })
        inputRow.addView(makeChip("回车", "#1E293B") { sendKey("enter") })
        inputRow.addView(makeChip("退格", "#1E293B") { sendKey("backspace") })
        kbdBar.addView(inputRow)

        val hkScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val hkRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val hotkeys = listOf(
            "Esc" to listOf("escape"),
            "Tab" to listOf("tab"),
            "Win" to listOf("win"),
            "Ctrl+C" to listOf("ctrl", "c"),
            "Ctrl+V" to listOf("ctrl", "v"),
            "Ctrl+Z" to listOf("ctrl", "z"),
            "Ctrl+A" to listOf("ctrl", "a"),
            "Alt+Tab" to listOf("alt", "tab"),
            "Win+D" to listOf("win", "d"),
            "截图" to listOf("win", "shift", "s"),
            "Del" to listOf("delete")
        )
        for ((label, keys) in hotkeys) {
            hkRow.addView(makeChip(label, "#1E293B") {
                if (keys.size == 1) sendKey(keys[0]) else sendHotkey(keys)
            })
        }
        hkScroll.addView(hkRow)
        kbdBar.addView(hkScroll)
        col.addView(kbdBar)

        frame.addView(col)
        return frame
    }

    private fun focusImeProxy() {
        if (::imeProxy.isInitialized && panelDesktop.visibility == View.VISIBLE) {
            imeProxy.requestFocus()
        }
    }

    private fun isImeComposing(): Boolean {
        if (!::imeProxy.isInitialized) return false
        val editable = imeProxy.text ?: return false
        return BaseInputConnection.getComposingSpanStart(editable) != -1
    }

    private fun buildFilesPanel(): LinearLayout {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val dScroll = HorizontalScrollView(this)
        drivesRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        dScroll.addView(drivesRow)
        wrap.addView(dScroll)

        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        navRow.addView(makeChip("⬆️上级", "#1E293B") { if (parentDir.isNotBlank()) loadDir(parentDir) })
        pathLabel = TextView(this).apply {
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
            setPadding(dp(8), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        navRow.addView(pathLabel)
        navRow.addView(makeChip("➕文件夹", "#1E293B") { promptMkdir() })
        navRow.addView(makeChip("⬆️上传", "#2563EB") { uploadPicker.launch(arrayOf("*/*")) })
        wrap.addView(navRow)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        filesList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(filesList)
        wrap.addView(scroll)
        return wrap
    }

    private fun buildTerminalPanel(): LinearLayout {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val quickRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (cmd in listOf("dir", "ipconfig", "whoami", "tasklist")) {
            quickRow.addView(makeChip(cmd, "#1E293B") { sendTermCmd(cmd) })
        }
        quickRow.addView(makeChip("🧹清屏", "#1E293B") { termOutput.text = "" })
        wrap.addView(quickRow)

        termScroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#020617"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                .apply { topMargin = dp(6); bottomMargin = dp(6) }
        }
        termOutput = TextView(this).apply {
            setTextColor(Color.parseColor("#E2E8F0"))
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        termScroll.addView(termOutput)
        wrap.addView(termScroll)

        val inRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        termInput = EditText(this).apply {
            hint = "输入 PowerShell 命令..."
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        inRow.addView(termInput)
        inRow.addView(makeChip("执行", "#2563EB") {
            val c = termInput.text.toString()
            termInput.setText("")
            sendTermCmd(c)
        })
        wrap.addView(inRow)
        return wrap
    }

    private fun switchTab(tab: String) {
        panelDesktop.visibility = if (tab == "desktop") View.VISIBLE else View.GONE
        panelFiles.visibility = if (tab == "files") View.VISIBLE else View.GONE
        panelTerminal.visibility = if (tab == "terminal") View.VISIBLE else View.GONE
        desktopToolsGroup.visibility = if (tab == "desktop") View.VISIBLE else View.GONE

        tabBtnDesktop.background = chipBg(if (tab == "desktop") "#2563EB" else "#1E293B")
        tabBtnFiles.background = chipBg(if (tab == "files") "#2563EB" else "#1E293B")
        tabBtnTerminal.background = chipBg(if (tab == "terminal") "#2563EB" else "#1E293B")

        desktopPaused = tab != "desktop"
        sendDesktopConfig()
        if (tab == "desktop") focusImeProxy()
        if (tab == "files" && currentDir.isBlank()) loadDrives()
        if (tab == "terminal" && termWs == null) connectTerminalWS()
    }

    private fun clearImeComposing() {
        if (!::imeProxy.isInitialized) return
        val s = imeProxy.text ?: return
        if (s.isNotEmpty()) {
            suppressProxyWatcher = true
            s.clear()
            suppressProxyWatcher = false
        }
    }

    // --- Hardware Keyboard + Native Chinese IME Coexistence ---
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (panelDesktop.visibility == View.VISIBLE && currentFocus != imeInput) {
            if (currentFocus != imeProxy) {
                imeProxy.requestFocus()
            }

            val keyCode = event.keyCode

            // 1. Hardware PrintScreen & Ctrl/Alt/Meta hotkeys ALWAYS take priority (never swallowed by IME!)
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (keyCode == KeyEvent.KEYCODE_SYSRQ) {
                    clearImeComposing()
                    val keys = mutableListOf<String>()
                    if (event.isCtrlPressed) keys.add("ctrl")
                    if (event.isAltPressed) keys.add("alt")
                    if (event.isShiftPressed) keys.add("shift")
                    if (event.isMetaPressed) keys.add("win")
                    keys.add("printscreen")
                    if (keys.size == 1) sendKey("printscreen") else sendHotkey(keys)
                    return true
                }

                if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) {
                    if (keyCode == KeyEvent.KEYCODE_CTRL_LEFT || keyCode == KeyEvent.KEYCODE_CTRL_RIGHT ||
                        keyCode == KeyEvent.KEYCODE_ALT_LEFT || keyCode == KeyEvent.KEYCODE_ALT_RIGHT ||
                        keyCode == KeyEvent.KEYCODE_SHIFT_LEFT || keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT ||
                        keyCode == KeyEvent.KEYCODE_META_LEFT || keyCode == KeyEvent.KEYCODE_META_RIGHT
                    ) {
                        return super.dispatchKeyEvent(event)
                    }
                    val mainKey = mapSpecialKey(keyCode) ?: keyCodeToAsciiName(keyCode)
                    if (mainKey != null) {
                        clearImeComposing()
                        val keys = mutableListOf<String>()
                        if (event.isCtrlPressed) keys.add("ctrl")
                        if (event.isAltPressed) keys.add("alt")
                        if (event.isShiftPressed) keys.add("shift")
                        if (event.isMetaPressed) keys.add("win")
                        keys.add(mainKey)
                        sendHotkey(keys)
                        return true
                    }
                }
            }

            // 2. While Chinese IME is actively composing pinyin, let tablet IME handle candidate selection
            if (isImeComposing()) {
                return super.dispatchKeyEvent(event)
            }

            if (event.action == KeyEvent.ACTION_DOWN) {
                // Native Escape interception when not composing pinyin -> exits Windows screenshots!
                if (keyCode == KeyEvent.KEYCODE_ESCAPE) {
                    sendKey("escape")
                    return true
                }

                val special = mapNonPrintableSpecialKey(keyCode)
                if (special != null) {
                    sendKey(special)
                    return true
                }
            } else if (event.action == KeyEvent.ACTION_UP &&
                (keyCode == KeyEvent.KEYCODE_ESCAPE || keyCode == KeyEvent.KEYCODE_SYSRQ)
            ) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun keyCodeToAsciiName(code: Int): String? {
        if (code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
            return ('a' + (code - KeyEvent.KEYCODE_A)).toString()
        }
        if (code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            return ('0' + (code - KeyEvent.KEYCODE_0)).toString()
        }
        return when (code) {
            KeyEvent.KEYCODE_MINUS -> "-"
            KeyEvent.KEYCODE_EQUALS -> "="
            KeyEvent.KEYCODE_LEFT_BRACKET -> "["
            KeyEvent.KEYCODE_RIGHT_BRACKET -> "]"
            KeyEvent.KEYCODE_BACKSLASH -> "\\"
            KeyEvent.KEYCODE_SEMICOLON -> ";"
            KeyEvent.KEYCODE_APOSTROPHE -> "'"
            KeyEvent.KEYCODE_COMMA -> ","
            KeyEvent.KEYCODE_PERIOD -> "."
            KeyEvent.KEYCODE_SLASH -> "/"
            KeyEvent.KEYCODE_GRAVE -> "`"
            else -> null
        }
    }

    private fun mapNonPrintableSpecialKey(code: Int): String? = when (code) {
        KeyEvent.KEYCODE_SEARCH -> "f1" // Xiaomi Pad physical keyboard F1 key -> PixPin F1!
        KeyEvent.KEYCODE_SYSRQ -> "printscreen"
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> "enter"
        KeyEvent.KEYCODE_DEL -> "backspace"
        KeyEvent.KEYCODE_FORWARD_DEL -> "delete"
        KeyEvent.KEYCODE_TAB -> "tab"
        KeyEvent.KEYCODE_DPAD_UP -> "arrowup"
        KeyEvent.KEYCODE_DPAD_DOWN -> "arrowdown"
        KeyEvent.KEYCODE_DPAD_LEFT -> "arrowleft"
        KeyEvent.KEYCODE_DPAD_RIGHT -> "arrowright"
        KeyEvent.KEYCODE_MOVE_HOME -> "home"
        KeyEvent.KEYCODE_MOVE_END -> "end"
        KeyEvent.KEYCODE_PAGE_UP -> "pageup"
        KeyEvent.KEYCODE_PAGE_DOWN -> "pagedown"
        KeyEvent.KEYCODE_INSERT -> "insert"
        KeyEvent.KEYCODE_F1 -> "f1"
        KeyEvent.KEYCODE_F2 -> "f2"
        KeyEvent.KEYCODE_F3 -> "f3"
        KeyEvent.KEYCODE_F4 -> "f4"
        KeyEvent.KEYCODE_F5 -> "f5"
        KeyEvent.KEYCODE_F6 -> "f6"
        KeyEvent.KEYCODE_F7 -> "f7"
        KeyEvent.KEYCODE_F8 -> "f8"
        KeyEvent.KEYCODE_F9 -> "f9"
        KeyEvent.KEYCODE_F10 -> "f10"
        KeyEvent.KEYCODE_F11 -> "f11"
        KeyEvent.KEYCODE_F12 -> "f12"
        else -> null
    }

    private fun mapSpecialKey(code: Int): String? =
        if (code == KeyEvent.KEYCODE_SPACE) "space" else mapNonPrintableSpecialKey(code)

    // --- Desktop WebSocket ---
    private fun wsBase(): String = baseUrl.replaceFirst("^http://".toRegex(), "ws://")
        .replaceFirst("^https://".toRegex(), "wss://")

    private fun sendFrameAck(seq: Int) {
        if (p2pClient?.sendAck(seq) != true) {
            val o = JSONObject().put("type", "ack").put("seq", seq)
            if (statRttMs > 0L) o.put("rtt", statRttMs)
            sendDesktopJson(o)
        }
    }

    private fun handleIncomingMediaPacket(arr: ByteArray) {
        if (arr.isEmpty()) return
        val ftype = arr[0].toInt() and 0xFF
        when (ftype) {
            0x04, 0x06 -> {
                val hdrLen = if (ftype == 0x06) 12 else 6
                if (arr.size > hdrLen) {
                    rxBytesCounter.addAndGet(arr.size.toLong())
                    statFrameKB = arr.size / 1024f
                    statMode = "x264零延迟"
                    val w = ((arr[2].toInt() and 0xFF) shl 8) or (arr[3].toInt() and 0xFF)
                    val h = ((arr[4].toInt() and 0xFF) shl 8) or (arr[5].toInt() and 0xFF)
                    if (ftype == 0x06) {
                        val capT = ((arr[8].toInt() and 0xFF) shl 8) or (arr[9].toInt() and 0xFF)
                        val encT = ((arr[10].toInt() and 0xFF) shl 8) or (arr[11].toInt() and 0xFF)
                        statCapMs = capT / 10f
                        statEncMs = encT / 10f
                    }
                    if (w != videoW || h != videoH || !desktopView.h264OverlayMode) {
                        videoW = w
                        videoH = h
                        ui.post {
                            videoSurfaceView.visibility = View.VISIBLE
                            desktopView.h264OverlayMode = true
                            desktopView.updateVideoDimensions(w, h)
                            applySurfaceAspectFit()
                        }
                    }
                    if (!h264Decoder.decodePacket(arr)) {
                        useH264 = false
                        ui.post {
                            videoSurfaceView.visibility = View.GONE
                            desktopView.h264OverlayMode = false
                        }
                        sendDesktopConfig()
                    }
                }
            }
            0x05 -> {
                if (audioEnabled) audioPlayer.playPacket(arr)
            }
            0x01, 0x02, 0x07, 0x08 -> {
                rxBytesCounter.addAndGet(arr.size.toLong())
                statFrameKB = arr.size / 1024f
                statMode = "TurboJPEG分块"
                if (arr.size >= 12 && (ftype == 0x07 || ftype == 0x08)) {
                    videoW = ((arr[2].toInt() and 0xFF) shl 8) or (arr[3].toInt() and 0xFF)
                    videoH = ((arr[4].toInt() and 0xFF) shl 8) or (arr[5].toInt() and 0xFF)
                    val capT = ((arr[8].toInt() and 0xFF) shl 8) or (arr[9].toInt() and 0xFF)
                    val encT = ((arr[10].toInt() and 0xFF) shl 8) or (arr[11].toInt() and 0xFF)
                    statCapMs = capT / 10f
                    statEncMs = encT / 10f
                }
                if (desktopView.h264OverlayMode) {
                    ui.post {
                        videoSurfaceView.visibility = View.GONE
                        desktopView.h264OverlayMode = false
                    }
                }
                desktopView.applyBinaryPacket(arr)
            }
            else -> desktopView.applyBinaryPacket(arr)
        }
    }

    private fun connectDesktopWS() {
        if (destroyed) return
        ui.removeCallbacks(reconnectRunnable)
        val oldWs = desktopWs
        desktopWs = null
        wsConnected = false
        wsConnecting = true
        p2pClient?.close()
        p2pClient = null
        oldWs?.cancel()

        val url = "${wsBase()}/ws/desktop?token=${URLEncoder.encode(sessionToken, "UTF-8")}"
        val req = Request.Builder().url(url).build()
        desktopWs = HostStore.httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== desktopWs) return
                wsConnecting = false
                wsConnected = true
                lastRxAtMs = System.currentTimeMillis()
                reconnectDelayMs = 600L
                ui.post {
                    statusLabel.text = "🟢 $hostName"
                    if (HostStore.getWinPassword(this@RemoteActivity, hostId).isNotEmpty()) {
                        btnQuickUnlock.visibility = View.VISIBLE
                    }
                }
                sendDesktopJson(JSONObject().put("type", "power").put("action", "wake_display"))
                sendDesktopConfig()

                // Launch built-in STUN + IPv6 + LAN UDP P2P hole-punching in background
                val p2p = UdpP2pClient(
                    onFrame = { frameBytes ->
                        lastRxAtMs = System.currentTimeMillis()
                        handleIncomingMediaPacket(frameBytes)
                    },
                    onRttUpdate = { rtt, mode ->
                        statRttMs = rtt
                        statTransport = mode
                    },
                    onPacketLoss = {
                        h264Decoder.notifyPacketLoss()
                    }
                )
                p2pClient = p2p
                p2p.startAndGather { cands ->
                    if (!destroyed && webSocket === desktopWs && cands.length() > 0) {
                        sendDesktopJson(JSONObject().put("type", "p2p_offer").put("candidates", cands))
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (webSocket !== desktopWs) return
                lastRxAtMs = System.currentTimeMillis()
                handleIncomingMediaPacket(bytes.toByteArray())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== desktopWs) return
                lastRxAtMs = System.currentTimeMillis()
                try {
                    val o = JSONObject(text)
                    when (o.optString("type")) {
                        "ping" -> sendDesktopJson(JSONObject().put("type", "pong"))
                        "pong_rtt" -> {
                            val sent = o.optLong("t", 0L)
                            if (sent > 0L && p2pClient?.isActive() != true) {
                                statRttMs = (System.currentTimeMillis() - sent).coerceAtLeast(1L)
                            }
                        }
                        "p2p_answer" -> {
                            val tok = o.optString("token", "")
                            val cands = o.optJSONArray("candidates") ?: JSONArray()
                            p2pClient?.onAnswer(tok, cands)
                        }
                        "p2p_status" -> {
                            val act = o.optBoolean("active", false)
                            statTransport = if (act) o.optString("mode", "P2P-UDP") else "WS/Frp"
                        }
                        "monitors" -> {
                            val arr = o.optJSONArray("monitors") ?: return
                            monitors.clear()
                            for (i in 0 until arr.length()) {
                                val m = arr.getJSONObject(i)
                                monitors.add(m.getInt("id") to "${m.getString("name")} (${m.getInt("width")}x${m.getInt("height")})")
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                // CRITICAL: ignore callbacks from superseded old sockets so they NEVER kill the active connection!
                if (webSocket !== desktopWs) return
                wsConnecting = false
                wsConnected = false
                p2pClient?.close()
                p2pClient = null
                scheduleReconnect(code)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // CRITICAL: ignore callbacks from superseded old sockets so they NEVER kill the active connection!
                if (webSocket !== desktopWs) return
                wsConnecting = false
                wsConnected = false
                p2pClient?.close()
                p2pClient = null
                scheduleReconnect(0)
            }
        })
    }

    private fun scheduleReconnect(code: Int) {
        if (destroyed || code == 4001) return
        ui.post {
            statusLabel.text = "🔴 重连中..."
            ui.removeCallbacks(reconnectRunnable)
            ui.postDelayed(reconnectRunnable, reconnectDelayMs)
            reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(5000L)
        }
    }

    private fun sendDesktopJson(o: JSONObject) {
        desktopWs?.send(o.toString())
    }

    private fun applySurfaceAspectFit() {
        if (!::videoStage.isInitialized || !::videoSurfaceView.isInitialized) return
        val vw = videoStage.width
        val vh = videoStage.height
        if (vw <= 0 || vh <= 0 || videoW <= 0 || videoH <= 0) return
        val scale = minOf(vw.toFloat() / videoW.toFloat(), vh.toFloat() / videoH.toFloat())
        val dw = (videoW * scale).toInt().coerceAtLeast(1)
        val dh = (videoH * scale).toInt().coerceAtLeast(1)
        val lp = videoSurfaceView.layoutParams as? FrameLayout.LayoutParams
        if (lp == null || lp.width != dw || lp.height != dh) {
            videoSurfaceView.layoutParams = FrameLayout.LayoutParams(dw, dh, Gravity.CENTER)
        }
    }

    private fun sendDesktopConfig() {
        sendDesktopJson(
            JSONObject().apply {
                put("type", "config")
                put("monitor_id", monitorId)
                put("scale", scale)
                put("quality", quality)
                put("fps", fps)
                put("bitrate_kbps", bitrateKbps)
                put("codec", if (useH264) "h264" else "tiles")
                put("paused", desktopPaused)
            }
        )
    }

    private fun openPowerDialog() {
        val opts = arrayOf(
            "🔓 指纹一键解锁电脑（自动输密码）",
            "🔒 同步熄屏并锁屏（Win+L + 关屏）",
            "☀️ 点亮 / 唤醒电脑屏幕",
            "🔐 设置电脑开机密码（用于指纹解锁）",
            "🔄 重启电脑（需二次确认）",
            "⏻ 关闭电脑（需二次确认）"
        )
        AlertDialog.Builder(this)
            .setTitle("⚡ 远程电源与安全锁屏")
            .setItems(opts) { _, which ->
                when (which) {
                    0 -> triggerFingerprintUnlock()
                    1 -> { sendDesktopJson(JSONObject().put("type", "power").put("action", "sync_off")); toast("已锁定电脑并关闭屏幕") }
                    2 -> { sendDesktopJson(JSONObject().put("type", "power").put("action", "wake_display")); toast("已点亮电脑屏幕") }
                    3 -> promptSaveWinPassword()
                    4 -> confirmPower("restart", "确定要重启远程电脑吗？")
                    5 -> confirmPower("shutdown", "确定要关闭远程电脑吗？关机后将断开连接。")
                }
                focusImeProxy()
            }.setOnDismissListener { focusImeProxy() }.show()
    }

    private fun promptSaveWinPassword() {
        val inp = EditText(this).apply {
            hint = "输入电脑 Windows 开机 PIN 或密码"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(HostStore.getWinPassword(this@RemoteActivity, hostId))
        }
        AlertDialog.Builder(this)
            .setTitle("🔐 保存电脑锁屏密码（仅存在本机）")
            .setMessage("保存后，每次点亮平板验证指纹即可自动帮电脑输入密码解锁（建议同时在电脑托盘右键「安装为系统服务」以支持锁屏输入）。")
            .setView(inp)
            .setPositiveButton("保存") { _, _ ->
                HostStore.updateWinPassword(this, hostId, inp.text.toString())
                toast(if (inp.text.isNotEmpty()) "已保存电脑密码，支持指纹一键解锁" else "已清除保存的密码")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun triggerFingerprintUnlock() {
        val pw = HostStore.getWinPassword(this, hostId)
        if (pw.isEmpty()) {
            promptSaveWinPassword()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val builder = BiometricPrompt.Builder(this)
                    .setTitle("SunLink 指纹解锁电脑")
                    .setSubtitle("验证通过后将自动向 $hostName 输入开机密码")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    builder.setAllowedAuthenticators(
                        BiometricManager.Authenticators.BIOMETRIC_STRONG or
                            BiometricManager.Authenticators.BIOMETRIC_WEAK or
                            BiometricManager.Authenticators.DEVICE_CREDENTIAL
                    )
                } else {
                    builder.setNegativeButton("取消", mainExecutor) { _, _ -> }
                }
                builder.build().authenticate(
                    CancellationSignal(),
                    mainExecutor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                            btnQuickUnlock.visibility = View.GONE
                            sendDesktopJson(JSONObject().put("type", "unlock_password").put("password", pw))
                            toast("指纹验证通过，正在自动解锁电脑...")
                        }
                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                            if (errorCode != BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED &&
                                errorCode != BiometricPrompt.BIOMETRIC_ERROR_CANCELED &&
                                errorCode != 13
                            ) {
                                toast("验证未完成：$errString")
                            }
                        }
                    }
                )
                return
            } catch (_: Exception) {
            }
        }
        // Fallback if device has no biometric hardware enrolled
        btnQuickUnlock.visibility = View.GONE
        sendDesktopJson(JSONObject().put("type", "unlock_password").put("password", pw))
        toast("正在自动解锁电脑...")
    }

    private fun confirmPower(action: String, msg: String) {
        AlertDialog.Builder(this).setTitle("危险操作确认").setMessage(msg)
            .setPositiveButton("确定执行") { _, _ ->
                sendDesktopJson(JSONObject().put("type", "power").put("action", action))
                toast("已发送指令，3 秒后执行")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun sendMouseBtn(btn: String, act: String) {
        sendDesktopJson(JSONObject().put("type", "mouse_btn").put("button", btn).put("action", act))
    }

    private fun sendKey(key: String) {
        sendDesktopJson(JSONObject().put("type", "key").put("key", key).put("action", "press"))
    }

    private fun sendHotkey(keys: List<String>) {
        sendDesktopJson(JSONObject().put("type", "hotkey").put("keys", JSONArray(keys)))
    }

    // --- Settings & Clipboard Dialogs ---
    private fun openSettingsDialog() {
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setBackgroundColor(Color.parseColor("#0F172A"))
        }
        scroll.addView(box)

        lateinit var dlg: AlertDialog

        fun addSectionTitle(title: String) {
            box.addView(TextView(this).apply {
                text = title
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(4), dp(8), dp(4), dp(4))
            })
        }

        fun addOptionRow(label: String, selected: Boolean, accentHex: String = "#1D4ED8", onClick: () -> Unit) {
            val tv = TextView(this).apply {
                text = if (selected) "✅ $label" else "　 $label"
                setTextColor(Color.WHITE)
                textSize = 14f
                setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
                setPadding(dp(12), dp(11), dp(12), dp(11))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (selected) accentHex else "#1E293B"))
                    cornerRadius = dp(8).toFloat()
                    if (selected) setStroke(dp(1), Color.parseColor("#60A5FA"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
                setOnClickListener {
                    dlg.dismiss()
                    onClick()
                }
            }
            box.addView(tv)
        }

        val isUltra = (fps >= 55 && scale >= 0.95)
        val isLow = (fps <= 35 && scale <= 0.75)
        val isBalanced = !isUltra && !isLow

        addSectionTitle("画质与帧率预设")
        addOptionRow("⚡ 超清原画 60帧 (100%原生 / 5.0Mbps)${if (isUltra) "  【当前】" else ""}", isUltra) {
            useH264 = true; videoSurfaceView.visibility = View.VISIBLE; scale = 1.00; bitrateKbps = 5000; fps = 60
            sendDesktopConfig(); focusImeProxy()
        }
        addOptionRow("🚀 均衡高清 45帧 (85%缩放 / 2.5Mbps)${if (isBalanced) "  【当前】" else ""}", isBalanced) {
            useH264 = true; videoSurfaceView.visibility = View.VISIBLE; scale = 0.85; bitrateKbps = 2500; fps = 45
            sendDesktopConfig(); focusImeProxy()
        }
        addOptionRow("🌐 省流极速 30帧 (70%缩放 / 1.4Mbps)${if (isLow) "  【当前】" else ""}", isLow) {
            useH264 = true; videoSurfaceView.visibility = View.VISIBLE; scale = 0.70; bitrateKbps = 1400; fps = 30
            sendDesktopConfig(); focusImeProxy()
        }

        addSectionTitle("锁屏与安全")
        addOptionRow(
            "🔒 同步熄屏与退出自动锁屏：${if (syncScreenOff) "已开启（切后台不锁）" else "已关闭"}",
            syncScreenOff,
            "#065F46"
        ) {
            syncScreenOff = !syncScreenOff
            toast(if (syncScreenOff) "已开启同步熄屏与退出自动锁屏" else "已关闭同步熄屏自动锁屏")
            focusImeProxy()
        }
        val hasPw = HostStore.getWinPassword(this, hostId).isNotEmpty()
        addOptionRow(
            "🔐 电脑开机密码（指纹解锁）：${if (hasPw) "已保存（点击修改）" else "未设置（点击设置）"}",
            hasPw,
            "#065F46"
        ) {
            promptSaveWinPassword()
        }

        if (monitors.isNotEmpty()) {
            addSectionTitle("显示器切换")
            for ((id, name) in monitors) {
                val cur = (monitorId == id)
                addOptionRow("🖥️ $name [$id]${if (cur) "  【当前】" else ""}", cur) {
                    monitorId = id
                    sendDesktopConfig()
                    focusImeProxy()
                }
            }
        }

        dlg = AlertDialog.Builder(this)
            .setTitle("⚙️ 画质、锁屏与显示器设置")
            .setView(scroll)
            .setNegativeButton("关闭", null)
            .setOnDismissListener { focusImeProxy() }
            .create()
        dlg.show()
    }

    private fun openClipboardDialog() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val localText = try {
            cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
        } catch (_: Exception) {
            ""
        }

        val box = EditText(this).apply {
            hint = "正在读取电脑剪贴板..."
            minLines = 4
            if (localText.isNotEmpty()) setText(localText)
        }
        thread {
            try {
                val req = Request.Builder().url("$baseUrl/api/clipboard")
                    .header("X-Session-Token", sessionToken).get().build()
                val resp = HostStore.httpClient.newCall(req).execute()
                val txt = JSONObject(resp.body?.string() ?: "{}").optString("text", "")
                resp.close()
                if (txt.isNotEmpty()) {
                    ui.post {
                        if (box.text.isNullOrEmpty()) box.setText(txt)
                        box.hint = "电脑剪贴板：$txt"
                    }
                }
            } catch (_: Exception) {
            }
        }
        AlertDialog.Builder(this)
            .setTitle("📋 双向剪贴板同步")
            .setMessage(if (localText.isNotEmpty()) "已自动读取本机刚复制的内容（可直接点「发送到电脑」），也可点「读取电脑」拉取电脑剪贴板。" else "可直接粘贴或输入文字发送到电脑，或读取电脑剪贴板。")
            .setView(box)
            .setPositiveButton("📤 发送到电脑") { _, _ ->
                val txt = box.text.toString()
                thread {
                    try {
                        val req = Request.Builder().url("$baseUrl/api/clipboard")
                            .header("X-Session-Token", sessionToken)
                            .post(JSONObject().put("text", txt).toString().toRequestBody("application/json".toMediaType()))
                            .build()
                        HostStore.httpClient.newCall(req).execute().close()
                        ui.post { toast("已发送到电脑剪贴板") }
                    } catch (_: Exception) {
                    }
                }
            }
            .setNeutralButton("📥 读取电脑并复制") { _, _ ->
                thread {
                    try {
                        val req = Request.Builder().url("$baseUrl/api/clipboard")
                            .header("X-Session-Token", sessionToken).get().build()
                        val resp = HostStore.httpClient.newCall(req).execute()
                        val txt = JSONObject(resp.body?.string() ?: "{}").optString("text", "")
                        resp.close()
                        ui.post {
                            cm.setPrimaryClip(ClipData.newPlainText("SunLink", txt))
                            toast(if (txt.isNotEmpty()) "已将电脑剪贴板复制到本机" else "电脑剪贴板为空")
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            .setNegativeButton("关闭", null)
            .setOnDismissListener { focusImeProxy() }
            .show()
    }

    // --- File Manager ---
    private fun loadDrives() {
        thread {
            try {
                val req = Request.Builder().url("$baseUrl/api/files/drives")
                    .header("X-Session-Token", sessionToken).get().build()
                val resp = HostStore.httpClient.newCall(req).execute()
                val o = JSONObject(resp.body?.string() ?: "{}")
                resp.close()
                val home = o.optString("home", "")
                val arr = o.optJSONArray("drives") ?: JSONArray()
                ui.post {
                    drivesRow.removeAllViews()
                    drivesRow.addView(makeChip("📥默认下载", "#1E293B") { loadDir(home) })
                    for (i in 0 until arr.length()) {
                        val d = arr.getJSONObject(i)
                        val p = d.getString("path")
                        drivesRow.addView(makeChip("💽${d.getString("label")}", "#1E293B") { loadDir(p) })
                    }
                    if (currentDir.isBlank()) loadDir(home)
                }
            } catch (e: Exception) {
                ui.post { toast("加载盘符失败：${e.message}") }
            }
        }
    }

    private fun loadDir(path: String) {
        thread {
            try {
                val url = "$baseUrl/api/files/list?path=${URLEncoder.encode(path, "UTF-8")}"
                val req = Request.Builder().url(url).header("X-Session-Token", sessionToken).get().build()
                val resp = HostStore.httpClient.newCall(req).execute()
                val o = JSONObject(resp.body?.string() ?: "{}")
                resp.close()
                currentDir = o.optString("path", path)
                parentDir = o.optString("parent", "")
                val items = o.optJSONArray("items") ?: JSONArray()
                ui.post {
                    pathLabel.text = currentDir
                    filesList.removeAllViews()
                    for (i in 0 until items.length()) {
                        val it = items.getJSONObject(i)
                        val isDir = it.getBoolean("is_dir")
                        val name = it.getString("name")
                        val itemPath = it.getString("path")
                        val row = TextView(this).apply {
                            text = if (isDir) "📁  $name" else "📄  $name (${formatSize(it.optLong("size"))})"
                            setTextColor(Color.WHITE)
                            textSize = 14f
                            setPadding(dp(10), dp(12), dp(10), dp(12))
                            setOnClickListener {
                                if (isDir) loadDir(itemPath) else downloadFile(itemPath, name)
                            }
                            setOnLongClickListener {
                                promptDelete(itemPath, name)
                                true
                            }
                        }
                        filesList.addView(row)
                    }
                }
            } catch (e: Exception) {
                ui.post { toast("打开目录失败：${e.message}") }
            }
        }
    }

    private fun downloadFile(remotePath: String, fileName: String) {
        toast("开始下载：$fileName")
        thread {
            try {
                val url = "$baseUrl/api/files/download?path=${URLEncoder.encode(remotePath, "UTF-8")}"
                val req = Request.Builder().url(url).header("X-Session-Token", sessionToken).get().build()
                val resp = HostStore.httpClient.newCall(req).execute()
                val savedHint: String
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/SunLink")
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw Exception("无法写入系统下载目录")
                    contentResolver.openOutputStream(uri)?.use { out ->
                        resp.body?.byteStream()?.use { inp -> inp.copyTo(out) }
                    }
                    savedHint = "Download/SunLink/$fileName"
                } else {
                    val dlDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
                    val outFile = File(dlDir, fileName)
                    resp.body?.byteStream()?.use { inp ->
                        outFile.outputStream().use { out -> inp.copyTo(out) }
                    }
                    savedHint = outFile.absolutePath
                }
                resp.close()
                ui.post { Toast.makeText(this, "下载完成，已保存至：\n$savedHint", Toast.LENGTH_LONG).show() }
            } catch (e: Exception) {
                ui.post { toast("下载失败：${e.message}") }
            }
        }
    }

    private fun uploadSelectedUri(uri: Uri) {
        toast("正在上传至电脑目录：$currentDir")
        thread {
            try {
                var fileName = "upload.bin"
                contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (c.moveToFirst() && idx >= 0) fileName = c.getString(idx)
                }
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@thread
                val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                    .addFormDataPart("files", fileName, bytes.toRequestBody("application/octet-stream".toMediaType()))
                    .build()
                val url = "$baseUrl/api/files/upload?dir=${URLEncoder.encode(currentDir, "UTF-8")}"
                val req = Request.Builder().url(url).header("X-Session-Token", sessionToken).post(body).build()
                HostStore.httpClient.newCall(req).execute().close()
                ui.post {
                    Toast.makeText(this, "上传完成，已保存到电脑：\n$currentDir\\$fileName", Toast.LENGTH_LONG).show()
                    loadDir(currentDir)
                }
            } catch (e: Exception) {
                ui.post { toast("上传失败：${e.message}") }
            }
        }
    }

    private fun promptMkdir() {
        val inp = EditText(this).apply { hint = "输入文件夹名称" }
        AlertDialog.Builder(this).setTitle("新建文件夹").setView(inp)
            .setPositiveButton("创建") { _, _ ->
                val name = inp.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                thread {
                    try {
                        val req = Request.Builder().url("$baseUrl/api/files/mkdir")
                            .header("X-Session-Token", sessionToken)
                            .post(JSONObject().put("dir", currentDir).put("name", name).toString().toRequestBody("application/json".toMediaType()))
                            .build()
                        HostStore.httpClient.newCall(req).execute().close()
                        ui.post { loadDir(currentDir) }
                    } catch (_: Exception) {
                    }
                }
            }.setNegativeButton("取消", null).show()
    }

    private fun promptDelete(path: String, name: String) {
        AlertDialog.Builder(this).setTitle("删除确认").setMessage("确定删除「$name」吗？")
            .setPositiveButton("删除") { _, _ ->
                thread {
                    try {
                        val req = Request.Builder().url("$baseUrl/api/files/delete")
                            .header("X-Session-Token", sessionToken)
                            .post(JSONObject().put("path", path).toString().toRequestBody("application/json".toMediaType()))
                            .build()
                        HostStore.httpClient.newCall(req).execute().close()
                        ui.post { loadDir(currentDir) }
                    } catch (_: Exception) {
                    }
                }
            }.setNegativeButton("取消", null).show()
    }

    // --- Terminal WebSocket ---
    private fun connectTerminalWS() {
        val url = "${wsBase()}/ws/terminal?token=${URLEncoder.encode(sessionToken, "UTF-8")}&shell=powershell"
        termWs = HostStore.httpClient.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val o = JSONObject(text)
                    if (o.optString("type") == "output") {
                        val chunk = o.optString("data")
                        ui.post {
                            termOutput.append(chunk)
                            termScroll.post { termScroll.fullScroll(View.FOCUS_DOWN) }
                        }
                    }
                } catch (_: Exception) {
                }
            }
        })
    }

    private fun sendTermCmd(cmd: String) {
        if (termWs == null) connectTerminalWS()
        termOutput.append("> $cmd\n")
        termWs?.send(JSONObject().put("type", "input").put("data", cmd).toString())
    }

    private fun chipBg(bgHex: String) = GradientDrawable().apply {
        setColor(Color.parseColor(bgHex))
        cornerRadius = dp(7).toFloat()
    }

    private fun makeChip(label: String, bgHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 11.5f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            background = chipBg(bgHex)
            setPadding(dp(9), dp(5), dp(9), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(5) }
            setOnClickListener { onClick() }
        }
    }

    private fun formatSize(b: Long): String {
        if (b < 1024) return "$b B"
        val kb = b / 1024.0
        if (kb < 1024) return "%.1f KB".format(kb)
        val mb = kb / 1024.0
        if (mb < 1024) return "%.1f MB".format(mb)
        return "%.2f GB".format(mb / 1024.0)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        if (syncScreenOff && !syncedOffBeforeResume && !isChangingConfigurations && desktopWs != null) {
            syncedOffBeforeResume = true
            sendDesktopJson(JSONObject().put("type", "power").put("action", "sync_off"))
            try { Thread.sleep(60L) } catch (_: Exception) {}
        }
        destroyed = true
        try { unregisterReceiver(screenOffReceiver) } catch (_: Exception) {}
        ui.removeCallbacks(hudTicker)
        ui.removeCallbacks(reconnectRunnable)
        p2pClient?.close()
        p2pClient = null
        val ws = desktopWs
        desktopWs = null
        ws?.close(1000, "closed")
        termWs?.close(1000, "closed")
        h264Decoder.release()
        audioPlayer.release()
        desktopView.releaseBitmap()
        super.onDestroy()
    }
}
