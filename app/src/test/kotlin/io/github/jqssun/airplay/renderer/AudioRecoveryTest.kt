package io.github.jqssun.airplay.renderer

import org.junit.Assert.*
import org.junit.Test

class AudioRecoveryTest {
    @Test fun legacyPolicyOverridesOldSavedPreferencesWithoutChangingModernConfiguration() {
        val original = AudioConfig(cushionMs = 123, oboeBufferFrames = 256)
        for (api in listOf(21, 22)) {
            val safe = original.forDevice(api)
            assertTrue(safe.forceSwAac)
            assertTrue(safe.forceSwAlac)
            assertEquals(123, safe.cushionMs)
            assertEquals(256, safe.oboeBufferFrames)
        }
        for (api in listOf(23, 31, 37)) assertSame(original, original.forDevice(api))
        assertFalse(original.forceSwAac)
    }

    @Test fun retryRecoversStaticScreenWithoutNewFramesAndPreservesOrder() {
        val tasks = ArrayDeque<() -> Unit>()
        var attempts = 0
        var decoded = emptyList<String>()
        val recovery = VideoStartRecovery<String>(
            schedule = { delay, task -> assertEquals(300L, delay); tasks.add(task) },
            recover = { frames ->
                attempts++
                if (attempts == 1) error("decoder busy")
                decoded = frames
            }, failedAttempt = {}, exhausted = { fail("should recover") })
        recovery.begin("key", 3)
        recovery.append("next", 4)
        tasks.removeFirst().invoke()
        tasks.removeFirst().invoke()
        assertEquals(listOf("key", "next"), decoded)
        assertFalse(recovery.pending)
    }

    @Test fun stoppedSessionCannotBeRevivedByAnOldTimer() {
        val tasks = ArrayDeque<() -> Unit>()
        var decoded = emptyList<String>()
        val recovery = VideoStartRecovery<String>(
            schedule = { _, task -> tasks.add(task) }, recover = { decoded = it },
            failedAttempt = {}, exhausted = { fail("should not exhaust") })
        recovery.begin("old", 3)
        recovery.cancel()
        recovery.begin("new", 3)
        tasks.removeFirst().invoke()
        assertTrue(decoded.isEmpty())
        tasks.removeFirst().invoke()
        assertEquals(listOf("new"), decoded)
    }

    @Test fun failingDecoderHasBoundedRetriesAndBuffer() {
        val tasks = ArrayDeque<() -> Unit>()
        var attempts = 0
        var failures = 0
        val recovery = VideoStartRecovery<String>(
            schedule = { _, task -> tasks.add(task) }, recover = { attempts++; error("busy") },
            failedAttempt = {}, exhausted = { failures++ }, maxBytes = 10)
        recovery.begin("key", 3)
        repeat(3) { tasks.removeFirst().invoke() }
        assertEquals(3, attempts)
        assertEquals(1, failures)
        assertFalse(recovery.pending)
        assertTrue(tasks.isEmpty())
        recovery.begin("key", 3)
        recovery.append("oversized", 9)
        tasks.removeFirst().invoke()
        assertEquals(3, attempts)
        assertEquals(2, failures)
        assertFalse(recovery.pending)
    }

    @Test fun retainedBufferPreservesSplitParamSetsAndStopsAppendingAfterOverflow() {
        val tasks = ArrayDeque<() -> Unit>()
        var replayed = emptyList<String>()
        val recovery = VideoStartRecovery<String>(
            schedule = { _, task -> tasks.add(task) },
            recover = { replayed = it },
            failedAttempt = {},
            exhausted = { fail("should not exhaust") },
            maxBytes = 10,
        )
        recovery.retain("sps_pps", size = 3, hasParamSet = true, hasIdrSlice = false)
        recovery.retain("bare_idr", size = 4, hasParamSet = false, hasIdrSlice = true)
        recovery.retain("p1", size = 2, hasParamSet = false, hasIdrSlice = false)
        // Overflows maxBytes (9 + 3 > 10); subsequent tiny p3 must also be dropped to avoid a gap.
        recovery.retain("p2_big", size = 3, hasParamSet = false, hasIdrSlice = false)
        recovery.retain("p3_tiny", size = 1, hasParamSet = false, hasIdrSlice = false)

        assertTrue(recovery.beginFromRetained(50L))
        tasks.removeFirst().invoke()
        assertEquals(listOf("sps_pps", "bare_idr", "p1"), replayed)
    }

    @Test fun onFirstFrameEmittedCancelsPendingAndResetsAttemptBudget() {
        val tasks = ArrayDeque<() -> Unit>()
        var attempts = 0
        var exhaustedCount = 0
        lateinit var recovery: VideoStartRecovery<String>
        recovery = VideoStartRecovery(
            schedule = { _, task -> tasks.add(task) },
            recover = {
                attempts++
                if (attempts == 1) {
                    // Simulate synchronous first-frame output inside recover().
                    recovery.onFirstFrameEmitted()
                } else {
                    error("later failure")
                }
            },
            failedAttempt = {},
            exhausted = { exhaustedCount++ },
            maxAttempts = 2,
        )
        recovery.retain("idr1", size = 4, hasParamSet = true, hasIdrSlice = true)
        assertTrue(recovery.beginFromRetained(50L))
        tasks.removeFirst().invoke()
        assertFalse(recovery.pending)
        assertFalse(recovery.hasRetainedData())

        // A later recovery in the same session must still get the full maxAttempts budget (2).
        recovery.retain("idr2", size = 4, hasParamSet = true, hasIdrSlice = true)
        assertTrue(recovery.beginFromRetained(50L))
        tasks.removeFirst().invoke()
        assertEquals(0, exhaustedCount)
        tasks.removeFirst().invoke()
        assertEquals(1, exhaustedCount)
        assertEquals(3, attempts)
    }
}
