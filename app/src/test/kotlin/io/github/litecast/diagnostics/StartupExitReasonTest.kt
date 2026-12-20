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
    @Test fun lowMemoryKillsAreNotCrashes() {
        assertTrue(Diagnostics.isSystemKill(ApplicationExitInfo.REASON_LOW_MEMORY, 0))
        assertTrue(Diagnostics.isSystemKill(ApplicationExitInfo.REASON_SIGNALED, OsConstants.SIGKILL))
    }

    @Test fun crashesStillRequireRecovery() {
        assertFalse(Diagnostics.isSystemKill(ApplicationExitInfo.REASON_CRASH, 0))
        assertFalse(Diagnostics.isSystemKill(ApplicationExitInfo.REASON_CRASH_NATIVE, OsConstants.SIGSEGV))
        assertFalse(Diagnostics.isSystemKill(ApplicationExitInfo.REASON_SIGNALED, OsConstants.SIGABRT))
        assertFalse(Diagnostics.isSystemKill(ApplicationExitInfo.REASON_ANR, 0))
        assertFalse(Diagnostics.isSystemKill(ApplicationExitInfo.REASON_UNKNOWN, 0))
    }
}
