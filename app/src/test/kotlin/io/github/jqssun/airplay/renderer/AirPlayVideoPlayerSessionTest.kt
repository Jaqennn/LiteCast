/* SPDX-License-Identifier: GPL-3.0-only */
package io.github.jqssun.airplay.renderer

import android.app.Application
import android.os.Looper
import androidx.media3.common.PlaybackException
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.IOException
import java.net.SocketTimeoutException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class AirPlayVideoPlayerSessionTest {
    @Test
    fun synchronousExitInvalidatesPendingPrepareAndQueuedStop() {
        val player = AirPlayVideoPlayer(ApplicationProvider.getApplicationContext())
        val events = mutableListOf<String>()
        val snapshots = mutableListOf<PlaybackSnapshot>()
        player.diagnosticCallback = { events.add(it) }
        player.onPlaybackInfo = { snapshots.add(it) }

        player.play("http://localhost/old", 0f)
        player.stop()
        player.play("http://localhost/new", 0f)
        player.stopSync()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(events.isEmpty())
        assertEquals(-1f, snapshots.single().duration)
    }

    @Test
    fun exoErrorRetainsCauseChainAndCodeWithoutCredentialBearingMessages() {
        val cause = IOException("Authorization: Bearer secret", SocketTimeoutException("host:1234"))
        val error = PlaybackException(
            "https://example.org/private/video?token=secret", cause, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        )
        val summary = AirPlayVideoPlayer.errorSummary(error)
        assertTrue(summary.contains("code=${error.errorCode}"))
        assertTrue(summary.contains("cause=IOException cause=SocketTimeoutException"))
        assertFalse(summary.contains("secret"))
        assertFalse(summary.contains("host"))
        assertFalse(summary.contains("https"))
    }
}
