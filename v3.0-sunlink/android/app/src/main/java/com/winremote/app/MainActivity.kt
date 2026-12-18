package com.winremote.app

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.UUID
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var listContainer: LinearLayout
    private var hosts = mutableListOf<HostEntry>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B1120"))
            setPadding(dp(18), dp(20), dp(18), dp(18))
        }

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "☀️ SunLink  v3.6"
            setTextColor(Color.WHITE)
            textSize = 22f
            paint.isFakeBoldText = true
        })
        titleCol.addView(TextView(this).apply {
            text = "Fullsun 旗舰版 · 熄屏不断网 / 长按拖拽修复 / 指纹自动解锁 · ${HostStore.getDeviceName(this@MainActivity)}"
            setTextColor(Color.parseColor("#FBBF24"))
            textSize = 12f
        })
        header.addView(titleCol)

        val addBtn = makeButton("+ 添加电脑", "#2563EB") { showHostDialog(null) }
        header.addView(addBtn)
        root.addView(header)

        // Scrollable host list
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(16) }
        }
        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listContainer)
        root.addView(scroll)

        setContentView(root)
        refreshList()
    }

    override fun onResume() {
        super.onResume()
        refreshList()
    }

    private fun refreshList() {
        hosts = HostStore.loadHosts(this)
        listContainer.removeAllViews()

        if (hosts.isEmpty()) {
            listContainer.addView(TextView(this).apply {
                text = "还没有添加电脑。\n\n点击右上角「+ 添加电脑」，填入 SakuraFrp 地址（如 https://frp-use.com:56925）或局域网地址（如 http://192.168.1.5:8765）即可随时一键连接。"
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 14f
                setPadding(dp(12), dp(40), dp(12), dp(20))
                gravity = Gravity.CENTER
            })
            return
        }

        for (host in hosts) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#131C31"))
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(1), Color.parseColor("#28354D"))
                }
                setPadding(dp(16), dp(14), dp(16), dp(14))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(TextView(this).apply {
                text = "🖥️  ${host.name}"
                setTextColor(Color.WHITE)
                textSize = 16f
                paint.isFakeBoldText = true
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (host.winPassword.isNotBlank()) {
                topRow.addView(TextView(this).apply {
                    text = "🔐指纹解锁  "
                    setTextColor(Color.parseColor("#FBBF24"))
                    textSize = 11f
                })
            }
            if (host.deviceToken.isNotBlank()) {
                topRow.addView(TextView(this).apply {
                    text = "已信任"
                    setTextColor(Color.parseColor("#4ADE80"))
                    textSize = 11f
                })
            }
            card.addView(topRow)

            card.addView(TextView(this).apply {
                text = host.url
                setTextColor(Color.parseColor("#60A5FA"))
                textSize = 13f
                setPadding(0, dp(4), 0, 0)
            })

            card.setOnClickListener { connectToHost(host) }
            card.setOnLongClickListener {
                showHostDialog(host)
                true
            }
            listContainer.addView(card)
        }
    }

    private fun showHostDialog(existing: HostEntry?) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }
        val nameInput = EditText(this).apply {
            hint = "名称（如：宿舍电脑 - SakuraFrp）"
            setText(existing?.name ?: "")
        }
        val urlInput = EditText(this).apply {
            hint = "地址（如：https://frp-use.com:56925）"
            setText(existing?.url ?: "")
        }
        val pwInput = EditText(this).apply {
            hint = "电脑 Windows 开机/锁屏密码（选填，用于指纹一键解锁）"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(existing?.winPassword ?: "")
        }
        box.addView(nameInput)
        box.addView(urlInput)
        box.addView(pwInput)

        val builder = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "添加电脑连接" else "编辑电脑连接与开机密码")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val name = nameInput.text.toString().trim().ifBlank { "Windows 电脑" }
                val rawUrl = urlInput.text.toString().trim()
                val winPw = pwInput.text.toString()
                if (rawUrl.isBlank()) {
                    Toast.makeText(this, "请填写连接地址", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val norm = HostStore.normalizeUrl(rawUrl)
                if (existing == null) {
                    hosts.add(HostEntry(UUID.randomUUID().toString(), name, norm, "", winPw))
                } else {
                    existing.name = name
                    existing.url = norm
                    existing.winPassword = winPw
                }
                HostStore.saveHosts(this, hosts)
                refreshList()
            }
            .setNegativeButton("取消", null)

        if (existing != null) {
            builder.setNeutralButton("删除") { _, _ ->
                hosts.removeAll { it.id == existing.id }
                HostStore.saveHosts(this, hosts)
                refreshList()
            }
        }
        builder.show()
    }

    private fun connectToHost(host: HostEntry) {
        val dlg = AlertDialog.Builder(this)
            .setTitle("正在连接 ${host.name}")
            .setMessage("正在验证设备信任状态...\n如果是首次连接，请在电脑弹窗中点击「是(Y)」永久信任。")
            .setCancelable(true)
            .create()
        dlg.show()

        thread {
            try {
                val base = HostStore.normalizeUrl(host.url)
                val payload = JSONObject().apply {
                    put("device_id", HostStore.getDeviceId(this@MainActivity))
                    put("device_name", HostStore.getDeviceName(this@MainActivity))
                    if (host.deviceToken.isNotBlank()) put("device_token", host.deviceToken)
                }.toString()

                val req = Request.Builder()
                    .url("$base/api/auth/connect")
                    .post(payload.toRequestBody("application/json".toMediaType()))
                    .build()

                val resp = HostStore.httpClient.newCall(req).execute()
                val body = resp.body?.string() ?: "{}"
                resp.close()

                var data = JSONObject(body)
                if (data.optString("status") == "pending") {
                    val reqId = data.optString("request_id")
                    for (i in 0 until 5) {
                        if (!dlg.isShowing) return@thread
                        val pollReq = Request.Builder()
                            .url("$base/api/auth/status/$reqId")
                            .get()
                            .build()
                        val pollResp = HostStore.httpClient.newCall(pollReq).execute()
                        val pollBody = pollResp.body?.string() ?: "{}"
                        pollResp.close()
                        data = JSONObject(pollBody)
                        if (data.optString("status") != "pending") break
                    }
                }

                runOnUiThread {
                    if (dlg.isShowing) dlg.dismiss()
                    when (data.optString("status")) {
                        "approved" -> {
                            val sessionTok = data.optString("session_token")
                            val devTok = data.optString("device_token", "")
                            if (devTok.isNotBlank()) {
                                HostStore.updateDeviceToken(this, host.id, devTok)
                            }
                            val intent = Intent(this, RemoteActivity::class.java).apply {
                                putExtra("host_id", host.id)
                                putExtra("host_name", host.name)
                                putExtra("base_url", base)
                                putExtra("session_token", sessionTok)
                            }
                            startActivity(intent)
                        }
                        "denied" -> Toast.makeText(this, "电脑端拒绝了本次连接", Toast.LENGTH_LONG).show()
                        else -> Toast.makeText(this, "等待电脑确认超时，请重试", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (dlg.isShowing) dlg.dismiss()
                    Toast.makeText(this, "连接失败：${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun makeButton(label: String, bgHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 13f
            isAllCaps = false
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(14), dp(6), dp(14), dp(6))
            setOnClickListener { onClick() }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
