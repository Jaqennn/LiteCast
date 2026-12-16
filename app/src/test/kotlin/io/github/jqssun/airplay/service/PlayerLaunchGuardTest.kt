/* SPDX-License-Identifier: GPL-3.0-only */

package io.github.jqssun.airplay.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerLaunchGuardTest {

    @Test
    fun skipsRelaunchWhenPlayerIsAlreadyResumed() {
        assertTrue(shouldLaunchPlayerActivity(launchOnConnect = true, playerResumed = false))
        assertFalse(shouldLaunchPlayerActivity(launchOnConnect = true, playerResumed = true))
        assertFalse(shouldLaunchPlayerActivity(launchOnConnect = false, playerResumed = false))
        assertFalse(shouldLaunchPlayerActivity(launchOnConnect = false, playerResumed = true))
    }
}
