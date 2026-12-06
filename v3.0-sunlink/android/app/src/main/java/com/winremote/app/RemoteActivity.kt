package com.winremote.app

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.Surface
import android.view.TextureView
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

class RemoteActivity : AppCompatActivity() {

    private lateinit var baseUrl: String
    private lateinit var sessionToken: String
    private lateinit var hostName: String

    // Single unified compact top bar + Fullscreen exit button
    private lateinit var topBarScroll: HorizontalScrollView
    private lateinit var desktopToolsGroup: LinearLayout
    private lateinit var btnExitFullscreen: Button
    private var isFullscreen = false

    // Tab buttons for visual active state
    private lateinit var tabBtnDesktop: Button
    private lateinit var tabBtnFiles: Button
    private lateinit var tabBtnTerminal: Button

    private lateinit var desktopView: DesktopView
    private lateinit var videoTextureView: TextureView
    private lateinit var h264Decoder: H264Decoder
    private val audioPlayer = AudioPlayer()
    private var videoSurface: Surface? = null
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

    // Desktop WS
    private var desktopWs: WebSocket? = null
    private var monitorId = 0
    private var scale = 0.80
    private var quality = 65
    private var fps = 28
    private var bitrateKbps = 1800
    private var useH264 = true
    private var audioEnabled = false
    private var privacyEnabled = false
    private var syncScreenOff = true
    private var desktopPaused = false
    private var monitors = mutableListOf<Pair<Int, String>>()

    private val ui = Handler(Looper.getMainLooper())
    private var reconnectDelayMs = 1000L
    private var destroyed = false

    private val uploadPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) uploadSelectedUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        hostName = intent.getStringExtra("host_name") ?: "Windows"
        baseUrl = intent.getStringExtra("base_url") ?: ""
        sessionToken = intent.getStringExtra("session_token") ?: ""

        h264Decoder = H264Decoder {
            sendDesktopJson(JSONObject().put("type", "ack"))
        }

        buildUI()
        focusImeProxy()
        connectDesktopWS()
    }

    override fun onStart() {
        super.onStart()
        // When waking tablet/phone back up, automatically wake the PC display so user can input password/control
        if (desktopWs != null) {
            sendDesktopJson(JSONObject().put("type", "power").put("action", "wake_display"))
        }
    }

    override fun onStop() {
        super.onStop()
        // Sync screen-off: when tablet/phone turns off screen or goes background, turn off PC display backlight
        if (syncScreenOff && !isChangingConfigurations && !isFinishing) {
            sendDesktopJson(JSONObject().put("type", "power").put("action", "monitor_off"))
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

        // Desktop-specific controls placed right in the SAME single row!
        desktopToolsGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        desktopToolsGroup.addView(makeChip("⛶全屏", "#1E293B") { setFullscreenMode(true) })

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

        lateinit var modeBtn: Button
        modeBtn = makeChip("👆触控板", "#1D4ED8") {
            desktopView.trackpadMode = !desktopView.trackpadMode
            modeBtn.text = if (desktopView.trackpadMode) "👆触控板" else "🎯直触"
            modeBtn.background = chipBg(if (desktopView.trackpadMode) "#1D4ED8" else "#1E293B")
            focusImeProxy()
        }
        desktopToolsGroup.addView(modeBtn)

        desktopToolsGroup.addView(makeChip("右键", "#1E293B") { sendMouseBtn("right", "click"); focusImeProxy() })
        desktopToolsGroup.addView(makeChip("双击", "#1E293B") { sendMouseBtn("left", "dblclick"); focusImeProxy() })
        desktopToolsGroup.addView(makeChip("Esc", "#1E293B") { sendKey("escape"); focusImeProxy() })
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
        desktopToolsGroup.addView(makeChip("⚙️画质", "#1E293B") { openSettingsDialog() })
        desktopToolsGroup.addView(makeChip("🔄释键", "#1E293B") {
            sendDesktopJson(JSONObject().put("type", "release_all"))
            toast("已释放所有按键")
            focusImeProxy()
        })

        topRow.addView(desktopToolsGroup)
        topRow.addView(makeChip("✕", "#7F1D1D") { finish() })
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

        // Floating translucent "Exit Fullscreen" pill in top-right corner (only visible in Fullscreen!)
        btnExitFullscreen = Button(this).apply {
            text = "↙ 退出全屏"
            setTextColor(Color.WHITE)
            textSize = 11f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#990F172A"))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.parseColor("#6660A5FA"))
            }
            setPadding(dp(10), dp(5), dp(10), dp(5))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(10)
                rightMargin = dp(10)
            }
            visibility = View.GONE
            setOnClickListener { setFullscreenMode(false) }
        }
        outerFrame.addView(btnExitFullscreen)

        setContentView(outerFrame)
    }

    private fun setFullscreenMode(enable: Boolean) {
        isFullscreen = enable
        topBarScroll.visibility = if (enable) View.GONE else View.VISIBLE
        btnExitFullscreen.visibility = if (enable) View.VISIBLE else View.GONE

        WindowCompat.setDecorFitsSystemWindows(window, !enable)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (enable) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        focusImeProxy()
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

        val videoStage = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            setBackgroundColor(Color.parseColor("#020617"))
        }

        videoTextureView = TextureView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    videoSurface?.release()
                    videoSurface = Surface(st)
                    h264Decoder.setSurface(videoSurface)
                    applyTextureAspectFit()
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                    applyTextureAspectFit()
                }
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    h264Decoder.setSurface(null)
                    videoSurface?.release()
                    videoSurface = null
                    return true
                }
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
        videoStage.addView(videoTextureView)

        desktopView = DesktopView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            inputListener = object : DesktopView.InputListener {
                override fun onMoveAbs(nx: Float, ny: Float) {
                    sendDesktopJson(JSONObject().put("type", "move_abs").put("x", nx).put("y", ny))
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
                override fun onFrameRendered() {
                    sendDesktopJson(JSONObject().put("type", "ack"))
                }
                override fun onCanvasInteracted() {
                    if (kbdBar.visibility != View.VISIBLE) {
                        focusImeProxy()
                    }
                }
            }
        }
        videoStage.addView(desktopView)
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

    // --- Hardware Keyboard + Native Chinese IME Coexistence ---
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (panelDesktop.visibility == View.VISIBLE && currentFocus != imeInput) {
            // Ensure imeProxy holds focus so Chinese IME stays active for physical keyboard
            if (currentFocus != imeProxy) {
                imeProxy.requestFocus()
            }

            // While Chinese IME is actively composing pinyin, let the tablet's IME handle
            // candidate selection (Space, 1-9, Backspace, Enter, Arrows, Esc) naturally!
            if (isImeComposing()) {
                return super.dispatchKeyEvent(event)
            }

            if (event.action == KeyEvent.ACTION_DOWN) {
                val keyCode = event.keyCode
                // Native Escape interception when not composing pinyin -> exits Windows screenshots!
                if (keyCode == KeyEvent.KEYCODE_ESCAPE) {
                    sendKey("escape")
                    return true
                }

                // Hotkey combos with Ctrl / Alt / Meta -> atomic hotkey to Windows
                if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) {
                    if (keyCode == KeyEvent.KEYCODE_CTRL_LEFT || keyCode == KeyEvent.KEYCODE_CTRL_RIGHT ||
                        keyCode == KeyEvent.KEYCODE_ALT_LEFT || keyCode == KeyEvent.KEYCODE_ALT_RIGHT ||
                        keyCode == KeyEvent.KEYCODE_SHIFT_LEFT || keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT ||
                        keyCode == KeyEvent.KEYCODE_META_LEFT || keyCode == KeyEvent.KEYCODE_META_RIGHT
                    ) {
                        return super.dispatchKeyEvent(event)
                    }
                    val keys = mutableListOf<String>()
                    if (event.isCtrlPressed) keys.add("ctrl")
                    if (event.isAltPressed) keys.add("alt")
                    if (event.isShiftPressed) keys.add("shift")
                    if (event.isMetaPressed) keys.add("win")
                    val mainKey = mapSpecialKey(keyCode) ?: keyCodeToAsciiName(keyCode)
                    if (mainKey != null) {
                        keys.add(mainKey)
                        sendHotkey(keys)
                        return true
                    }
                }

                // Special non-printable keys (Enter, Backspace, Tab, Arrows, Delete, F1-F12)
                // Note: Space & printable letters/numbers are NOT intercepted here so they flow
                // into imeProxy for Chinese Pinyin IME & English input!
                val special = mapNonPrintableSpecialKey(keyCode)
                if (special != null) {
                    sendKey(special)
                    return true
                }
            } else if (event.action == KeyEvent.ACTION_UP && event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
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
        return null
    }

    private fun mapNonPrintableSpecialKey(code: Int): String? = when (code) {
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

    private fun connectDesktopWS() {
        if (destroyed) return
        desktopWs?.cancel()
        val url = "${wsBase()}/ws/desktop?token=${URLEncoder.encode(sessionToken, "UTF-8")}"
        val req = Request.Builder().url(url).build()
        desktopWs = HostStore.httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                reconnectDelayMs = 1000L
                ui.post { statusLabel.text = "🟢 $hostName" }
                sendDesktopJson(JSONObject().put("type", "power").put("action", "wake_display"))
                sendDesktopConfig()
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val arr = bytes.toByteArray()
                if (arr.isEmpty()) return
                when (arr[0].toInt() and 0xFF) {
                    0x04 -> {
                        if (arr.size >= 6) {
                            val w = ((arr[2].toInt() and 0xFF) shl 8) or (arr[3].toInt() and 0xFF)
                            val h = ((arr[4].toInt() and 0xFF) shl 8) or (arr[5].toInt() and 0xFF)
                            if (w != videoW || h != videoH || !desktopView.h264OverlayMode) {
                                videoW = w
                                videoH = h
                                ui.post {
                                    desktopView.h264OverlayMode = true
                                    desktopView.updateVideoDimensions(w, h)
                                    applyTextureAspectFit()
                                }
                            }
                            if (!h264Decoder.decodePacket(arr)) {
                                // Fallback seamlessly to dirty-tile JPEG if device codec rejects stream
                                useH264 = false
                                ui.post { desktopView.h264OverlayMode = false }
                                sendDesktopConfig()
                            }
                        }
                    }
                    0x05 -> {
                        if (audioEnabled) audioPlayer.playPacket(arr)
                    }
                    0x01, 0x02 -> {
                        if (desktopView.h264OverlayMode) {
                            ui.post { desktopView.h264OverlayMode = false }
                        }
                        desktopView.applyBinaryPacket(arr)
                    }
                    else -> desktopView.applyBinaryPacket(arr)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val o = JSONObject(text)
                    when (o.optString("type")) {
                        "ping" -> sendDesktopJson(JSONObject().put("type", "pong"))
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
                scheduleReconnect(code)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                scheduleReconnect(0)
            }
        })
    }

    private fun scheduleReconnect(code: Int) {
        if (destroyed || code == 4001) return
        ui.post {
            statusLabel.text = "🔴 重连中..."
            ui.postDelayed({ connectDesktopWS() }, reconnectDelayMs)
            reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(8000L)
        }
    }

    private fun sendDesktopJson(o: JSONObject) {
        desktopWs?.send(o.toString())
    }

    private fun applyTextureAspectFit() {
        val vw = videoTextureView.width.toFloat()
        val vh = videoTextureView.height.toFloat()
        if (vw <= 0f || vh <= 0f || videoW <= 0 || videoH <= 0) return
        val videoAspect = videoW.toFloat() / videoH.toFloat()
        val viewAspect = vw / vh
        val sx: Float
        val sy: Float
        if (videoAspect > viewAspect) {
            sx = 1f
            sy = viewAspect / videoAspect
        } else {
            sx = videoAspect / viewAspect
            sy = 1f
        }
        val m = Matrix()
        m.setScale(sx, sy, vw / 2f, vh / 2f)
        videoTextureView.setTransform(m)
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
            "🌙 关闭电脑屏幕（仅熄屏不锁机）",
            "☀️ 点亮 / 唤醒电脑屏幕",
            "🔒 锁定电脑（Win+L）",
            "🔄 重启电脑（需二次确认）",
            "⏻ 关闭电脑（需二次确认）"
        )
        AlertDialog.Builder(this)
            .setTitle("⚡ 远程电源与屏幕控制")
            .setItems(opts) { _, which ->
                when (which) {
                    0 -> { sendDesktopJson(JSONObject().put("type", "power").put("action", "monitor_off")); toast("已关闭电脑屏幕") }
                    1 -> { sendDesktopJson(JSONObject().put("type", "power").put("action", "wake_display")); toast("已点亮电脑屏幕") }
                    2 -> { sendDesktopJson(JSONObject().put("type", "power").put("action", "lock")); toast("已锁定电脑") }
                    3 -> confirmPower("restart", "确定要重启远程电脑吗？")
                    4 -> confirmPower("shutdown", "确定要关闭远程电脑吗？关机后将断开连接。")
                }
                focusImeProxy()
            }.setOnDismissListener { focusImeProxy() }.show()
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
        val items = mutableListOf<String>()
        items.add("画质：超清 H.264 (100%缩放 / 3Mbps / 30FPS)")
        items.add("画质：均衡流畅 H.264 (80%缩放 / 1.8Mbps / 28FPS)")
        items.add("画质：省流量极速 H.264 (65%缩放 / 1.0Mbps / 24FPS)")
        items.add("切换编码：当前为 ${if (useH264) "H.264 视频流" else "分块图片流"}（点击切换）")
        items.add("同步熄屏：${if (syncScreenOff) "已开启（平板熄屏时电脑自动熄屏）" else "已关闭"}（点击切换）")
        for ((id, name) in monitors) {
            items.add("切换显示器：$name [$id]")
        }
        AlertDialog.Builder(this)
            .setTitle("画面、编码与显示器设置")
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> { useH264 = true; scale = 1.00; bitrateKbps = 3000; fps = 30 }
                    1 -> { useH264 = true; scale = 0.80; bitrateKbps = 1800; fps = 28 }
                    2 -> { useH264 = true; scale = 0.65; bitrateKbps = 1000; fps = 24 }
                    3 -> {
                        useH264 = !useH264
                        if (!useH264) desktopView.h264OverlayMode = false
                    }
                    4 -> {
                        syncScreenOff = !syncScreenOff
                        toast(if (syncScreenOff) "已开启同步熄屏" else "已关闭同步熄屏")
                    }
                    else -> {
                        val mIdx = which - 5
                        if (mIdx in monitors.indices) monitorId = monitors[mIdx].first
                    }
                }
                sendDesktopConfig()
                focusImeProxy()
            }.setOnDismissListener { focusImeProxy() }.show()
    }

    private fun openClipboardDialog() {
        val box = EditText(this).apply {
            hint = "正在读取电脑剪贴板..."
            minLines = 4
        }
        thread {
            try {
                val req = Request.Builder().url("$baseUrl/api/clipboard")
                    .header("X-Session-Token", sessionToken).get().build()
                val resp = HostStore.httpClient.newCall(req).execute()
                val txt = JSONObject(resp.body?.string() ?: "{}").optString("text", "")
                resp.close()
                ui.post { box.setText(txt) }
            } catch (_: Exception) {
            }
        }
        AlertDialog.Builder(this)
            .setTitle("剪贴板同步")
            .setView(box)
            .setPositiveButton("发送到电脑") { _, _ ->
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
            .setNeutralButton("复制到本机") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("WinRemote", box.text.toString()))
                toast("已复制到平板/手机剪贴板")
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
                    drivesRow.addView(makeChip("🏠用户目录", "#1E293B") { loadDir(home) })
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
                val dlDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
                val outFile = File(dlDir, fileName)
                resp.body?.byteStream()?.use { inp ->
                    outFile.outputStream().use { out -> inp.copyTo(out) }
                }
                resp.close()
                ui.post { toast("下载完成：${outFile.absolutePath}") }
            } catch (e: Exception) {
                ui.post { toast("下载失败：${e.message}") }
            }
        }
    }

    private fun uploadSelectedUri(uri: Uri) {
        toast("正在上传文件...")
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
                    toast("上传完成：$fileName")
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
        destroyed = true
        desktopWs?.close(1000, "closed")
        termWs?.close(1000, "closed")
        h264Decoder.release()
        videoSurface?.release()
        audioPlayer.release()
        desktopView.releaseBitmap()
        super.onDestroy()
    }
}
