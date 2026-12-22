/* SPDX-License-Identifier: GPL-3.0-only */
package io.github.litecast.diagnostics

import io.github.litecast.diagnostics.DiagnosticProtocol.DLNA
import io.github.litecast.diagnostics.DiagnosticProtocol.MIRROR
import io.github.litecast.diagnostics.DiagnosticProtocol.VIDEO
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticSessionTrackerTest {
    @Test fun arrivalOrderSurvivesClockChangeAndLateCallbacks() {
        var now = 1000L
        val sessions = DiagnosticSessionTracker { now }
        sessions.start(VIDEO, 1)
        val original = sessions.snapshot()
        now = 900L
        sessions.start(DLNA, 2)
        sessions.end(VIDEO, 1, "late video.end")
        sessions.error(MIRROR, 2, "decoder_failed")
        sessions.failedAttempt(MIRROR, 3, "mirror_start_1")
        sessions.start(DLNA, 2)
        assertEquals(listOf(DLNA, VIDEO), sessions.snapshot().map { it.protocol })
        assertEquals("replaced", sessions.snapshot().last().endReason)
        assertNull(original.single().endedAtMs)
        assertNull(sessions.snapshot().first().lastError)
        now = 1100L
        sessions.error(DLNA, 2, "ERROR_CODE_IO_BAD_HTTP_STATUS", 403)
        sessions.end(DLNA, 2, "AirPlay Video stopped (player)")
        sessions.error(DLNA, 2, "stale")
        sessions.shutdown()
        assertEquals(
            DiagnosticSession(DLNA, 2, 900, 1100, "DLNA stopped (player)", "ERROR_CODE_IO_BAD_HTTP_STATUS http=403"),
            sessions.snapshot().first(),
        )
    }

    @Test fun historyIsBoundedAndIncludesFailedPreparations() {
        val sessions = DiagnosticSessionTracker { 1234L }
        for (id in 1L..8L) sessions.start(MIRROR, id)
        sessions.shutdown()
        sessions.failedAttempt(MIRROR, 9, "mirror_start_1")
        val history = sessions.snapshot()
        assertEquals(listOf(9L, 8L, 7L, 6L), history.map { it.id })
        assertTrue(history.all { it.endedAtMs != null })
        assertEquals("mirror_start_1", history.first().lastError)
        assertEquals("receiver_shutdown", history[1].endReason)
    }

    @Test fun brokenDiagnosticClockDoesNotEscapeIntoPlayer() {
        val sessions = DiagnosticSessionTracker { throw IllegalStateException("unavailable") }
        sessions.start(VIDEO, 1)
        sessions.error(VIDEO, 1, "timeout_HLS")
        sessions.end(VIDEO, 1, "stopped")
        sessions.failedAttempt(MIRROR, 2, "mirror_start_1")
        sessions.shutdown()
        assertTrue(sessions.snapshot().isEmpty())
    }

    @Test fun delayedConcurrentTerminationCannotRepublishThePreviousOwner() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pauseOnce = AtomicBoolean()
        val sessions = DiagnosticSessionTracker {
            if (pauseOnce.compareAndSet(true, false)) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            1234L
        }
        val worker = Executors.newSingleThreadExecutor()
        try {
            sessions.start(MIRROR, 1)
            pauseOnce.set(true)
            val old = worker.submit { sessions.end(MIRROR, 1, "disconnect") }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            sessions.start(VIDEO, 1)
            release.countDown()
            old.get(2, TimeUnit.SECONDS)
            assertEquals(DiagnosticSession(VIDEO, 1, 1234L), sessions.snapshot().first())
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }
}
