/* SPDX-License-Identifier: GPL-3.0-only */

package io.github.jqssun.airplay.renderer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BraviaHevcAdaptiveWorkaroundTest {

    @Test
    fun enablesWorkaroundForHevcOnSonyBraviaMt5891UpToAndroid9() {
        assertTrue(
            needsBraviaAtvHevcNoAdaptivePlaybackWorkaround(
                codecMimeType = "video/hevc",
                sdkInt = 28,
                device = "BRAVIA_ATV2",
            )
        )
        assertTrue(
            needsBraviaAtvHevcNoAdaptivePlaybackWorkaround(
                codecMimeType = "video/hevc",
                sdkInt = 28,
                device = "BRAVIA_ATV3_4K",
            )
        )
        assertTrue(
            needsBraviaAtvHevcNoAdaptivePlaybackWorkaround(
                codecMimeType = "video/hevc",
                sdkInt = 26,
                device = "BRAVIA_ATV2",
            )
        )
        assertFalse(
            needsBraviaAtvHevcNoAdaptivePlaybackWorkaround(
                codecMimeType = "video/hevc",
                sdkInt = 29,
                device = "BRAVIA_ATV2",
            )
        )
        assertFalse(
            needsBraviaAtvHevcNoAdaptivePlaybackWorkaround(
                codecMimeType = "video/avc",
                sdkInt = 28,
                device = "BRAVIA_ATV2",
            )
        )
        assertFalse(
            needsBraviaAtvHevcNoAdaptivePlaybackWorkaround(
                codecMimeType = "video/hevc",
                sdkInt = 28,
                device = "BRAVIA_VH2",
            )
        )
    }
}
