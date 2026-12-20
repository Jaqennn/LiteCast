/* SPDX-License-Identifier: GPL-3.0-only */
package io.github.litecast.dlna

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpServerLifecycleTest {
    private class Listener(val fail: Boolean) : ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) {
        val entered = CountDownLatch(1)
        val attempts = LongArray(5)
        var count = 0
        lateinit var thread: Thread

        override fun accept(): Socket {
            thread = Thread.currentThread()
            if (count < attempts.size) attempts[count] = System.nanoTime()
            count++
            entered.countDown()
            if (fail) throw IOException("persistent accept failure on an open socket")
            return super.accept()
        }
    }

    private val failures = AtomicInteger()
    private val logs = AtomicInteger()
    private val firstLog = CountDownLatch(1)
    private val controller = object : Dlna.Controller {
        override fun action(service: String, action: String, args: Map<String, String>) = emptyMap<String, String>()
        override fun event(service: String) = emptyMap<String, String>()
    }

    private fun exercise(fail: Boolean, trigger: (Listener, HttpServer) -> Unit): Listener {
        val socket = Listener(fail)
        HttpServer(socket, "id", { "LiteCast" }, "test", controller) {
            if (it.startsWith("DLNA accept failed")) {
                logs.incrementAndGet()
                firstLog.countDown()
            }
        }.use { server ->
            assertFalse(server.isAlive)
            server.start { failures.incrementAndGet() }
            assertTrue(socket.entered.await(5, TimeUnit.SECONDS))
            if (!fail) assertTrue(server.isAlive)
            trigger(socket, server)
            socket.thread.join(if (fail) 8_000L else 2_000L)
            assertFalse("accept thread did not exit", socket.thread.isAlive)
            assertFalse(server.isAlive)
            assertTrue(socket.isClosed)
        }
        return socket
    }

    @Test fun externalSocketCloseEndsAcceptWithoutRetrying() {
        val listener = exercise(false) { socket, _ -> socket.close() }
        assertEquals(1, listener.count)
        assertEquals(0, logs.get())
        assertEquals(1, failures.get())
    }

    @Test fun persistentIoFailureBacksOffAndReportsOnce() {
        val listener = exercise(true) { _, _ -> }
        assertEquals(5, listener.count)
        // Leave timer tolerance and no upper bound on any individual scheduler delay.
        for (i in 1 until listener.count) {
            val elapsed = TimeUnit.NANOSECONDS.toMillis(listener.attempts[i] - listener.attempts[i - 1])
            assertTrue("retry $i after only ${elapsed}ms", elapsed >= (80L shl (i - 1)))
        }
        assertTrue(logs.get() in 1..2)
        assertEquals(1, failures.get())
    }

    @Test fun explicitCloseNeverRequestsRecovery() {
        exercise(false) { _, server -> server.close() }
        assertEquals(0, logs.get())
        assertEquals(0, failures.get())
    }

    @Test fun explicitCloseDuringRetriesSuppressesRecovery() {
        exercise(true) { _, server ->
            assertTrue(firstLog.await(5, TimeUnit.SECONDS))
            server.close()
        }
        assertEquals(0, failures.get())
    }
}
