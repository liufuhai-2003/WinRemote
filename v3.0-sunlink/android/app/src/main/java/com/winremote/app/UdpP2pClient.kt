package com.winremote.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Built-in Zero-Dependency UDP P2P Engine (Global IPv6 + STUN Public IPv4 + LAN IPv4):
 * - Gathers local IPv4, publicly routable IPv6 (CERNET2 / 5G), and RFC 5389 STUN candidates on one dual-stack socket
 * - Performs simultaneous bidirectional UDP hole-punching with 64-bit session token authentication
 * - Reassembles <=1160-byte MTU-safe media fragments with instant PLI keyframe recovery on packet loss
 * - Automatically falls back to WebSocket (SakuraFrp) if UDP is completely blocked
 */
class UdpP2pClient(
    private val onFrame: (ByteArray) -> Unit,
    private val onRttUpdate: (rttMs: Long, mode: String) -> Unit,
    private val onPacketLoss: () -> Unit = {}
) {
    companion object {
        private const val MAGIC0: Byte = 0x53 // 'S'
        private const val MAGIC1: Byte = 0x4C // 'L'
        private const val TYPE_PING: Byte = 0x10
        private const val TYPE_PONG: Byte = 0x11
        private const val TYPE_ACK: Byte = 0x12
        private const val TYPE_PLI: Byte = 0x13
        private const val TYPE_MOVE: Byte = 0x14
        private const val TYPE_DATA: Byte = 0x20

        private val STUN_SERVERS = listOf(
            "stun.miwifi.com" to 3478,
            "stun.qq.com" to 3478,
            "stun.cloudflare.com" to 3478
        )
    }

    private data class CandidateTarget(val addr: InetSocketAddress, val kind: String)

    private class ReassemblySlot {
        var msgId: Int = -1
        var fragCnt: Int = 0
        var gotCnt: Int = 0
        var totalBytes: Int = 0
        var createdMs: Long = 0L
        var chunks: Array<ByteArray?> = emptyArray()

        fun reset(id: Int, count: Int, now: Long) {
            msgId = id
            fragCnt = count
            gotCnt = 0
            totalBytes = 0
            createdMs = now
            chunks = arrayOfNulls(count)
        }

        fun clear() {
            msgId = -1
            fragCnt = 0
            gotCnt = 0
            totalBytes = 0
            chunks = emptyArray()
        }
    }

    private val closed = AtomicBoolean(false)
    private val lock = Any()
    private var socket: DatagramSocket? = null

    @Volatile private var token8: Long = 0L
    @Volatile private var hasToken = false
    @Volatile private var bestPeer: InetSocketAddress? = null
    @Volatile private var bestKind: String = "UDP"
    @Volatile private var bestRttMs: Long = 999_999L
    @Volatile private var verified = false
    @Volatile private var lastRxMs = 0L
    @Volatile private var lastPliSentMs = 0L

    private var peerTargets = listOf<CandidateTarget>()
    private val slots = Array(6) { ReassemblySlot() }

    fun isActive(): Boolean {
        if (closed.get() || !verified || bestPeer == null) return false
        return (System.currentTimeMillis() - lastRxMs) <= 3200L
    }

    fun activeLabel(): String = if (isActive()) "P2P-$bestKind" else "WS/Frp"

    /** Gathers candidates on a fresh dual-stack UDP socket, starts read loop, and invokes callback with offer JSONArray. */
    fun startAndGather(onReady: (JSONArray) -> Unit) {
        thread(name = "SunLinkP2PGather") {
            try {
                val ds = DatagramSocket(0)
                try {
                    ds.receiveBufferSize = 1024 * 1024
                    ds.sendBufferSize = 512 * 1024
                } catch (_: Exception) {
                }
                if (closed.get()) {
                    ds.close()
                    return@thread
                }
                socket = ds
                val cands = gatherCandidates(ds)
                if (!closed.get()) {
                    startReadThread(ds)
                    onReady(cands)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun isCGNATorVPN(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        return a == 100 && b in 64..127
    }

    private fun gatherCandidates(ds: DatagramSocket): JSONArray {
        val out = JSONArray()
        val seen = HashSet<String>()
        val port = ds.localPort

        fun addCand(addrStr: String, kind: String) {
            if (addrStr.isNotBlank() && seen.add(addrStr)) {
                out.put(JSONObject().put("addr", addrStr).put("kind", kind))
            }
        }

        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val ia = addrs.nextElement()
                    if (ia.isLoopbackAddress || ia.isLinkLocalAddress || ia.isMulticastAddress) continue
                    when (ia) {
                        is Inet4Address -> {
                            val ip = ia.hostAddress ?: continue
                            if (!ip.startsWith("169.254.") && !isCGNATorVPN(ip)) {
                                addCand("$ip:$port", "LAN")
                            }
                        }
                        is Inet6Address -> {
                            // Strip Android %wlan0 / %rmnet_data0 scope suffix so Windows can parse it!
                            val raw = (ia.hostAddress ?: continue).substringBefore('%')
                            val low = raw.lowercase()
                            if (!ia.isSiteLocalAddress &&
                                !low.startsWith("fe80") &&
                                !low.startsWith("fc") &&
                                !low.startsWith("fd") &&
                                !low.startsWith("::")
                            ) {
                                addCand("[$raw]:$port", "IPv6")
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }

        // Fast RFC 5389 STUN query on the exact same DatagramSocket (max ~350ms)
        try {
            val req = ByteArray(20)
            req[0] = 0x00; req[1] = 0x01
            req[2] = 0x00; req[3] = 0x00
            req[4] = 0x21; req[5] = 0x12; req[6] = 0xA4.toByte(); req[7] = 0x42
            val rng = SecureRandom()
            val tx = ByteArray(12)
            rng.nextBytes(tx)
            System.arraycopy(tx, 0, req, 8, 12)

            var sentAny = false
            for ((host, sp) in STUN_SERVERS) {
                try {
                    val ips = InetAddress.getAllByName(host)
                    val v4 = ips.firstOrNull { it is Inet4Address } ?: continue
                    ds.send(DatagramPacket(req, req.size, v4, sp))
                    sentAny = true
                } catch (_: Exception) {
                }
            }

            if (sentAny) {
                val deadline = System.currentTimeMillis() + 260L
                val rbuf = ByteArray(512)
                while (System.currentTimeMillis() < deadline && !closed.get()) {
                    val rem = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(30)
                    ds.soTimeout = rem
                    val dp = DatagramPacket(rbuf, rbuf.size)
                    try {
                        ds.receive(dp)
                    } catch (_: Exception) {
                        break
                    }
                    val stunAddr = parseStunResponse(rbuf, dp.length)
                    if (stunAddr != null) {
                        addCand(stunAddr, "STUN")
                        break
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                ds.soTimeout = 0
            } catch (_: Exception) {
            }
        }

        return out
    }

    private fun parseStunResponse(b: ByteArray, len: Int): String? {
        if (len < 20 || b[0] != 0x01.toByte() || b[1] != 0x01.toByte()) return null
        if (b[4] != 0x21.toByte() || b[5] != 0x12.toByte() || b[6] != 0xA4.toByte() || b[7] != 0x42.toByte()) return null
        val msgLen = ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
        val end = minOf(len, 20 + msgLen)
        var pos = 20
        var fallback: String? = null
        while (pos + 4 <= end) {
            val attrType = ((b[pos].toInt() and 0xFF) shl 8) or (b[pos + 1].toInt() and 0xFF)
            val attrLen = ((b[pos + 2].toInt() and 0xFF) shl 8) or (b[pos + 3].toInt() and 0xFF)
            pos += 4
            if (pos + attrLen > end) break
            if (attrType == 0x0020 && attrLen >= 8 && b[pos + 1].toInt() == 0x01) {
                val port = (((b[pos + 2].toInt() and 0xFF) shl 8) or (b[pos + 3].toInt() and 0xFF)) xor 0x2112
                val ip0 = (b[pos + 4].toInt() and 0xFF) xor 0x21
                val ip1 = (b[pos + 5].toInt() and 0xFF) xor 0x12
                val ip2 = (b[pos + 6].toInt() and 0xFF) xor 0xA4
                val ip3 = (b[pos + 7].toInt() and 0xFF) xor 0x42
                return "$ip0.$ip1.$ip2.$ip3:$port"
            } else if (attrType == 0x0001 && attrLen >= 8 && b[pos + 1].toInt() == 0x01) {
                val port = ((b[pos + 2].toInt() and 0xFF) shl 8) or (b[pos + 3].toInt() and 0xFF)
                val ip0 = b[pos + 4].toInt() and 0xFF
                val ip1 = b[pos + 5].toInt() and 0xFF
                val ip2 = b[pos + 6].toInt() and 0xFF
                val ip3 = b[pos + 7].toInt() and 0xFF
                fallback = "$ip0.$ip1.$ip2.$ip3:$port"
            }
            pos += (attrLen + 3) and -4
        }
        return fallback
    }

    fun onAnswer(tokenHex: String, hostCands: JSONArray) {
        if (closed.get() || tokenHex.length != 16) return
        try {
            token8 = java.lang.Long.parseUnsignedLong(tokenHex, 16)
            hasToken = true
        } catch (_: Exception) {
            return
        }

        thread(name = "SunLinkP2PPunch") {
            val parsed = ArrayList<CandidateTarget>()
            val seen = HashSet<String>()
            for (i in 0 until hostCands.length()) {
                val o = hostCands.optJSONObject(i) ?: continue
                val raw = o.optString("addr", "").trim()
                val kind = o.optString("kind", "UDP").ifBlank { "UDP" }
                if (raw.isEmpty() || !seen.add(raw)) continue
                val isa = parseSocketAddr(raw)
                val hostIp = isa?.address?.hostAddress ?: ""
                if (isa != null && !isCGNATorVPN(hostIp)) {
                    parsed.add(CandidateTarget(isa, kind))
                }
            }
            if (parsed.isEmpty()) return@thread
            synchronized(lock) { peerTargets = parsed }

            // Rapid simultaneous hole-punch burst
            for (step in 0 until 10) {
                if (closed.get()) return@thread
                for (t in parsed) sendPing(t.addr, t.kind)
                try {
                    Thread.sleep(65L)
                } catch (_: Exception) {
                    return@thread
                }
            }

            // Steady 1s keepalive / background re-punch loop
            while (!closed.get()) {
                try {
                    Thread.sleep(1000L)
                } catch (_: Exception) {
                    return@thread
                }
                if (closed.get()) return@thread
                val peer = bestPeer
                if (isActive() && peer != null) {
                    sendPing(peer, bestKind)
                } else {
                    val list = synchronized(lock) { peerTargets }
                    for (t in list) sendPing(t.addr, t.kind)
                }
            }
        }
    }

    private fun parseSocketAddr(raw: String): InetSocketAddress? {
        return try {
            val host: String
            val portStr: String
            if (raw.startsWith("[")) {
                val closeIdx = raw.indexOf(']')
                if (closeIdx <= 1 || closeIdx + 2 > raw.length || raw[closeIdx + 1] != ':') return null
                host = raw.substring(1, closeIdx)
                portStr = raw.substring(closeIdx + 2)
            } else {
                val colon = raw.lastIndexOf(':')
                if (colon <= 0) return null
                host = raw.substring(0, colon)
                portStr = raw.substring(colon + 1)
            }
            val port = portStr.toIntOrNull() ?: return null
            if (port !in 1..65535) return null
            InetSocketAddress(InetAddress.getByName(host), port)
        } catch (_: Exception) {
            null
        }
    }

    private fun sendPing(target: InetSocketAddress, kind: String) {
        val ds = socket ?: return
        if (closed.get() || !hasToken) return
        try {
            val kb = kind.toByteArray(Charsets.UTF_8)
            val klen = minOf(kb.size, 16)
            val pkt = ByteArray(21 + klen)
            pkt[0] = MAGIC0; pkt[1] = MAGIC1
            pkt[2] = TYPE_PING; pkt[3] = 0
            writeLongBE(pkt, 4, token8)
            writeLongBE(pkt, 12, System.currentTimeMillis())
            pkt[20] = klen.toByte()
            System.arraycopy(kb, 0, pkt, 21, klen)
            ds.send(DatagramPacket(pkt, pkt.size, target))
        } catch (_: Exception) {
        }
    }

    fun sendAck(seq: Int): Boolean {
        val ds = socket ?: return false
        val peer = bestPeer ?: return false
        if (!isActive() || !hasToken) return false
        return try {
            val pkt = ByteArray(14)
            pkt[0] = MAGIC0; pkt[1] = MAGIC1
            pkt[2] = TYPE_ACK; pkt[3] = 0
            writeLongBE(pkt, 4, token8)
            pkt[12] = ((seq ushr 8) and 0xFF).toByte()
            pkt[13] = (seq and 0xFF).toByte()
            threadSend(ds, pkt, peer)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun sendMoveAbs(nx: Float, ny: Float): Boolean {
        val ds = socket ?: return false
        val peer = bestPeer ?: return false
        if (!isActive() || !hasToken) return false
        return try {
            val ux = (nx.coerceIn(0f, 1f) * 65535f).toInt().coerceIn(0, 65535)
            val uy = (ny.coerceIn(0f, 1f) * 65535f).toInt().coerceIn(0, 65535)
            val pkt = ByteArray(16)
            pkt[0] = MAGIC0; pkt[1] = MAGIC1
            pkt[2] = TYPE_MOVE; pkt[3] = 0
            writeLongBE(pkt, 4, token8)
            pkt[12] = ((ux ushr 8) and 0xFF).toByte()
            pkt[13] = (ux and 0xFF).toByte()
            pkt[14] = ((uy ushr 8) and 0xFF).toByte()
            pkt[15] = (uy and 0xFF).toByte()
            threadSend(ds, pkt, peer)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun sendPLI() {
        onPacketLoss()
        val now = System.currentTimeMillis()
        if (now - lastPliSentMs < 220L) return
        lastPliSentMs = now
        val ds = socket ?: return
        val peer = bestPeer ?: return
        if (!hasToken) return
        try {
            val pkt = ByteArray(12)
            pkt[0] = MAGIC0; pkt[1] = MAGIC1
            pkt[2] = TYPE_PLI; pkt[3] = 0
            writeLongBE(pkt, 4, token8)
            ds.send(DatagramPacket(pkt, pkt.size, peer))
        } catch (_: Exception) {
        }
    }

    // Android forbids network send() on the UI main thread; dispatch UI-originated UDP packets cleanly
    private val sendExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private fun threadSend(ds: DatagramSocket, pkt: ByteArray, peer: InetSocketAddress) {
        if (closed.get()) return
        try {
            sendExecutor.execute {
                if (!closed.get()) {
                    try {
                        ds.send(DatagramPacket(pkt, pkt.size, peer))
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun promotePeer(raddr: InetSocketAddress, kindHint: String, rttMs: Long) {
        val resolvedKind = if (kindHint.isNotBlank()) {
            kindHint
        } else if (raddr.address is Inet6Address) {
            "IPv6"
        } else if (raddr.address.isSiteLocalAddress) {
            "LAN"
        } else {
            "STUN"
        }
        lastRxMs = System.currentTimeMillis()
        synchronized(lock) {
            val cur = bestPeer
            if (cur == null) {
                bestPeer = raddr
                bestKind = resolvedKind
                if (rttMs > 0) bestRttMs = rttMs
            } else if (cur == raddr) {
                if (rttMs > 0) bestRttMs = rttMs
            } else if (rttMs > 0 && rttMs + 5 < bestRttMs) {
                bestPeer = raddr
                bestKind = resolvedKind
                bestRttMs = rttMs
            }
        }
    }

    private fun startReadThread(ds: DatagramSocket) {
        thread(name = "SunLinkP2PRead") {
            val buf = ByteArray(2048)
            while (!closed.get()) {
                val dp = DatagramPacket(buf, buf.size)
                try {
                    ds.receive(dp)
                } catch (_: Exception) {
                    if (closed.get()) break
                    continue
                }
                val n = dp.length
                if (n < 12 || buf[0] != MAGIC0 || buf[1] != MAGIC1) continue
                if (!hasToken || readLongBE(buf, 4) != token8) continue

                val raddr = (dp.socketAddress as? InetSocketAddress) ?: continue
                lastRxMs = System.currentTimeMillis()

                when (buf[2]) {
                    TYPE_PING -> {
                        val pong = buf.copyOfRange(0, n)
                        pong[2] = TYPE_PONG
                        try {
                            ds.send(DatagramPacket(pong, pong.size, raddr))
                        } catch (_: Exception) {
                        }
                        var kh = ""
                        if (n >= 21) {
                            val kl = buf[20].toInt() and 0xFF
                            if (21 + kl <= n) kh = String(buf, 21, kl, Charsets.UTF_8)
                        }
                        promotePeer(raddr, kh, 0L)
                        verified = true
                    }

                    TYPE_PONG -> {
                        var rtt = 1L
                        if (n >= 20) {
                            val sent = readLongBE(buf, 12)
                            val d = System.currentTimeMillis() - sent
                            if (d in 1L..10_000L) rtt = d
                        }
                        var kh = ""
                        if (n >= 21) {
                            val kl = buf[20].toInt() and 0xFF
                            if (21 + kl <= n) kh = String(buf, 21, kl, Charsets.UTF_8)
                        }
                        promotePeer(raddr, kh, rtt)
                        verified = true
                        onRttUpdate(rtt, "P2P-$bestKind")
                    }

                    TYPE_DATA -> {
                        if (n <= 18) continue
                        verified = true
                        val msgId = ((buf[12].toInt() and 0xFF) shl 8) or (buf[13].toInt() and 0xFF)
                        val fragIdx = ((buf[14].toInt() and 0xFF) shl 8) or (buf[15].toInt() and 0xFF)
                        val fragCnt = ((buf[16].toInt() and 0xFF) shl 8) or (buf[17].toInt() and 0xFF)
                        if (fragCnt <= 0 || fragCnt > 1024 || fragIdx >= fragCnt) continue

                        if (fragCnt == 1) {
                            onFrame(buf.copyOfRange(18, n))
                            continue
                        }
                        handleFragment(msgId, fragIdx, fragCnt, buf.copyOfRange(18, n))
                    }
                }
            }
        }
    }

    private fun handleFragment(msgId: Int, fragIdx: Int, fragCnt: Int, chunk: ByteArray) {
        val now = System.currentTimeMillis()
        var slot: ReassemblySlot? = null

        for (s in slots) {
            if (s.msgId == msgId && s.fragCnt == fragCnt) {
                slot = s
                break
            }
        }
        if (slot == null) {
            // Pick an empty slot or evict the oldest incomplete slot
            var oldest = slots[0]
            for (s in slots) {
                if (s.msgId == -1) {
                    oldest = s
                    break
                }
                if (s.createdMs < oldest.createdMs) {
                    oldest = s
                }
            }
            if (oldest.msgId != -1 && oldest.gotCnt < oldest.fragCnt) {
                // Previous multi-fragment frame lost a UDP packet -> request immediate IDR refresh!
                sendPLI()
            }
            oldest.reset(msgId, fragCnt, now)
            slot = oldest
        }

        if (slot.chunks[fragIdx] == null) {
            slot.chunks[fragIdx] = chunk
            slot.gotCnt++
            slot.totalBytes += chunk.size
        }

        if (slot.gotCnt == slot.fragCnt) {
            val out = ByteArray(slot.totalBytes)
            var pos = 0
            for (c in slot.chunks) {
                if (c == null) {
                    slot.clear()
                    sendPLI()
                    return
                }
                System.arraycopy(c, 0, out, pos, c.size)
                pos += c.size
            }
            slot.clear()
            onFrame(out)
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        try {
            sendExecutor.shutdownNow()
        } catch (_: Exception) {
        }
    }

    private fun writeLongBE(b: ByteArray, off: Int, v: Long) {
        b[off] = (v ushr 56).toByte()
        b[off + 1] = (v ushr 48).toByte()
        b[off + 2] = (v ushr 40).toByte()
        b[off + 3] = (v ushr 32).toByte()
        b[off + 4] = (v ushr 24).toByte()
        b[off + 5] = (v ushr 16).toByte()
        b[off + 6] = (v ushr 8).toByte()
        b[off + 7] = v.toByte()
    }

    private fun readLongBE(b: ByteArray, off: Int): Long {
        return ((b[off].toLong() and 0xFFL) shl 56) or
            ((b[off + 1].toLong() and 0xFFL) shl 48) or
            ((b[off + 2].toLong() and 0xFFL) shl 40) or
            ((b[off + 3].toLong() and 0xFFL) shl 32) or
            ((b[off + 4].toLong() and 0xFFL) shl 24) or
            ((b[off + 5].toLong() and 0xFFL) shl 16) or
            ((b[off + 6].toLong() and 0xFFL) shl 8) or
            (b[off + 7].toLong() and 0xFFL)
    }
}
