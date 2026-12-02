package io.github.jqssun.airplay.audio

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Sends DACP (Digital Audio Control Protocol) commands back to the AirPlay sender.
 * Resolves the sender's control port via mDNS, then sends HTTP GET requests.
 */
class DacpController(ctx: Context) {

    private val main = Handler(Looper.getMainLooper())
    private val nsdManager = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    // Before Android 14 NsdService allows one pending resolve per NsdManager and never times it out,
    // so one the sender doesn't answer blocks every later one with FAILURE_ALREADY_ACTIVE until the
    // process restarts; some devices' mdnsd also never sees the sender's answer at all. In both cases
    // fall back to a one-shot mDNS query of our own (RFC 6762 6.7): the sender replies by unicast.
    @Volatile private var attempt = 0
    private val exec = Executors.newSingleThreadExecutor()

    @Volatile var dacpId = ""
    @Volatile var activeRemote = ""
    @Volatile private var host = ""
    @Volatile private var port = 0

    val ready: Boolean get() = host.isNotEmpty() && activeRemote.isNotEmpty()

    fun update(dacpId: String, activeRemote: String) {
        this.dacpId = dacpId
        this.activeRemote = activeRemote
        attempt = 0
        _resolve()
    }

    /** NSD failed or is silent: ask with a one-shot query, a few times per connection at most. */
    private fun _retry(gen: Int) {
        if (gen != attempt || host.isNotEmpty() || attempt >= MAX_ATTEMPTS) return
        attempt++
        val id = dacpId
        if (id.isEmpty()) return
        try {
            exec.execute {
                val found = _queryOnce("iTunes_Ctrl_$id._dacp._tcp.local")
                if (found != null && id == dacpId && host.isEmpty()) {
                    host = found.first
                    port = found.second
                    Log.i(TAG, "DACP resolved (one-shot): $host:$port")
                } else if (found == null) {
                    Log.w(TAG, "DACP one-shot query got no answer")
                    main.post { _retry(attempt) }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "DACP one-shot query error", e)
        }
    }

    /** Sends an SRV question to 224.0.0.251:5353 from an ephemeral port; returns (sender ip, port). */
    private fun _queryOnce(name: String): Pair<String, Int>? {
        val q = java.io.ByteArrayOutputStream()
        q.write(byteArrayOf(0x12, 0x34, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        for (label in name.split('.')) {
            val b = label.toByteArray()
            q.write(b.size)
            q.write(b)
        }
        q.write(byteArrayOf(0, 0, 33, 0, 1)) // end of name, type SRV, class IN
        val out = q.toByteArray()
        java.net.DatagramSocket().use { sock ->
            sock.soTimeout = 2000
            sock.send(java.net.DatagramPacket(out, out.size, java.net.InetAddress.getByName("224.0.0.251"), 5353))
            val buf = ByteArray(9000)
            val pkt = java.net.DatagramPacket(buf, buf.size)
            return try {
                sock.receive(pkt)
                val p = _srvPort(buf, pkt.length) ?: return null
                Pair(pkt.address.hostAddress ?: return null, p)
            } catch (_: java.net.SocketTimeoutException) {
                null
            }
        }
    }

    fun play() = _send("/ctrl-int/1/play")
    fun pause() = _send("/ctrl-int/1/pause")
    fun nextItem() = _send("/ctrl-int/1/nextitem")
    fun prevItem() = _send("/ctrl-int/1/previtem")
    fun volumeUp() = _send("/ctrl-int/1/volumeup")
    fun volumeDown() = _send("/ctrl-int/1/volumedown")
    fun beginFastForward() = _send("/ctrl-int/1/beginff")
    fun beginRewind() = _send("/ctrl-int/1/beginrew")
    fun playResume() = _send("/ctrl-int/1/playresume")

    fun reset() {
        dacpId = ""
        activeRemote = ""
        host = ""
        port = 0
    }

    fun release() {
        reset()
        exec.shutdownNow()
    }

    private fun _resolve() {
        if (dacpId.isEmpty()) return
        val serviceName = "iTunes_Ctrl_$dacpId"
        val info = NsdServiceInfo().apply {
            serviceType = "_dacp._tcp"
            this.serviceName = serviceName
        }
        val gen = attempt
        main.postDelayed({ _retry(gen) }, RESOLVE_TIMEOUT_MS)
        try {
            nsdManager.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(si: NsdServiceInfo, code: Int) {
                    Log.w(TAG, "DACP resolve failed: $code")
                    if (code == NsdManager.FAILURE_ALREADY_ACTIVE) main.post { _retry(gen) }
                }
                override fun onServiceResolved(si: NsdServiceInfo) {
                    host = si.host.hostAddress ?: return
                    port = si.port
                    Log.i(TAG, "DACP resolved: $host:$port")
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "DACP resolve error", e)
        }
    }

    private fun _send(path: String): ListenableFuture<Unit> {
        val result = SettableFuture.create<Unit>()
        if (!ready) {
            // still unresolved (e.g. the sender didn't answer yet): try again so the next press works
            if (host.isEmpty() && dacpId.isNotEmpty()) main.post { attempt = 0; _resolve() }
            result.setException(IOException("dacp endpoint not resolved"))
            return result
        }
        try {
            exec.execute {
                try {
                    val url = "http://$host:$port$path"
                    val conn = URL(url).openConnection() as HttpURLConnection
                    conn.requestMethod = "GET"
                    conn.setRequestProperty("Active-Remote", activeRemote)
                    conn.setRequestProperty("Host", "$host:$port")
                    conn.connectTimeout = 2000
                    conn.readTimeout = 2000
                    val code = conn.responseCode
                    try { conn.inputStream.readBytes() } catch (_: Exception) {}
                    conn.disconnect()
                    if (code in 200..299) {
                        result.set(Unit)
                    } else {
                        Log.w(TAG, "DACP $path -> HTTP $code")
                        result.setException(IOException("HTTP $code"))
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "DACP send failed: $path", e)
                    result.setException(e)
                }
            }
        } catch (e: Exception) {
            result.setException(e)
        }
        return result
    }

    companion object {
        /** Port of the first SRV record in the answer section of a DNS message, or null. */
        internal fun _srvPort(b: ByteArray, len: Int): Int? {
            fun u16(i: Int) = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
            fun skipName(start: Int): Int {
                var i = start
                while (i < len) {
                    val l = b[i].toInt() and 0xFF
                    if (l and 0xC0 == 0xC0) return i + 2
                    if (l == 0) return i + 1
                    i += 1 + l
                }
                return len
            }
            if (len < 12) return null
            var i = 12
            repeat(u16(4)) { i = skipName(i) + 4 }
            repeat(u16(6)) {
                i = skipName(i)
                if (i + 10 > len) return null
                val type = u16(i)
                val rdlen = u16(i + 8)
                i += 10
                if (type == 33 && i + 6 <= len) return u16(i + 4)
                i += rdlen
            }
            return null
        }

        private const val TAG = "DacpController"
        private const val RESOLVE_TIMEOUT_MS = 5_000L
        private const val MAX_ATTEMPTS = 3
    }
}
