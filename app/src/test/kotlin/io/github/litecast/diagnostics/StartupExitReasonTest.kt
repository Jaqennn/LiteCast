/* SPDX-License-Identifier: GPL-3.0-only */
package io.github.litecast.diagnostics

import android.app.ApplicationExitInfo
import android.system.OsConstants
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class StartupExitReasonTest {
    private fun lowMemory(reason: Int, status: Int, reportSupported: Boolean = false) =
        Diagnostics.isLowMemoryKill(reason, status, reportSupported)

    @Test fun lowMemoryKillsAreNotCrashes() {
        for (supported in listOf(true, false)) assertTrue(lowMemory(ApplicationExitInfo.REASON_LOW_MEMORY, 0, supported))
    }

    @Test fun plainSigkillOnlyCountsWhereLowMemoryCannotBeReported() {
        assertTrue(lowMemory(ApplicationExitInfo.REASON_SIGNALED, OsConstants.SIGKILL, reportSupported = false))
        assertFalse(lowMemory(ApplicationExitInfo.REASON_SIGNALED, OsConstants.SIGKILL, reportSupported = true))
    }

    @Test fun crashesStillRequireRecovery() {
        assertFalse(lowMemory(ApplicationExitInfo.REASON_CRASH, 0))
        assertFalse(lowMemory(ApplicationExitInfo.REASON_CRASH_NATIVE, OsConstants.SIGSEGV))
        assertFalse(lowMemory(ApplicationExitInfo.REASON_SIGNALED, OsConstants.SIGABRT))
        assertFalse(lowMemory(ApplicationExitInfo.REASON_ANR, 0))
        assertFalse(lowMemory(ApplicationExitInfo.REASON_UNKNOWN, 0))
    }
}
