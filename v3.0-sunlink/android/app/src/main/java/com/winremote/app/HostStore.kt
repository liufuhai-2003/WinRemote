package com.winremote.app

import android.content.Context
import android.os.Build
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class HostEntry(
    val id: String,
    var name: String,
    var url: String,
    var deviceToken: String = "",
    var winPassword: String = ""
)

object HostStore {
    private const val PREFS = "winremote_prefs"
    private const val KEY_HOSTS = "hosts_json"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_DEVICE_NAME = "device_name"

    fun getDeviceId(ctx: Context): String {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var id = sp.getString(KEY_DEVICE_ID, null)
        if (id.isNullOrBlank()) {
            id = UUID.randomUUID().toString()
            sp.edit().putString(KEY_DEVICE_ID, id).apply()
        }
        return id
    }

    fun getDeviceName(ctx: Context): String {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = sp.getString(KEY_DEVICE_NAME, null)
        if (!saved.isNullOrBlank()) return saved
        val model = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        return if (model.isNotBlank()) model else "Android 设备"
    }

    fun setDeviceName(ctx: Context, name: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_DEVICE_NAME, name.trim()).apply()
    }

    fun loadHosts(ctx: Context): MutableList<HostEntry> {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = sp.getString(KEY_HOSTS, "[]") ?: "[]"
        val list = mutableListOf<HostEntry>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    HostEntry(
                        id = o.optString("id", UUID.randomUUID().toString()),
                        name = o.optString("name", "Windows 电脑"),
                        url = o.optString("url", ""),
                        deviceToken = o.optString("device_token", ""),
                        winPassword = o.optString("win_password", "")
                    )
                )
            }
        } catch (_: Exception) {
        }
        return list
    }

    fun saveHosts(ctx: Context, hosts: List<HostEntry>) {
        val arr = JSONArray()
        for (h in hosts) {
            arr.put(
                JSONObject().apply {
                    put("id", h.id)
                    put("name", h.name)
                    put("url", normalizeUrl(h.url))
                    put("device_token", h.deviceToken)
                    if (h.winPassword.isNotEmpty()) put("win_password", h.winPassword)
                }
            )
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_HOSTS, arr.toString()).apply()
    }

    fun updateDeviceToken(ctx: Context, hostId: String, token: String) {
        val hosts = loadHosts(ctx)
        hosts.find { it.id == hostId }?.let {
            it.deviceToken = token
            saveHosts(ctx, hosts)
        }
    }

    fun getWinPassword(ctx: Context, hostId: String): String {
        return loadHosts(ctx).find { it.id == hostId }?.winPassword ?: ""
    }

    fun updateWinPassword(ctx: Context, hostId: String, pw: String) {
        val hosts = loadHosts(ctx)
        hosts.find { it.id == hostId }?.let {
            it.winPassword = pw
            saveHosts(ctx, hosts)
        }
    }

    fun normalizeUrl(raw: String): String {
        var u = raw.trim().trimEnd('/')
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            u = if (u.startsWith("192.168.") || u.startsWith("10.") || u.startsWith("100.") || u.startsWith("127.")) {
                "http://$u"
            } else {
                "https://$u"
            }
        }
        return u
    }

    /**
     * OkHttpClient configured to accept self-signed certificates (e.g. SakuraFrp auto-HTTPS)
     * for user-configured personal hosts, with clean WebSocket ping keepalive.
     */
    val httpClient: OkHttpClient by lazy {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf<TrustManager>(trustAll), SecureRandom())

        val tcpNoDelayFactory = object : SocketFactory() {
            private val delegate = SocketFactory.getDefault()
            override fun createSocket(): Socket = delegate.createSocket().apply { tcpNoDelay = true }
            override fun createSocket(host: String, port: Int): Socket = delegate.createSocket(host, port).apply { tcpNoDelay = true }
            override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
                delegate.createSocket(host, port, localHost, localPort).apply { tcpNoDelay = true }
            override fun createSocket(host: InetAddress, port: Int): Socket = delegate.createSocket(host, port).apply { tcpNoDelay = true }
            override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
                delegate.createSocket(address, port, localAddress, localPort).apply { tcpNoDelay = true }
        }

        OkHttpClient.Builder()
            .socketFactory(tcpNoDelayFactory)
            .sslSocketFactory(sslContext.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
    }
}
