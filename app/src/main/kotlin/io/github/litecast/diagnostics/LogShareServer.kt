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
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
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

/** Both the mobile page and the text attachment share one frozen, redacted report. */
internal class LogShareServer private constructor(
    private val serverSocket: ServerSocket,
    val url: String,
    val token: String,
    private val htmlBytes: ByteArray,
    private val reportBytes: ByteArray,
    private val fileName: String,
) : Closeable {

    val port: Int get() = serverSocket.localPort
    private val expectedPath = "/log/$token"
    private val closed = AtomicBoolean(false)
    private val clients = Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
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
            clients.add(client)
            if (closed.get()) {
                clients.remove(client)
                runCatching { client.close() }
                break
            }
            try {
                workers.execute {
                    try {
                        handleClient(client)
                    } finally {
                        clients.remove(client)
                    }
                }
            } catch (_: Exception) {
                clients.remove(client)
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
                val readable = method == "GET" || method == "HEAD"
                when {
                    readable && path == expectedPath -> {
                        writeResponse(
                            out = out,
                            status = "200 OK",
                            contentType = "text/html; charset=utf-8",
                            body = htmlBytes,
                            sendBody = method == "GET",
                        )
                    }
                    readable && path == "$expectedPath/report.txt" -> {
                        writeResponse(
                            out = out,
                            status = "200 OK",
                            contentType = "text/plain; charset=utf-8",
                            body = reportBytes,
                            sendBody = method == "GET",
                            attachment = fileName,
                        )
                    }
                    readable && path == "/favicon.ico" -> {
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
        attachment: String? = null,
    ) {
        val headers = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            if (contentType != null) {
                append("Content-Type: ").append(contentType).append("\r\n")
            }
            if (attachment != null) {
                append("Content-Disposition: attachment; filename=\"").append(attachment).append("\"\r\n")
            }
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Cache-Control: no-store, max-age=0\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Referrer-Policy: no-referrer\r\n")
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
        // An interrupted worker can still be blocked in a socket read or attachment write.
        clients.forEach { client -> runCatching { client.close() } }
        clients.clear()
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
            report: DiagnosticExport,
            token: String = generateToken(),
        ): LogShareServer {
            require(token.matches(Regex("[0-9a-f]{32}")))
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date(report.capturedAtMs))
            val html = buildPageHtml(report, token).toByteArray(Charsets.UTF_8)
            val text = report.fullText.toByteArray(Charsets.UTF_8)
            // Only the address shown on the TV should serve the report on a multi-homed device.
            val ss = ServerSocket(0, 50, InetAddress.getByName(hostIp)).apply { reuseAddress = true }
            val url = "http://$hostIp:${ss.localPort}/log/$token"
            return LogShareServer(ss, url, token, html, text, "LiteCast-$stamp.txt")
        }

        internal fun generateToken(): String {
            val bytes = ByteArray(16)
            RANDOM.nextBytes(bytes)
            val hex = CharArray(bytes.size * 2)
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

        private fun buildPageHtml(report: DiagnosticExport, token: String): String {
            val compact = escapeHtml(report.compactText)
            val full = escapeHtml(report.fullText)
            return """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>轻投 LiteCast · 诊断日志</title>
<style>
*{box-sizing:border-box}
body{margin:0;background:#0e1319;color:#eff4f8;font:16px/1.65 -apple-system,BlinkMacSystemFont,"PingFang SC","Noto Sans CJK SC","Microsoft YaHei",sans-serif;font-variant-numeric:tabular-nums}
main{max-width:680px;margin:auto;padding:20px 16px 36px}
h1{font-size:19px;line-height:1.4;margin:0 0 14px}
h1 span{color:#72e3bd;margin-right:10px}
#overview,pre,textarea{white-space:pre-wrap;word-wrap:break-word;overflow-wrap:anywhere}
#overview{font-size:15px;margin-bottom:18px}
.action{display:block;width:100%;min-height:48px;padding:11px 8px;border-radius:10px;text-align:center;color:#ecf4fa;background:#1a232c;border:1px solid #45535f;font:inherit;cursor:pointer;text-decoration:none}
button.action{display:none}
#copyBtn{background:#76e8bc;color:#062c22;border:0;font-weight:700}
.action:active{opacity:.82}
:focus{outline:3px solid #ffda83;outline-offset:3px}
.status{color:#c2d0dc;margin:6px 0 14px;font-size:14px;line-height:1.55;text-align:center}
.ok{color:#7af1cf}
.warn{color:#ffda83}
details{margin-top:6px}
summary{padding:12px 0;min-height:48px;cursor:pointer;color:#c2d0dc;font-size:15px}
details p{margin:0 0 12px;font-size:14px;color:#c2d0dc}
pre,textarea{font:14px/1.6 ui-monospace,SFMono-Regular,Consolas,monospace}
pre{border-top:1px solid #37434d;margin:8px 0 0;padding-top:14px;color:#d9e4ec}
textarea{display:block;width:100%;height:24em;resize:vertical;padding:12px;margin:8px 0 14px;color:inherit;background:#151c24;border:1px solid #45535f;border-radius:8px;font-size:16px}
.split #compact{position:fixed;top:0;left:0;width:1px;height:1px;opacity:0;padding:0;border:0;margin:0;pointer-events:none}
#overview,#timeline{display:none}
.split #overview,.split #timeline:not(:empty){display:block}
</style>
</head>
<body>
<main>
  <h1><span>轻投 LiteCast</span>诊断日志</h1>
  <div id="overview"></div>
  <button id="copyBtn" class="action" type="button">复制精简日志（${report.compactText.length} 字）</button>
  <p id="status" class="status" role="status">长按下方文本框可复制精简日志</p>
  <textarea id="compact" readonly inputmode="none" spellcheck="false" aria-label="精简日志">$compact</textarea>
  <a class="action" href="/log/$token/report.txt">下载完整日志 (.txt)</a>
  <details>
    <summary>下载受限？查看/复制完整日志</summary>
    <p>下载时请保持电视二维码页面开启。若未开始下载，可在系统浏览器中打开，或直接复制下方全文。</p>
    <button id="copyFull" class="action" type="button">复制完整日志</button>
    <p id="fullStatus" class="status" role="status">也可长按下方文本框复制</p>
    <textarea id="full" readonly inputmode="none" spellcheck="false" aria-label="完整日志">$full</textarea>
  </details>
  <pre id="timeline"></pre>
</main>
<script>
(function(){
  var compact = document.getElementById('compact');
  var parts = compact.value.split('\n\n');
  document.getElementById('overview').textContent = parts.shift();
  document.getElementById('timeline').textContent = parts.join('\n\n');
  document.body.className = 'split';
  compact.tabIndex = -1;
  document.getElementById('status').textContent = '可直接粘贴到私信或 GitHub Issues';

  function bindCopy(button, ta, statusId){
    var btn = document.getElementById(button);
    var status = document.getElementById(statusId);
    function selectAll(){
      ta.focus();
      try{ ta.select(); }catch(e){}
      try{ ta.setSelectionRange(0, ta.value.length); }catch(e){}
    }
    function onSuccess(){
      status.textContent = ta === compact ? '已复制，可直接粘贴发送' : '完整日志已复制到剪贴板';
      status.className = 'status ok';
    }
    function fallbackCopy(){
      var ok = false;
      try{
        ta.readOnly = false;
        selectAll();
        ok = document.execCommand('copy');
      }catch(e){}finally{
        ta.readOnly = true;
      }
      if(ok){
        ta.blur();
        onSuccess();
      }else{
        if(ta === compact){
          document.body.className = '';
          ta.tabIndex = 0;
        }
        status.textContent = '请长按下方文本框，选择全选并复制';
        status.className = 'status warn';
        selectAll();
      }
    }
    btn.addEventListener('click',function(){
      try{
        if(window.isSecureContext && navigator.clipboard && navigator.clipboard.writeText){
          navigator.clipboard.writeText(ta.value).then(onSuccess, fallbackCopy);
          return;
        }
      }catch(e){}
      fallbackCopy();
    });
    btn.style.display = 'block';
  }
  bindCopy('copyBtn',compact,'status');
  bindCopy('copyFull',document.getElementById('full'),'fullStatus');
})();
</script>
</body>
</html>"""
        }
    }
}
