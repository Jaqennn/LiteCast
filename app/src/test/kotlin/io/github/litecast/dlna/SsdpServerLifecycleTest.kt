/* SPDX-License-Identifier: GPL-3.0-only */
package io.github.litecast.dlna

import java.io.IOException
import java.net.DatagramPacket
import java.net.MulticastSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SsdpServerLifecycleTest {
    // Unbound: tests neither join a multicast group nor transmit announcements.
    private class Listener(block: Boolean = false) : MulticastSocket(null) {
        private val wake = CountDownLatch(if (block) 1 else 0)
        val announced = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val attempts = LongArray(5)
        var count = 0
        lateinit var receiver: Thread

        override fun send(packet: DatagramPacket) { announced.countDown() }

        override fun receive(packet: DatagramPacket) {
            receiver = Thread.currentThread()
            if (count < attempts.size) attempts[count] = System.nanoTime()
            count++
            entered.countDown()
            try {
                wake.await()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            throw IOException("receive failed")
        }

        override fun close() {
            super.close()
            wake.countDown()
        }
    }

    private val failures = AtomicInteger()
    private val logs = AtomicInteger()

    private fun server(socket: Listener, listening: Boolean = true) =
        SsdpServer(SsdpServer.Binding(socket, listening), "id", "http://127.0.0.1/description.xml") {
            if (it.startsWith("SSDP receive failed")) logs.incrementAndGet()
        }

    @Test fun persistentReceiveErrorsBackOffAndReportOnce() {
        val socket = Listener()
        server(socket).use { server ->
            server.start { failures.incrementAndGet() }
            assertTrue(socket.entered.await(5, TimeUnit.SECONDS))
            socket.receiver.join(8_000)
            assertFalse(socket.receiver.isAlive)
            assertFalse(server.isAlive)
            assertTrue(socket.isClosed)
            assertEquals(5, socket.count)
            for (i in 1 until socket.count) {
                val elapsed = TimeUnit.NANOSECONDS.toMillis(socket.attempts[i] - socket.attempts[i - 1])
                assertTrue("retry $i after only ${elapsed}ms", elapsed >= (80L shl (i - 1)))
            }
            assertTrue(logs.get() in 1..2)
        }
        assertEquals(1, failures.get())
    }

    @Test fun explicitCloseStopsReceiveWithoutRecovery() = closeWhileReceiving(external = false)

    @Test fun externalCloseStopsReceiveAndReportsOnce() = closeWhileReceiving(external = true)

    private fun closeWhileReceiving(external: Boolean) {
        val socket = Listener(block = true)
        val reported = CountDownLatch(1)
        server(socket).use { server ->
            server.start { failures.incrementAndGet(); reported.countDown() }
            assertTrue(socket.entered.await(5, TimeUnit.SECONDS))
            assertTrue(server.isAlive)
            if (external) socket.close() else server.close()
            socket.receiver.join(5_000)
            assertFalse(socket.receiver.isAlive)
            assertTrue(socket.isClosed)
            assertEquals(1, socket.count)
            assertEquals(0, logs.get())
            // A scheduled announcement can notice an external close before receive() returns.
            if (external) assertTrue(reported.await(5, TimeUnit.SECONDS))
            assertEquals(if (external) 1 else 0, failures.get())
        }
    }

    @Test fun announceOnlyIsAliveWithoutAReceiveThread() {
        val socket = Listener()
        val server = server(socket, listening = false)
        server.use {
            assertFalse(server.isAlive)
            server.start { failures.incrementAndGet() }
            assertTrue(socket.announced.await(5, TimeUnit.SECONDS))
            assertTrue(server.isAlive)
            assertEquals(1L, socket.entered.count)
        }
        assertFalse(server.isAlive)
        assertTrue(socket.isClosed)
        assertEquals(0, failures.get())
    }

    @Test fun brokenAnnounceOnlySocketReportsOnceAfterFailedRounds() {
        val socket = object : MulticastSocket(null) {
            override fun send(packet: DatagramPacket) { throw IOException("no route") }
        }
        val stopped = CountDownLatch(1)
        SsdpServer(SsdpServer.Binding(socket, false), "id", "http://127.0.0.1/description.xml", {
            if (it.startsWith("SSDP send failed")) logs.incrementAndGet()
        }).use { server ->
            server.start { failures.incrementAndGet(); stopped.countDown() }
            assertTrue(stopped.await(10, TimeUnit.SECONDS))
            assertFalse(server.isAlive)
            assertTrue(socket.isClosed)
            assertEquals(1, logs.get())
            assertEquals(1, failures.get())
        }
    }
}
