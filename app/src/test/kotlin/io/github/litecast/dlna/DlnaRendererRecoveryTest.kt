/* SPDX-License-Identifier: GPL-3.0-only */
package io.github.litecast.dlna

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowNetwork

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class DlnaRendererRecoveryTest {
    private val main = shadowOf(Looper.getMainLooper())
    private val loopback = InetAddress.getByName("127.0.0.1")
    private var lan: DlnaRenderer.Lan? = DlnaRenderer.Lan(ShadowNetwork.newInstance(1), loopback)
    private val events = LinkedBlockingQueue<String>()
    private lateinit var socket: ServerSocket
    private lateinit var http: HttpServer
    private lateinit var ssdp: SsdpServer
    private var binds = 0
    private var rejectBind = false
    private val host = object : AvTransport.Host {
        override fun dlnaLoad(uri: String, title: String, mime: String, autoPlay: Boolean) = Unit
        override fun dlnaSetPlaying(playing: Boolean) = Unit
        override fun dlnaStop() = Unit
        override fun dlnaSeek(positionMs: Long) = Unit
        override fun dlnaSetSpeed(speed: Float) = Unit
    }
    private val renderer = DlnaRenderer(
        ApplicationProvider.getApplicationContext(), host, { events.add(it) }, { lan },
        openHttp = { ip, _, controller ->
            if (rejectBind) throw IOException("bind failed")
            binds++
            socket = ServerSocket(0, 1, ip)
            HttpServer(socket, "id", { "LiteCast" }, "test", controller) {}.also { http = it }
        },
        openSsdp = { _, url ->
            // An announce-only endpoint must stay healthy without a receive thread.
            val udp = object : MulticastSocket(null) {
                override fun send(packet: DatagramPacket) = Unit
            }
            SsdpServer(SsdpServer.Binding(udp, false), "id", url) {}.also { ssdp = it }
        },
    )

    // The network executor and listener threads are real. Only the main looper's clock is virtual.
    private fun awaitEvent(marker: String) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (true) {
            val event = events.poll(end - System.nanoTime(), TimeUnit.NANOSECONDS)
                ?: throw AssertionError("Missing $marker (status=${renderer.status})")
            if (marker in event) return
        }
    }

    @Before fun start() {
        renderer.start()
        main.idle()
        awaitEvent("DLNA ready")
    }

    @After fun release() = renderer.release()

    @Test fun unchangedAddressRebuildsOnlyWhenAnEndpointIsDead() {
        renderer.refreshNetwork()
        assertEquals(DlnaRenderer.Status.READY, renderer.status)
        assertEquals(1, binds)
        val oldSsdp = ssdp
        http.close() // Deliberate close bypasses the failure callback. Only refresh can detect this.
        renderer.refreshNetwork()
        main.idleFor(1, TimeUnit.SECONDS)
        awaitEvent("DLNA ready")
        assertFalse(oldSsdp.isAlive)
        assertTrue(http.isAlive && ssdp.isAlive)
        assertEquals(2, binds)

        val oldHttp = http
        ssdp.close()
        renderer.refreshNetwork()
        main.idleFor(2, TimeUnit.SECONDS)
        awaitEvent("DLNA ready")
        assertFalse(oldHttp.isAlive)
        assertTrue(http.isAlive && ssdp.isAlive)
        assertEquals(3, binds)
    }

    @Test fun repeatedExternalClosesBackOffAndStopEvenWhenEachBindSucceeds() {
        for (delay in listOf(1L, 2L, 4L, 8L, 16L)) {
            socket.close()
            awaitEvent("HTTP listener stopped; retry ")
            renderer.refreshNetwork() // Duplicate network callbacks must not bypass backoff.
            main.idleFor(delay * 1000 - 1, TimeUnit.MILLISECONDS)
            assertEquals(DlnaRenderer.Status.ERROR, renderer.status)
            main.idleFor(1, TimeUnit.MILLISECONDS)
            awaitEvent("DLNA ready")
        }
        socket.close()
        awaitEvent("retry limit reached")
        main.idleFor(10, TimeUnit.MINUTES)
        assertEquals(DlnaRenderer.Status.ERROR, renderer.status)
        assertEquals(6, binds)
        // A different LAN can have the very same IP, even if no disconnected state was seen.
        lan = DlnaRenderer.Lan(ShadowNetwork.newInstance(2), loopback)
        renderer.refreshNetwork()
        awaitEvent("DLNA ready")
        assertEquals(7, binds)
    }

    @Test fun retryChecksConnectivityAndStopCancelsRecovery() {
        socket.close()
        awaitEvent("HTTP listener stopped; retry ")
        lan = null
        main.idleFor(1, TimeUnit.SECONDS)
        awaitEvent("no Wi-Fi or Ethernet")
        assertEquals(1, binds)
        lan = DlnaRenderer.Lan(ShadowNetwork.newInstance(2), loopback)
        renderer.refreshNetwork()
        awaitEvent("DLNA ready")
        socket.close()
        awaitEvent("HTTP listener stopped; retry ")
        renderer.stop()
        main.idleFor(1, TimeUnit.MINUTES)
        assertEquals(DlnaRenderer.Status.STOPPED, renderer.status)
        assertEquals(2, binds)
    }

    @Test fun failedBindRetriesAndStableListenerRestoresBudget() {
        rejectBind = true
        socket.close()
        awaitEvent("HTTP listener stopped; retry ")
        main.idleFor(1, TimeUnit.SECONDS)
        awaitEvent("retry 2/")
        rejectBind = false
        main.idleFor(2, TimeUnit.SECONDS)
        awaitEvent("DLNA ready")
        main.idleFor(1, TimeUnit.MINUTES)
        socket.close()
        awaitEvent("retry 1/")
        main.idleFor(1, TimeUnit.SECONDS)
        awaitEvent("DLNA ready")
        assertEquals(3, binds)
    }
}
