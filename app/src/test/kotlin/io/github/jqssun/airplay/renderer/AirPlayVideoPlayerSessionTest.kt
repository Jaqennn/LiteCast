/* SPDX-License-Identifier: GPL-3.0-only */
package io.github.jqssun.airplay.renderer

import android.app.Application
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.test.core.app.ApplicationProvider
import io.github.jqssun.airplay.Prefs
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
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun selectedAudioWithUnsupportedVideoCountsAsAudioOnly() {
        fun group(mime: String, support: Int) = Tracks.Group(
            TrackGroup(Format.Builder().setSampleMimeType(mime).build()),
            false, intArrayOf(support), booleanArrayOf(support == C.FORMAT_HANDLED),
        )
        fun audioOnly(vararg groups: Tracks.Group) = AirPlayVideoPlayer.isAudioOnly(Tracks(groups.toList()))

        val audio = group(MimeTypes.AUDIO_AAC, C.FORMAT_HANDLED)
        val unsupportedVideo = group(MimeTypes.VIDEO_H265, C.FORMAT_UNSUPPORTED_SUBTYPE)
        assertTrue(audioOnly(audio, unsupportedVideo))
        assertFalse(audioOnly(audio, group(MimeTypes.VIDEO_H264, C.FORMAT_HANDLED)))
        assertTrue(audioOnly(audio))
        assertFalse(audioOnly(group(MimeTypes.AUDIO_AAC, C.FORMAT_UNSUPPORTED_SUBTYPE)))
        assertFalse(audioOnly())
    }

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

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun loadControlUsesFastPlaybackThresholdsAndPreservesLargeDefaultBuffers() {
        val control = AirPlayVideoPlayer.createLoadControl()
        val playbackMs = org.robolectric.util.ReflectionHelpers.getField<Long>(control, "bufferForPlaybackUs") / 1000L
        val rebufferMs = org.robolectric.util.ReflectionHelpers.getField<Long>(control, "bufferForPlaybackAfterRebufferUs") / 1000L
        val minMs = org.robolectric.util.ReflectionHelpers.getField<Long>(control, "minBufferUs") / 1000L
        val maxMs = org.robolectric.util.ReflectionHelpers.getField<Long>(control, "maxBufferUs") / 1000L
        assertEquals(1_000L, playbackMs)
        assertEquals(2_000L, rebufferMs)
        assertEquals(DefaultLoadControl.DEFAULT_MIN_BUFFER_MS.toLong(), minMs)
        assertEquals(DefaultLoadControl.DEFAULT_MAX_BUFFER_MS.toLong(), maxMs)
        assertTrue(minMs >= 8_000L)
    }

    @Test
    fun airPlayRateResumePreservesTvSpeedAndExplicitPlayResetHonorsOneX() {
        // Resuming from pause with /rate?value=1.0 preserves TV-configured speed.
        assertEquals(1.5f, AirPlayVideoPlayer.resolveAirPlayRateSpeed(1.0f, wasPlaying = false, currentSpeed = 1.5f))
        assertEquals(0.25f, AirPlayVideoPlayer.resolveAirPlayRateSpeed(1.0f, wasPlaying = false, currentSpeed = 0.25f))
        // Explicit /rate?value=1.0 while already playing resets to 1.0x.
        assertEquals(1.0f, AirPlayVideoPlayer.resolveAirPlayRateSpeed(1.0f, wasPlaying = true, currentSpeed = 1.5f))
        // Non-1.0 rates always apply whether paused or playing.
        assertEquals(2.0f, AirPlayVideoPlayer.resolveAirPlayRateSpeed(2.0f, wasPlaying = false, currentSpeed = 1.5f))
        assertEquals(0.5f, AirPlayVideoPlayer.resolveAirPlayRateSpeed(0.5f, wasPlaying = true, currentSpeed = 1.0f))
        // Minimum floor clamping.
        assertEquals(0.1f, AirPlayVideoPlayer.resolveAirPlayRateSpeed(0.01f, wasPlaying = true, currentSpeed = 1.0f))
    }

    @Test
    fun maxFpsPrefBoundsPreventUint8Overflow() {
        assertTrue(Prefs.MAX_FPS.valid(1))
        assertTrue(Prefs.MAX_FPS.valid(60))
        assertTrue(Prefs.MAX_FPS.valid(120))
        assertTrue(Prefs.MAX_FPS.valid(255))
        assertFalse(Prefs.MAX_FPS.valid(0))
        assertFalse(Prefs.MAX_FPS.valid(-5))
        assertFalse(Prefs.MAX_FPS.valid(256))
        assertFalse(Prefs.MAX_FPS.valid(Int.MAX_VALUE))
    }
}
