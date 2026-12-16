/*
 * Copyright (C) 2026 LiteCast contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.litecast.diagnostics

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal data class LanInterfaceCandidate(
    val name: String,
    val address: InetAddress,
    val isUp: Boolean = true,
    val isLoopback: Boolean = false,
    val isPointToPoint: Boolean = false,
    val isVirtual: Boolean = false,
)

/** Picks the best LAN IPv4 address, preferring physical Wi-Fi / Ethernet over virtual or VPN interfaces. */
internal object LanIpSelector {

    private val EXCLUDED_PREFIXES = listOf(
        "lo", "tun", "tap", "ppp", "wg", "utun", "ipsec", "vti", "dummy",
        "rmnet", "ccmni", "p2p", "docker", "br-", "veth", "virbr", "vmnet",
        "vboxnet", "tailscale", "zt", "clash", "sing", "mihomo",
    )

    private val PREFERRED_LAN_PREFIXES = listOf(
        "wlan", "wifi", "wlp", "eth", "en", "usb", "rndis",
    )

    fun selectLanIpv4(candidates: Iterable<LanInterfaceCandidate>): String? {
        var bestIp: String? = null
        var bestScore = Int.MIN_VALUE

        for (c in candidates) {
            if (!c.isUp || c.isLoopback || c.isPointToPoint || c.isVirtual) continue
            val addr = c.address as? Inet4Address ?: continue
            if (addr.isLoopbackAddress || addr.isLinkLocalAddress ||
                addr.isMulticastAddress || addr.isAnyLocalAddress
            ) continue
            val host = addr.hostAddress ?: continue
            val name = c.name.lowercase(Locale.ROOT)
            if (EXCLUDED_PREFIXES.any { name.startsWith(it) }) continue

            val preferredIf = PREFERRED_LAN_PREFIXES.any { name.startsWith(it) }
            val privateLan = addr.isSiteLocalAddress
            val wifiOrEth = name.startsWith("wlan") || name.startsWith("wifi") ||
                name.startsWith("wlp") || name.startsWith("eth") || name.startsWith("en")
            val score = (if (preferredIf) 100 else 0) +
                (if (privateLan) 50 else 0) +
                (if (wifiOrEth) 20 else 0) +
                (if (host.startsWith("192.168.")) 5 else 0)
            if (score > bestScore) {
                bestScore = score
                bestIp = host
            }
        }
        return bestIp
    }

    fun findLanIpv4(context: Context): String? {
        val fromInterfaces = runCatching {
            val list = ArrayList<LanInterfaceCandidate>()
            val ifaces = NetworkInterface.getNetworkInterfaces()
            if (ifaces != null) {
                while (ifaces.hasMoreElements()) {
                    val nif = ifaces.nextElement()
                    val up = runCatching { nif.isUp }.getOrDefault(false)
                    val loopback = runCatching { nif.isLoopback }.getOrDefault(false)
                    val p2p = runCatching { nif.isPointToPoint }.getOrDefault(false)
                    val virtual = runCatching { nif.isVirtual }.getOrDefault(false)
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        list.add(
                            LanInterfaceCandidate(
                                name = nif.name.orEmpty(),
                                address = addrs.nextElement(),
                                isUp = up,
                                isLoopback = loopback,
                                isPointToPoint = p2p,
                                isVirtual = virtual,
                            )
                        )
                    }
                }
            }
            selectLanIpv4(list)
        }.getOrNull()
        if (!fromInterfaces.isNullOrEmpty()) return fromInterfaces

        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching null
            @Suppress("DEPRECATION")
            val networks = if (Build.VERSION.SDK_INT >= 23) {
                listOfNotNull(cm.activeNetwork) + cm.allNetworks.toList()
            } else {
                cm.allNetworks.toList()
            }
            val list = ArrayList<LanInterfaceCandidate>()
            for (net in networks.distinct()) {
                val caps = cm.getNetworkCapabilities(net)
                if (caps != null) {
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    ) continue
                }
                val lp = cm.getLinkProperties(net) ?: continue
                val ifName = lp.interfaceName ?: "wlan0"
                for (la in lp.linkAddresses) {
                    list.add(LanInterfaceCandidate(name = ifName, address = la.address))
                }
            }
            selectLanIpv4(list)
        }.getOrNull()
    }
}

/**
 * Ephemeral, zero-dependency HTTP server that serves a self-contained mobile web page
 * allowing the user to copy the full diagnostic log with one tap on the same LAN.
 */
internal class LogShareServer private constructor(
    private val serverSocket: ServerSocket,
    val url: String,
    val token: String,
    private val htmlBytes: ByteArray,
) : Closeable {

    val port: Int get() = serverSocket.localPort
    private val expectedPath = "/log/$token"
    private val closed = AtomicBoolean(false)
    private val workers: ExecutorService = Executors.newFixedThreadPool(4) { runnable ->
        Thread(runnable, "LiteCast-LogShare-Worker").apply { isDaemon = true }
    }
    private val acceptThread: Thread = Thread(::acceptLoop, "LiteCast-LogShare-Accept").apply {
        isDaemon = true
    }

    init {
        acceptThread.start()
    }

    private fun acceptLoop() {
        while (!closed.get() && !serverSocket.isClosed) {
            val client = try {
                serverSocket.accept()
            } catch (_: Exception) {
                break
            }
            if (closed.get()) {
                runCatching { client.close() }
                break
            }
            try {
                workers.execute { handleClient(client) }
            } catch (_: Exception) {
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.soTimeout = CLIENT_READ_TIMEOUT_MS
                val input = BufferedInputStream(s.getInputStream())
                val requestLine = readLineLimited(input, MAX_LINE_BYTES) ?: return@runCatching
                drainHeaders(input)

                val parts = requestLine.trim().split(' ')
                val method = parts.getOrNull(0).orEmpty()
                val rawTarget = parts.getOrNull(1).orEmpty()
                val path = rawTarget.substringBefore('?')

                val out = s.getOutputStream()
                when {
                    (method == "GET" || method == "HEAD") && path == expectedPath -> {
                        writeResponse(
                            out = out,
                            status = "200 OK",
                            contentType = "text/html; charset=utf-8",
                            body = htmlBytes,
                            sendBody = method == "GET",
                        )
                    }
                    (method == "GET" || method == "HEAD") && path == "/favicon.ico" -> {
                        writeResponse(
                            out = out,
                            status = "204 No Content",
                            contentType = null,
                            body = EMPTY_BYTES,
                            sendBody = false,
                        )
                    }
                    else -> {
                        writeResponse(
                            out = out,
                            status = "404 Not Found",
                            contentType = "text/plain; charset=utf-8",
                            body = NOT_FOUND_BYTES,
                            sendBody = method != "HEAD",
                        )
                    }
                }
            }
        }
    }

    private fun readLineLimited(input: BufferedInputStream, maxBytes: Int): String? {
        val sb = StringBuilder()
        var count = 0
        while (count < maxBytes) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(Char(b))
            count++
        }
        return sb.toString()
    }

    private fun drainHeaders(input: BufferedInputStream) {
        var lines = 0
        while (lines < MAX_HEADER_LINES) {
            val line = readLineLimited(input, MAX_LINE_BYTES) ?: break
            if (line.isEmpty()) break
            lines++
        }
    }

    private fun writeResponse(
        out: OutputStream,
        status: String,
        contentType: String?,
        body: ByteArray,
        sendBody: Boolean,
    ) {
        val headers = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            if (contentType != null) {
                append("Content-Type: ").append(contentType).append("\r\n")
            }
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Cache-Control: no-store, max-age=0\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        out.write(headers.toByteArray(Charsets.US_ASCII))
        if (sendBody && body.isNotEmpty()) {
            out.write(body)
        }
        out.flush()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { serverSocket.close() }
        workers.shutdownNow()
        // A blocked accept() can keep the port listening briefly after close() returns.
        // Wait for that thread to unwind, with a short bound since the UI can call close().
        try {
            acceptThread.join(ACCEPT_CLOSE_TIMEOUT_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        private const val ACCEPT_CLOSE_TIMEOUT_MS = 50L
        private const val CLIENT_READ_TIMEOUT_MS = 2500
        private const val MAX_LINE_BYTES = 4096
        private const val MAX_HEADER_LINES = 32
        private val EMPTY_BYTES = ByteArray(0)
        private val NOT_FOUND_BYTES = "Not Found\n".toByteArray(Charsets.UTF_8)
        private val RANDOM = SecureRandom()

        fun start(
            hostIp: String,
            deviceSummary: String,
            fullLogText: String,
            token: String = generateToken(),
        ): LogShareServer {
            val ss = ServerSocket(0).apply { reuseAddress = true }
            val url = "http://$hostIp:${ss.localPort}/log/$token"
            val html = buildPageHtml(deviceSummary, fullLogText).toByteArray(Charsets.UTF_8)
            return LogShareServer(ss, url, token, html)
        }

        internal fun generateToken(): String {
            val bytes = ByteArray(4)
            RANDOM.nextBytes(bytes)
            val hex = CharArray(8)
            val digits = "0123456789abcdef"
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                hex[i * 2] = digits[v ushr 4]
                hex[i * 2 + 1] = digits[v and 0x0F]
            }
            return String(hex)
        }

        internal fun escapeHtml(text: String): String = buildString(text.length + 16) {
            for (ch in text) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&#39;")
                    else -> append(ch)
                }
            }
        }

        internal fun buildPageHtml(deviceSummary: String, fullLogText: String): String {
            val safeSummary = escapeHtml(deviceSummary)
            val safeLog = escapeHtml(fullLogText)
            return """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
<title>轻投 LiteCast 日志</title>
<style>
*{box-sizing:border-box}
body{margin:0;padding:16px;background:#0e1217;color:#f2f4f7;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,"PingFang SC","Microsoft YaHei",sans-serif}
.wrap{max-width:720px;margin:0 auto}
.card{background:#171d25;border:1px solid #283240;border-radius:14px;padding:16px;margin-bottom:14px}
h1{margin:0 0 8px;font-size:18px;font-weight:600}
.meta{margin:0;font-size:13px;line-height:1.5;color:#9aa7b8;word-break:break-word}
.btn{display:block;width:100%;padding:14px 18px;border:0;border-radius:12px;background:#22c58b;color:#04140e;font-size:16px;font-weight:700;cursor:pointer;-webkit-tap-highlight-color:transparent}
.btn:active{opacity:.88}
.btn.done{background:#176c54;color:#e8fff6}
.status{margin:10px 0 0;font-size:13px;color:#9aa7b8;text-align:center;min-height:18px}
.status.ok{color:#5eead4}
.status.warn{color:#fbbf24}
textarea{width:100%;min-height:56vh;padding:12px;border:1px solid #283240;border-radius:12px;background:#11161d;color:#e5ebf2;font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;font-size:12px;line-height:1.55;resize:vertical}
</style>
</head>
<body>
<div class="wrap">
  <div class="card">
    <h1>轻投 LiteCast · 问题日志</h1>
    <p class="meta">$safeSummary</p>
  </div>
  <div class="card">
    <button id="copyBtn" class="btn" type="button">一键复制全部日志</button>
    <p id="status" class="status">复制后可直接粘贴发送到 GitHub Issues 或私信轻投作者</p>
  </div>
  <textarea id="logText" readonly>$safeLog</textarea>
</div>
<script>
(function(){
  var btn = document.getElementById('copyBtn');
  var status = document.getElementById('status');
  var ta = document.getElementById('logText');
  function selectAll(){
    ta.focus();
    ta.select();
    try{ ta.setSelectionRange(0, 999999); }catch(e){}
  }
  function onSuccess(){
    btn.textContent = '已复制，可直接粘贴发送';
    btn.className = 'btn done';
    status.textContent = '完整日志已复制到剪贴板';
    status.className = 'status ok';
  }
  function onManual(){
    selectAll();
    status.textContent = '请长按下方文本框复制';
    status.className = 'status warn';
  }
  function fallbackCopy(){
    var prev = ta.readOnly;
    ta.readOnly = false;
    selectAll();
    var ok = false;
    try{ ok = document.execCommand('copy'); }catch(e){ ok = false; }
    ta.readOnly = prev;
    if(ok){
      try{ ta.setSelectionRange(0, 0); }catch(e){}
      try{ if(window.getSelection) window.getSelection().removeAllRanges(); }catch(e){}
      try{ ta.blur(); }catch(e){}
    }
    return ok;
  }
  btn.addEventListener('click', function(){
    if(window.isSecureContext && navigator.clipboard && typeof navigator.clipboard.writeText === 'function'){
      navigator.clipboard.writeText(ta.value).then(onSuccess, function(){
        if(fallbackCopy()) onSuccess(); else onManual();
      });
    }else{
      if(fallbackCopy()) onSuccess(); else onManual();
    }
  });
})();
</script>
</body>
</html>"""
        }
    }
}
