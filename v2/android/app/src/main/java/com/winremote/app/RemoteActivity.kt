package com.winremote.app

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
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

    private lateinit var desktopView: DesktopView
    private lateinit var statusLabel: TextView
    private lateinit var kbdBar: LinearLayout
    private lateinit var imeInput: EditText

    // Panels
    private lateinit var panelDesktop: LinearLayout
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
    private var fps = 20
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

        buildUI()
        connectDesktopWS()
    }

    private fun buildUI() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B1120"))
        }

        // Top Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#131C31"))
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }

        statusLabel = TextView(this).apply {
            text = "● $hostName"
            setTextColor(Color.parseColor("#4ADE80"))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        topBar.addView(statusLabel)

        topBar.addView(makeChip("🖥️桌面", "#2563EB") { switchTab("desktop") })
        topBar.addView(makeChip("📁文件", "#1E293B") { switchTab("files") })
        topBar.addView(makeChip("⌨️终端", "#1E293B") { switchTab("terminal") })
        topBar.addView(makeChip("✕", "#7F1D1D") { finish() })
        root.addView(topBar)

        val content = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        panelDesktop = buildDesktopPanel()
        panelFiles = buildFilesPanel().apply { visibility = View.GONE }
        panelTerminal = buildTerminalPanel().apply { visibility = View.GONE }

        content.addView(panelDesktop)
        content.addView(panelFiles)
        content.addView(panelTerminal)
        root.addView(content)

        setContentView(root)
    }

    private fun buildDesktopPanel(): LinearLayout {
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Compact tool strip
        val toolScroll = HorizontalScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F172A"))
            isHorizontalScrollBarEnabled = false
        }
        val tools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }

        lateinit var modeBtn: Button
        modeBtn = makeChip("👆触控板", "#1D4ED8") {
            desktopView.trackpadMode = !desktopView.trackpadMode
            modeBtn.text = if (desktopView.trackpadMode) "👆触控板" else "🎯直触"
        }
        tools.addView(modeBtn)
        tools.addView(makeChip("右键", "#1E293B") { sendMouseBtn("right", "click") })
        tools.addView(makeChip("双击", "#1E293B") { sendMouseBtn("left", "dblclick") })
        tools.addView(makeChip("Esc", "#1E293B") { sendKey("escape") })
        tools.addView(makeChip("⌨️输入", "#1E293B") {
            kbdBar.visibility = if (kbdBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            if (kbdBar.visibility == View.VISIBLE) imeInput.requestFocus()
        })
        tools.addView(makeChip("📋剪贴板", "#1E293B") { openClipboardDialog() })
        tools.addView(makeChip("⚙️画质", "#1E293B") { openSettingsDialog() })
        tools.addView(makeChip("🔄释键", "#1E293B") {
            sendDesktopJson(JSONObject().put("type", "release_all"))
            toast("已释放所有按键")
        })
        toolScroll.addView(tools)
        wrap.addView(toolScroll)

        // Desktop Canvas
        desktopView = DesktopView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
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
            }
        }
        wrap.addView(desktopView)

        // Collapsible Chinese IME + Hotkey Drawer
        kbdBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#131C31"))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            visibility = View.GONE
        }
        val inputRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        imeInput = EditText(this).apply {
            hint = "输入中文/英文发送至电脑..."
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
        wrap.addView(kbdBar)

        return wrap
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

        desktopPaused = tab != "desktop"
        sendDesktopConfig()
        if (tab == "files" && currentDir.isBlank()) loadDrives()
        if (tab == "terminal" && termWs == null) connectTerminalWS()
    }

    // --- Native Hardware Keyboard Interception (Fixes Esc & shortcuts on Xiaomi Pad!) ---
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (panelDesktop.visibility == View.VISIBLE && currentFocus != imeInput) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                val keyCode = event.keyCode
                // Native Escape interception — exits Windows screenshots 100% reliably!
                if (keyCode == KeyEvent.KEYCODE_ESCAPE) {
                    sendKey("escape")
                    return true
                }
                if (keyCode == KeyEvent.KEYCODE_CTRL_LEFT || keyCode == KeyEvent.KEYCODE_CTRL_RIGHT ||
                    keyCode == KeyEvent.KEYCODE_ALT_LEFT || keyCode == KeyEvent.KEYCODE_ALT_RIGHT ||
                    keyCode == KeyEvent.KEYCODE_SHIFT_LEFT || keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT ||
                    keyCode == KeyEvent.KEYCODE_META_LEFT || keyCode == KeyEvent.KEYCODE_META_RIGHT
                ) {
                    return true
                }

                val mapped = mapSpecialKey(keyCode)
                if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) {
                    val keys = mutableListOf<String>()
                    if (event.isCtrlPressed) keys.add("ctrl")
                    if (event.isAltPressed) keys.add("alt")
                    if (event.isShiftPressed) keys.add("shift")
                    if (event.isMetaPressed) keys.add("win")
                    val mainKey = mapped ?: event.unicodeChar.takeIf { it > 0 }?.toChar()?.toString()
                    if (mainKey != null) {
                        keys.add(mainKey)
                        sendHotkey(keys)
                        return true
                    }
                }

                if (mapped != null) {
                    sendKey(mapped)
                    return true
                }

                val ch = event.unicodeChar
                if (ch > 0 && !Character.isISOControl(ch)) {
                    sendDesktopJson(JSONObject().put("type", "text").put("text", String(Character.toChars(ch))))
                    return true
                }
            } else if (event.action == KeyEvent.ACTION_UP && event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun mapSpecialKey(code: Int): String? = when (code) {
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> "enter"
        KeyEvent.KEYCODE_DEL -> "backspace"
        KeyEvent.KEYCODE_FORWARD_DEL -> "delete"
        KeyEvent.KEYCODE_TAB -> "tab"
        KeyEvent.KEYCODE_ESCAPE -> "escape"
        KeyEvent.KEYCODE_SPACE -> "space"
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
                sendDesktopConfig()
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                desktopView.applyBinaryPacket(bytes.toByteArray())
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

    private fun sendDesktopConfig() {
        sendDesktopJson(
            JSONObject().apply {
                put("type", "config")
                put("monitor_id", monitorId)
                put("scale", scale)
                put("quality", quality)
                put("fps", fps)
                put("paused", desktopPaused)
            }
        )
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
        items.add("画质：高清 (85% / 24FPS)")
        items.add("画质：均衡推荐 (65% / 20FPS)")
        items.add("画质：极速省流量 (45% / 15FPS)")
        for ((id, name) in monitors) {
            items.add("切换显示器：$name [$id]")
        }
        AlertDialog.Builder(this)
            .setTitle("画面与显示器设置")
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> { scale = 0.90; quality = 80; fps = 24 }
                    1 -> { scale = 0.80; quality = 65; fps = 20 }
                    2 -> { scale = 0.60; quality = 45; fps = 15 }
                    else -> {
                        val mIdx = which - 3
                        if (mIdx in monitors.indices) monitorId = monitors[mIdx].first
                    }
                }
                sendDesktopConfig()
                toast("已应用画面设置")
            }.show()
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

    private fun makeChip(label: String, bgHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 12f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(8).toFloat()
            }
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(6) }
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
        desktopView.releaseBitmap()
        super.onDestroy()
    }
}
