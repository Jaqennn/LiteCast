/*
 * Copyright (C) 2026 LiteCast contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.litecast.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class LogShareServerTest {

    private data class HttpResp(val statusLine: String, val headers: String, val body: String)

    private fun rawRequest(port: Int, method: String, path: String): HttpResp {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 3000
            val out = socket.getOutputStream()
            out.write("$method $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
            val bytes = BufferedInputStream(socket.getInputStream()).readBytes()
            val raw = bytes.toString(Charsets.UTF_8)
            val sep = raw.indexOf("\r\n\r\n")
            assertTrue("Expected HTTP header separator in response: $raw", sep >= 0)
            val headerPart = raw.substring(0, sep)
            val body = raw.substring(sep + 4)
            val statusLine = headerPart.substringBefore("\r\n")
            return HttpResp(statusLine, headerPart, body)
        }
    }

    @Test
    fun servesValidTokenRejectsInvalidAndHandlesFavicon() {
        val summary = "Sony / BRAVIA 4K · Android 9 · LiteCast 0.2.7"
        val logText = "设备信息：索尼电视\n<script>alert(\"xss\")</script> & stage=ok\nqueue_ms=85"
        val server = LogShareServer.start("127.0.0.1", summary, logText, token = "a1b2c3d4")
        try {
            assertEquals("http://127.0.0.1:${server.port}/log/a1b2c3d4", server.url)

            val ok = rawRequest(server.port, "GET", "/log/a1b2c3d4")
            assertEquals("HTTP/1.1 200 OK", ok.statusLine)
            assertTrue(ok.headers.contains("Content-Type: text/html; charset=utf-8"))
            assertTrue(ok.headers.contains("Connection: close"))
            assertTrue(ok.body.contains("设备信息：索尼电视"))
            assertTrue(ok.body.contains("queue_ms=85"))
            assertTrue(ok.body.contains("&lt;script&gt;alert(&quot;xss&quot;)&lt;/script&gt; &amp; stage=ok"))
            assertFalse(ok.body.contains("<script>alert("))
            assertTrue(ok.body.contains("一键复制全部日志"))
            assertTrue(ok.body.contains("execCommand('copy')"))
            assertTrue(ok.body.contains("ta.blur()"))
            assertFalse(ok.body.contains("async function"))
            assertTrue(ok.body.contains("navigator.clipboard"))

            val head = rawRequest(server.port, "HEAD", "/log/a1b2c3d4")
            assertEquals("HTTP/1.1 200 OK", head.statusLine)
            assertEquals("", head.body)

            val wrongToken = rawRequest(server.port, "GET", "/log/deadbeef")
            assertEquals("HTTP/1.1 404 Not Found", wrongToken.statusLine)

            val root = rawRequest(server.port, "GET", "/")
            assertEquals("HTTP/1.1 404 Not Found", root.statusLine)

            val favicon = rawRequest(server.port, "GET", "/favicon.ico")
            assertEquals("HTTP/1.1 204 No Content", favicon.statusLine)
            assertEquals("", favicon.body)
        } finally {
            server.close()
        }
    }

    @Test
    fun handlesConcurrentRequestsAndReleasesPortOnClose() {
        val logText = "并发测试日志\n" + (1..40).joinToString("\n") { "line-$it 中文内容" }
        val server = LogShareServer.start("127.0.0.1", "TestTV", logText)
        val port = server.port
        val pool = Executors.newFixedThreadPool(8)
        try {
            val tasks = (1..8).map {
                Callable {
                    val resp = rawRequest(port, "GET", "/log/${server.token}")
                    assertEquals("HTTP/1.1 200 OK", resp.statusLine)
                    assertTrue(resp.body.contains("line-40 中文内容"))
                }
            }
            pool.invokeAll(tasks).forEach { it.get() }
        } finally {
            pool.shutdownNow()
            val t0 = System.nanoTime()
            server.close()
            val closeMs = (System.nanoTime() - t0) / 1_000_000L
            assertTrue("close() must be non-blocking, took ${closeMs}ms", closeMs < 500L)
        }

        // Port must refuse new connections and be bindable again after close.
        var refused = false
        try {
            Socket("127.0.0.1", port).use { it.soTimeout = 500 }
        } catch (_: ConnectException) {
            refused = true
        }
        assertTrue("Expected closed server port $port to refuse connections", refused)
        ServerSocket(port).use { rebound ->
            assertEquals(port, rebound.localPort)
        }
    }

    @Test
    fun lanIpSelectorPrefersPhysicalLanAndExcludesVpnLinkLocalLoopback() {
        val candidates = listOf(
            LanInterfaceCandidate("lo", InetAddress.getByName("127.0.0.1"), isLoopback = true),
            LanInterfaceCandidate("tun0", InetAddress.getByName("10.0.0.2")),
            LanInterfaceCandidate("wg0", InetAddress.getByName("10.8.0.5")),
            LanInterfaceCandidate("wlan0", InetAddress.getByName("169.254.12.34")),
            LanInterfaceCandidate("wlan0", InetAddress.getByName("fe80::1")),
            LanInterfaceCandidate("eth0", InetAddress.getByName("192.168.50.10"), isUp = false),
            LanInterfaceCandidate("rmnet_data0", InetAddress.getByName("10.120.1.5")),
            LanInterfaceCandidate("docker0", InetAddress.getByName("172.17.0.1")),
            LanInterfaceCandidate("eth0", InetAddress.getByName("192.168.1.88")),
        )
        assertEquals("192.168.1.88", LanIpSelector.selectLanIpv4(candidates))

        val wifiOverOther = listOf(
            LanInterfaceCandidate("custom0", InetAddress.getByName("10.10.0.9")),
            LanInterfaceCandidate("wlan0", InetAddress.getByName("192.168.31.42")),
        )
        assertEquals("192.168.31.42", LanIpSelector.selectLanIpv4(wifiOverOther))

        val noneUsable = listOf(
            LanInterfaceCandidate("lo", InetAddress.getByName("127.0.0.1"), isLoopback = true),
            LanInterfaceCandidate("tun0", InetAddress.getByName("10.0.0.2")),
            LanInterfaceCandidate("wlan0", InetAddress.getByName("169.254.1.2")),
            LanInterfaceCandidate("ppp0", InetAddress.getByName("10.20.30.40"), isPointToPoint = true),
            LanInterfaceCandidate("wlan0", InetAddress.getByName("192.168.1.2"), isUp = false),
        )
        assertNull(LanIpSelector.selectLanIpv4(noneUsable))
    }
}
