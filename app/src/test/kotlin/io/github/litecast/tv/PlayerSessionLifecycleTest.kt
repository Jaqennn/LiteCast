package io.github.litecast.tv

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLSurface
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.media3.common.PlaybackException
import io.github.jqssun.airplay.R
import io.github.jqssun.airplay.renderer.PlaybackSnapshot
import io.github.jqssun.airplay.service.CastMode
import io.github.jqssun.airplay.service.Preparation
import io.github.litecast.dlna.AvTransport
import io.github.jqssun.airplay.service.AirPlayService
import io.github.litecast.diagnostics.DiagnosticProtocol
import io.github.litecast.diagnostics.Diagnostics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 29, 31, 34])
class PlayerSessionLifecycleTest {

    @Before
    fun setup() = preparePlayerTest()

    @Test
    fun transientPauseDoesNotReleaseWhileFinishingAndScreenOffDo() {
        // Transient pause (system banner / focus jitter / singleTask onNewIntent): must NOT release!
        assertFalse(
            shouldReleaseVisualOnPause(
                isFinishing = false,
                isChangingConfigurations = false,
                isInteractive = true,
            )
        )
        // Explicit finish (e.g. Back): must release immediately
        assertTrue(
            shouldReleaseVisualOnPause(
                isFinishing = true,
                isChangingConfigurations = false,
                isInteractive = true,
            )
        )
        // TV screen turning off / standby: must release immediately
        assertTrue(
            shouldReleaseVisualOnPause(
                isFinishing = false,
                isChangingConfigurations = false,
                isInteractive = false,
            )
        )
        // Config change: never release
        assertFalse(
            shouldReleaseVisualOnPause(
                isFinishing = true,
                isChangingConfigurations = true,
                isInteractive = false,
            )
        )
    }

    @Test
    fun queuedLaunchChecksResumedStateAtDispatchAndAllowsNextCastAfterPause() {
        val app = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildService(AirPlayService::class.java).create()
        val service = controller.get()
        try {
            service.onDisplayPin("1234")
            service.onPlayerResumed(player)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertNull(shadowOf(app).nextStartedActivity)

            service.onPlayerPaused(player)
            service.onDisplayPin("5678")
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(PlayerActivity::class.java.name, shadowOf(app).nextStartedActivity.component?.className)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun delayedOldSessionTeardownAndDisconnectCannotKillNewMirrorSession() {
        val controller = Robolectric.buildService(AirPlayService::class.java).create()
        val service = controller.get()
        try {
            // Session 1 starts
            service.onMirrorRunning(true, 1L)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            val sid1 = service.mirrorSessionId.value
            assertTrue("Session 1 must get positive monotonic ID", sid1 > 0L)
            assertTrue(service.mirroringActive.value)

            // Session 2 starts before session 1's native thread finishes tearing down
            service.onMirrorRunning(true, 2L)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            val sid2 = service.mirrorSessionId.value
            assertTrue("Session ID must strictly increase", sid2 > sid1)
            assertTrue(service.mirroringActive.value)

            // Delayed onMirrorRunning(false) from session 1 must NOT kill session 2
            service.onMirrorRunning(false, 1L)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue("Overlapping old mirror stop must not kill active session 2", service.mirroringActive.value)
            assertEquals(sid2, service.mirrorSessionId.value)

            // Stale releaseVisualSessionSync for session 1 must NOT kill session 2
            service.releaseVisualSessionSync(
                timeoutMs = 500L,
                expectedMirrorSessionId = sid1,
                reason = "stale_session_1",
            )
            assertTrue("Stale release for session 1 must be ignored", service.mirroringActive.value)
            assertEquals(sid2, service.mirrorSessionId.value)
            assertTrue(
                Diagnostics.airPlayEvents.value.any {
                    it.text.contains("player.release.ignored") && it.text.contains("expectedSid=$sid1")
                }
            )

            // Matching release for session 2 cleanly terminates session 2
            service.releaseVisualSessionSync(
                timeoutMs = 500L,
                expectedMirrorSessionId = sid2,
                reason = "user_leave",
            )
            assertFalse(service.mirroringActive.value)
            assertEquals(0L, service.mirrorSessionId.value)
            val session = Diagnostics.sessions.snapshot().first()
            assertEquals(sid2, session.id)
            assertEquals("user_leave", session.endReason)
        } finally {
            controller.destroy()
        }
    }

    private val player = Any()

    private fun AirPlayService.bindDisplay(owner: Any = player): Surface {
        val surface = Surface(SurfaceTexture(1))
        onPlayerSurfaceAvailable(owner, surface)
        return surface
    }

    private fun AirPlayService.unbindDisplay(surface: Surface, owner: Any = player) {
        onPlayerSurfaceDestroyed(owner, surface)
        surface.release()
    }

    private fun AirPlayService.hardware() = ReflectionHelpers.getField<ExecutorService>(this, "_hardwareExecutor")

    // Keep player construction off the main queue until the test has replaced/stopped the URL.
    private fun AirPlayService.withQueuedVideo(block: () -> Unit) {
        val release = CountDownLatch(1)
        val executor = hardware()
        executor.execute { release.await(10, TimeUnit.SECONDS) }
        try {
            block()
        } finally {
            release.countDown()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            main.idle()
        }
    }

    private val main get() = shadowOf(Looper.getMainLooper())

    private fun withSender(test: AirPlayService.() -> Unit) {
        val service = Robolectric.buildService(AirPlayService::class.java).create()
        try {
            service.get().apply {
                onConnectionInit()
                main.idle()
                test()
            }
        } finally {
            service.destroy()
        }
    }

    @Test
    fun audioSetupWithoutATrackDoesNotOpenAnEmptyPlayerOrHideVideoPolls() = withSender {
        val app = shadowOf(RuntimeEnvironment.getApplication())
        assertTrue(canFinishIdle())
        onAudioFormat(2, 352, usingScreen = false, audioId = 1)
        main.idleFor(5, TimeUnit.SECONDS)
        assertTrue(audioOnly.value)
        assertEquals(CastMode.IDLE, currentCastMode())
        assertFalse(currentCastMode().canReturn)
        assertNull(app.nextStartedActivity)
        onVideoSessionPoll()
        main.idle()
        assertTrue(videoSessionPending())
        assertFalse(canFinishIdle())
        assertFalse(currentCastMode().canReturn)
        repeat(5) {
            onVideoSessionPoll()
            main.idleFor(1, TimeUnit.SECONDS)
        }
        assertTrue(canFinishIdle())
        assertNull(app.nextStartedActivity)
        onProgress(0, 44100, 88200)
        main.idle()
        assertEquals(CastMode.MUSIC, currentCastMode())
        assertTrue(currentCastMode().canReturn)
        assertEquals(PlayerActivity::class.java.name, app.nextStartedActivity.component?.className)
        onPlayerPaused(player)
        onProgress(0, 44100, 132300)
        main.idle()
        assertNull("Background music must not relaunch on progress", app.nextStartedActivity)
        onConnectionDestroy()
        main.idle()
        assertTrue(canFinishIdle())
    }

    @Test
    fun screenAudioBeforeDelayedMirrorSurvivesIdleAndActivityReentry() = withSender {
        onAudioFormat(8, 480, usingScreen = true, audioId = 1)
        main.idleFor(5, TimeUnit.SECONDS)
        assertEquals(CastMode.PREPARING, currentCastMode())
        assertEquals(0L, mirrorSessionId.value)
        assertFalse(canFinishIdle())
        assertFalse(audioOnly.value)
        onMirrorRunning(true, 11)
        main.idle()
        assertEquals(11L, mirrorSessionId.value)
        onAudioFormat(8, 480, usingScreen = false, audioId = 1)
        onPlayerPaused(player)
        onPlayerResumed(player)
        main.idleFor(6, TimeUnit.SECONDS)
        assertEquals(Preparation.MIRROR_FRAME, preparation.value)
        assertEquals(CastMode.MIRROR, currentCastMode())
        assertFalse(audioOnly.value)
        videoRenderer.firstFrameCallback!!.invoke(11)
        main.idleFor(30, TimeUnit.SECONDS)
        assertEquals(Preparation.NONE, preparation.value)
        assertEquals(CastMode.MIRROR, currentCastMode())
        onMirrorRunning(false, 11)
        main.idle()
        assertTrue(canFinishIdle())
        assertFalse(audioOnly.value)
    }

    @Test
    fun screenNegotiationExpiresButMirrorNeedsAnUninterruptedForegroundDisplay() = withSender {
        repeat(3) {
            onAudioFormat(8, 480, true, audioId = 1)
            onPlayerResumed(player)
            main.idleFor(4, TimeUnit.SECONDS)
        }
        assertEquals(CastMode.ERROR, currentCastMode())
        assertFalse(currentCastMode().canReturn)
        onMirrorRunning(true, 13)
        onPlayerWindowFocusChanged(player, true)
        main.idleFor(30, TimeUnit.SECONDS)
        assertEquals(13L, mirrorSessionId.value)
        val surface = bindDisplay()
        main.idleFor(12, TimeUnit.SECONDS)
        onPlayerPaused(player)
        main.idleFor(30, TimeUnit.SECONDS)
        assertEquals(13L, mirrorSessionId.value)
        onPlayerResumed(player)
        main.idleFor(10, TimeUnit.SECONDS)
        unbindDisplay(surface)
        main.idleFor(30, TimeUnit.SECONDS)
        assertEquals(13L, mirrorSessionId.value)
        val replacement = bindDisplay()
        main.idleFor(Preparation.MIRROR_FRAME.timeoutMs, TimeUnit.MILLISECONDS)
        unbindDisplay(replacement)
        assertEquals(0L, mirrorSessionId.value)
        assertEquals(CastMode.ERROR, currentCastMode())
        main.idleFor(5, TimeUnit.SECONDS)
        assertTrue(canFinishIdle())
        onMirrorError(14, 1)
        main.idle()
        assertEquals(CastMode.ERROR, currentCastMode())
    }

    @Test
    fun mirrorToHlsAndBackIgnoresLateCallbacksAndNeverReusesAnExpiredPlaylist() = withSender {
        onMirrorRunning(true, 20)
        main.idle()
        onVideoPreparing(21)
        main.idleFor(6, TimeUnit.SECONDS)
        assertEquals(CastMode.PREPARING, currentCastMode())
        assertEquals(0L, mirrorSessionId.value)
        onAudioFormat(2, 352, false, audioId = 1)
        onMirrorRunning(false, 20)
        main.idle()
        assertEquals(Preparation.HLS, preparation.value)
        main.idleFor(10, TimeUnit.SECONDS)
        assertEquals(CastMode.ERROR, currentCastMode())
        onVideoPlay("http://localhost/expired.m3u8", 0f, 21)
        main.idle()
        assertFalse(videoPlaybackActive.value)
        onVideoPreparing(22)
        main.idle()
        onMirrorRunning(true, 23)
        onVideoPlay("http://localhost/delayed.m3u8", 0f, 22)
        onVideoStop(22)
        videoRenderer.recoveryFailedCallback!!.invoke(20)
        videoRenderer.firstFrameCallback!!.invoke(20)
        main.idle()
        assertEquals(Preparation.MIRROR_FRAME, preparation.value)
        assertEquals(23L, mirrorSessionId.value)
        assertNull(airPlayFailure.value)
        val sessions = Diagnostics.sessions.snapshot()
        assertEquals(DiagnosticProtocol.MIRROR, sessions.first().protocol)
        assertEquals(23L, sessions.first().id)
        assertNull(sessions.first().endedAtMs)
        assertEquals(DiagnosticProtocol.VIDEO, sessions[1].protocol)
        assertEquals("timeout_HLS", sessions[2].lastError)
    }

    @Test
    fun urlPlayOutranksAudioAndEarlyExoFailureSurvivesSenderDisconnect() = withSender {
        onMirrorRunning(true, 31)
        main.idle()
        onVideoPlay("http://localhost/movie.mov?token=secret", 0f, 32)
        onAudioFormat(2, 352, false, audioId = 1)
        onMirrorRunning(false, 31)
        // Run before posted Exo construction. No test sends a request or needs a real codec.
        Handler(Looper.getMainLooper()).post {
            assertEquals(CastMode.VIDEO, currentCastMode())
            assertEquals(Preparation.NONE, preparation.value)
            assertTrue(airPlayVideoPlayer.onError!!.invoke(
                PlaybackException("secret", null, PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)
            ))
            onConnectionDestroy()
        }
        main.idle()
        assertFalse(videoPlaybackActive.value)
        assertEquals(CastMode.ERROR, currentCastMode())
        assertTrue(airPlayFailure.value!!.isNotBlank())
        assertTrue(Diagnostics.airPlayEvents.value.none { "secret" in it.text || "http://" in it.text })
        assertEquals("ERROR_CODE_DECODER_INIT_FAILED", Diagnostics.sessions.snapshot().first().lastError)
        onConnectionInit()
        onMirrorRunning(true, 33)
        main.idleFor(6, TimeUnit.SECONDS)
        assertEquals(CastMode.MIRROR, currentCastMode())
        assertNull(airPlayFailure.value)
    }

    @Test
    fun reconnectAndSecondSenderCannotInheritOldStopTimeoutOrDecoderFailure() = withSender {
        onVideoPreparing(40)
        main.idleFor(9, TimeUnit.SECONDS)
        onConnectionDestroy()
        onConnectionInit()
        onVideoPreparing(41)
        onVideoStop(40)
        main.idleFor(7, TimeUnit.SECONDS)
        assertEquals(Preparation.HLS, preparation.value)
        onMirrorRunning(true, 42)
        main.idle()
        onMirrorRunning(true, 43)
        onMirrorRunning(false, 42)
        onMirrorError(42, 3)
        videoRenderer.recoveryFailedCallback!!.invoke(42)
        main.idle()
        assertEquals(43L, mirrorSessionId.value)
        videoRenderer.firstFrameCallback!!.invoke(43)
        main.idleFor(30, TimeUnit.SECONDS)
        assertEquals(CastMode.MIRROR, currentCastMode())
    }

    @Test
    fun dlnaTakeoverIgnoresAirPlayDisconnectAndLatePlayerStop() = withSender {
        onVideoPreparing(51)
        main.idle()
        val host = ReflectionHelpers.getField<AvTransport.Host>(this, "_dlnaHost")
        host.dlnaLoad("http://localhost/movie.mp4", "test", "video/mp4", true)
        onConnectionDestroy()
        onVideoStop(51)
        Handler(Looper.getMainLooper()).post {
            assertEquals(AirPlayService.VideoSource.DLNA, videoSource.value)
            assertEquals(CastMode.VIDEO, currentCastMode())
            assertEquals(Preparation.NONE, preparation.value)
            stopVideoPlayback()
        }
        main.idle()
        assertTrue(canFinishIdle())
        // Generic video.end and player.mode still use the AirPlay event buffer.
        Diagnostics.appendAirPlay("player.mode selected=IDLE reason=mode=IDLE")
        Diagnostics.appendDlna("SSDP search from 192.168.1.2")
        val history = Diagnostics.sessions.snapshot()
        assertEquals(DiagnosticProtocol.DLNA, history.first().protocol)
        assertEquals(videoPlaySeq.value, history.first().id)
        assertEquals("DLNA stopped (local)", history.first().endReason)
        assertEquals(DiagnosticProtocol.VIDEO, history[1].protocol)
        assertEquals("replaced", history[1].endReason)
    }

    @Test
    fun failedListenerIsReportedEvenWhenTheSetupConnectionClosesImmediately() = withSender {
        onMirrorError(60, 1)
        onConnectionDestroy()
        main.idle()
        assertEquals(CastMode.ERROR, currentCastMode())
        assertEquals("mirror_start_1", Diagnostics.sessions.snapshot().first().lastError)
        assertFalse(currentCastMode().canReturn)
        main.idleFor(5, TimeUnit.SECONDS)
        assertTrue(canFinishIdle())
    }

    @Test
    fun retryWhileErrorCardIsVisibleReusesFocusButWaitsForANewGate() = withSender {
        onPlayerResumed(player)
        onPlayerWindowFocusChanged(player, true)
        val old = bindDisplay()
        onMirrorRunning(true, 61)
        main.idleFor(30, TimeUnit.MILLISECONDS)
        onMirrorRunning(true, 62)
        main.idleFor(30, TimeUnit.MILLISECONDS)
        assertFalse(ReflectionHelpers.getField<Boolean>(this, "_mirrorGateOpened"))
        videoRenderer.recoveryFailedCallback!!.invoke(62)
        main.idle()
        assertEquals(CastMode.ERROR, currentCastMode())
        unbindDisplay(old)
        onMirrorRunning(true, 63)
        main.idle()
        val replacement = bindDisplay()
        main.idleFor(35, TimeUnit.MILLISECONDS)
        assertFalse(ReflectionHelpers.getField<Boolean>(this, "_mirrorGateOpened"))
        main.idleFor(25, TimeUnit.MILLISECONDS)
        unbindDisplay(replacement)
        assertTrue(ReflectionHelpers.getField<Boolean>(this, "_mirrorGateOpened"))
        assertEquals(63L, mirrorSessionId.value)
        assertNull(airPlayFailure.value)
    }

    @Test
    fun handoffWithoutZeroConnectionsCannotCarryMetadataOrPendingUrlIntoNextCast() = withSender {
        onAudioFormat(2, 352, false, audioId = 1)
        onProgress(0, 44100, 88200)
        main.idle()
        assertEquals(CastMode.MUSIC, currentCastMode())
        onConnectionInit()
        onSenderReplaced()
        onConnectionDestroy()
        onAudioFormat(2, 352, false, audioId = 1)
        main.idle()
        assertEquals(1, connectionCount.value)
        assertTrue(canFinishIdle())
        assertEquals(0L, durationMs.value)
        onVideoPreparing(64)
        main.idle()
        onConnectionInit()
        onSenderReplaced()
        onConnectionDestroy()
        onMirrorRunning(true, 65)
        onVideoPlay("http://localhost/delayed", 0f, 64)
        onVideoStop(64)
        main.idle()
        assertEquals(CastMode.MIRROR, currentCastMode())
        assertEquals(65L, mirrorSessionId.value)
        assertEquals(Preparation.MIRROR_FRAME, preparation.value)
    }

    @Test
    fun setupBeforeUiDispatchBuffersOnlyTheNewSendersFirstVideoData() = withSender {
        videoRenderer.diagnosticCallback = { Diagnostics.appendAirPlay(it) }
        onMirrorRunning(true, 71)
        onMirrorRunning(true, 72)
        val idr = byteArrayOf(0, 0, 0, 1, 0x65)
        onVideoData(idr, 0L, false, 71)
        repeat(3) { onVideoData(idr, 0L, false, 72) }
        main.idle()
        val inputs = Diagnostics.airPlayEvents.value.filter { "video.input.first" in it.text }
        assertEquals(1, inputs.size)
        assertTrue("sid=72" in inputs.single().text)
        assertEquals(72L, mirrorSessionId.value)
        onMirrorRunning(true, 73)
        onConnectionDestroy()
        main.idle()
        assertTrue(canFinishIdle())
    }

    @Test
    fun urlWithoutSurfaceOrWithSlowBufferingOnlyShowsANonFatalWarning() = withSender {
        withQueuedVideo {
            onVideoPlay("http://localhost/album.mov", 0f, 81)
            main.idleFor(30, TimeUnit.SECONDS)
            assertEquals(CastMode.VIDEO, currentCastMode())
            assertFalse(canFinishIdle())
            assertEquals(getString(R.string.lc_error_slow_start), videoError.value)
            assertFalse(videoErrorFatal.value)
            assertNull(airPlayFailure.value)

            onPlayerResumed(player)
            val surface = Surface(SurfaceTexture(2))
            onPlayerPlaybackSurfaceAvailable(player, surface)
            val buffering = PlaybackSnapshot(0f, 0f, 0f, false, true, buffering = true)
            airPlayVideoPlayer.onPlaybackInfo!!.invoke(buffering)
            main.idleFor(35, TimeUnit.SECONDS)
            assertTrue(videoPlaybackActive.value)
            assertFalse(videoErrorFatal.value)
            // Ready and audibly advancing without a rendered video frame.
            airPlayVideoPlayer.onPlaybackInfo!!.invoke(buffering.copy(
                position = 1f, duration = 180f, rate = 1f, ready = true, playerReady = true, buffering = false,
            ))
            main.idleFor(30, TimeUnit.SECONDS)
            assertNull(videoError.value)
            assertEquals(1000L, videoPlaybackInfo.value.positionMs)
            assertTrue(videoPlaybackActive.value)
            onPlayerPlaybackSurfaceDestroyed(player, surface)
            surface.release()
            onVideoStop(81)
            main.idle()
            assertTrue(canFinishIdle())
        }
        assertTrue(Diagnostics.airPlayEvents.value.none { "exo.init" in it.text })
    }

    @Test
    fun staleActivityAndLegacyMainCannotStealMirrorSurfaceOrFreezeGate() = withSender {
        val oldOwner = Any()
        val legacyOwner = Any()
        val oldSurface = Surface(SurfaceTexture(10))
        val legacySurface = Surface(SurfaceTexture(11))
        val newSurface = Surface(SurfaceTexture(12))
        try {
            onPlayerResumed(oldOwner)
            onPlayerSurfaceAvailable(oldOwner, oldSurface)
            onPlayerResumed(player)
            onPlayerWindowFocusChanged(player, true)
            onPlayerSurfaceAvailable(player, newSurface)
            onMirrorRunning(true, 130)
            main.idle()

            // Stale Activity and legacy MainActivity callbacks must be ignored once current player owns the session.
            onPlayerSurfaceAvailable(oldOwner, oldSurface)
            onPlayerSurfaceDestroyed(oldOwner, oldSurface)
            onPlayerSurfaceAvailable(legacyOwner, legacySurface, legacyFallback = true)
            onPlayerSurfaceDestroyed(legacyOwner, legacySurface, legacyFallback = true)
            onPlayerStopped(oldOwner)

            assertTrue(videoRenderer.hasDisplaySurface())
            main.idleFor(60, TimeUnit.MILLISECONDS)
            assertTrue(ReflectionHelpers.getField<Boolean>(this, "_mirrorGateOpened"))
        } finally {
            onPlayerStopped(player)
            oldSurface.release()
            legacySurface.release()
            newSurface.release()
        }
    }

    @Test
    fun mirrorGateUses50msFromHomeOrPlayerForegroundAnd500msFromBackgroundHdmi() = withSender {
        val homeOwner = Any()
        val surface = Surface(SurfaceTexture(20))
        try {
            // Case 1: HomeActivity in foreground -> 50ms gate.
            onHomeResumed(homeOwner)
            onAudioFormat(8, 480, usingScreen = true, audioId = 140)
            main.idle()
            onMirrorRunning(true, 141)
            onPlayerResumed(player)
            onPlayerWindowFocusChanged(player, true)
            onPlayerSurfaceAvailable(player, surface)
            main.idleFor(35, TimeUnit.MILLISECONDS)
            assertFalse(ReflectionHelpers.getField<Boolean>(this, "_mirrorGateOpened"))
            main.idleFor(25, TimeUnit.MILLISECONDS)
            assertTrue(ReflectionHelpers.getField<Boolean>(this, "_mirrorGateOpened"))

            // Case 2: Launched from background / external HDMI -> stays 500ms even after PlayerActivity resumes.
            onMirrorRunning(false, 141)
            onHomePaused(homeOwner)
            onPlayerPaused(player)
            main.idle()
            onAudioFormat(8, 480, usingScreen = true, audioId = 142)
            main.idle()
            onMirrorRunning(true, 143)
            onPlayerResumed(player)
            onPlayerWindowFocusChanged(player, true)
            onPlayerSurfaceAvailable(player, surface)
            main.idleFor(400, TimeUnit.MILLISECONDS)
            assertFalse(ReflectionHelpers.getField<Boolean>(this, "_mirrorGateOpened"))
            main.idleFor(150, TimeUnit.MILLISECONDS)
            assertTrue(ReflectionHelpers.getField<Boolean>(this, "_mirrorGateOpened"))
        } finally {
            onPlayerStopped(player)
            surface.release()
        }
    }

    @Test
    fun playlistRemoveTransitionsWithoutStoppingAndTimesOutCleanlyIfAbandoned() = withSender {
        withQueuedVideo {
            onVideoPlay("http://localhost/q1.m3u8", 0f, 150)
            main.idle()
            assertEquals(CastMode.VIDEO, currentCastMode())

            // Quality switch: playlistRemove -> QUEUE -> playlistInsert (new HLS) -> play.
            onVideoPlaylistRemove(151)
            main.idle()
            assertFalse(videoPlaybackActive.value)
            assertEquals(Preparation.QUEUE, preparation.value)
            assertEquals(CastMode.PREPARING, currentCastMode())
            assertTrue(videoSessionPending())
            assertFalse(canFinishIdle())

            onVideoPreparing(152)
            main.idle()
            assertEquals(Preparation.HLS, preparation.value)
            onVideoPlay("http://localhost/q2.m3u8", 12f, 152)
            main.idle()
            assertEquals(CastMode.VIDEO, currentCastMode())
            assertEquals(Preparation.NONE, preparation.value)

            // Abandoned transition without /stop must time out cleanly after 8s.
            onVideoPlaylistRemove(153)
            main.idle()
            assertEquals(Preparation.QUEUE, preparation.value)
            main.idleFor(Preparation.QUEUE.timeoutMs - 100, TimeUnit.MILLISECONDS)
            assertEquals(Preparation.QUEUE, preparation.value)
            main.idleFor(200, TimeUnit.MILLISECONDS)
            assertEquals(Preparation.NONE, preparation.value)
            assertEquals(CastMode.ERROR, currentCastMode())
            val session = Diagnostics.sessions.snapshot().first()
            assertEquals(DiagnosticProtocol.VIDEO, session.protocol)
            assertEquals(videoPlaySeq.value, session.id)
            assertEquals("timeout_QUEUE", session.lastError)
        }
    }

    @Test
    fun urlToMirrorKeepsScreenAudioUntilTheDisplayGateOpens() = withSender {
        withQueuedVideo {
            onVideoPlay("http://localhost/movie", 0f, 81)
            main.idle()
            onAudioFormat(8, 480, usingScreen = true, audioId = 82)
            main.idle()
            assertEquals(CastMode.VIDEO, currentCastMode())
            onMirrorRunning(true, 83)
            main.idleFor(30, TimeUnit.SECONDS)
            assertEquals(CastMode.MIRROR, currentCastMode())
            assertNull(airPlayFailure.value)
        }
        assertEquals("", audioRenderer.codecLabel)
        onPlayerResumed(player)
        onPlayerWindowFocusChanged(player, true)
        val surface = bindDisplay()
        main.idleFor(550, TimeUnit.MILLISECONDS)
        hardware().submit {}.get(5, TimeUnit.SECONDS)
        assertEquals("AAC-ELD", audioRenderer.codecLabel)
        assertFalse(audioOnly.value)
        videoRenderer.firstFrameCallback!!.invoke(83)
        main.idleFor(30, TimeUnit.SECONDS)
        assertEquals(CastMode.MIRROR, currentCastMode())
        unbindDisplay(surface)
    }

    @Test
    fun companionAlacPayloadCannotInterruptPlayingAirPlayUrl() = withSender {
        withQueuedVideo {
            onVideoPlay("http://localhost/movie", 0f, 32)
            main.idle()
            val sequence = videoPlaySeq.value
            airPlayVideoPlayer.onVideoSize!!.invoke(1920, 1080, 16f / 9)
            val playing = PlaybackSnapshot(0f, 120f, 1f, true, true, playerReady = true)
            airPlayVideoPlayer.onPlaybackInfo!!.invoke(playing)
            main.idleFor(11, TimeUnit.SECONDS)
            airPlayVideoPlayer.onPlaybackInfo!!.invoke(playing.copy(position = 11f))
            onAudioFormat(2, 352, usingScreen = false, audioId = 33)
            onAudioDataStarted(33)
            onMetadata("minm".toByteArray() + byteArrayOf(0, 0, 0, 1, 32)) // whitespace
            onProgress(0, 0, 0)
            main.idle()
            assertEquals(CastMode.VIDEO, currentCastMode())
            assertFalse(audioOnly.value)
            assertEquals(sequence, videoPlaySeq.value)
            assertEquals(1920 to 1080, videoPlaybackSize.value)
            assertEquals(11_000L, videoPlaybackInfo.value.positionMs)
            assertTrue(videoPlaybackInfo.value.playing)
            onAudioTeardown()
            main.idle()
            assertTrue(videoPlaybackActive.value)
            onVideoStop(32)
            main.idle()
            assertTrue(canFinishIdle())
        }
        assertEquals("", audioRenderer.codecLabel)
    }

    @Test
    fun resentCoverKeepsTheSameBitmapAndIsRestoredAfterAReset() = withSender {
        fun cover(color: Int) = java.io.ByteArrayOutputStream().also {
            val bitmap = android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(color)
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        onCoverArt(cover(0xFF2040A0.toInt()))
        main.idle()
        val first = trackInfo.value.coverArt
        assertTrue(first != null)
        onCoverArt(cover(0xFF2040A0.toInt()))
        main.idle()
        assertTrue(trackInfo.value.coverArt === first)
        onConnectionDestroy()
        onCoverArt(cover(0xFF2040A0.toInt())) // compared before the queued reset runs
        main.idle()
        onCoverArt(cover(0xFFA04020.toInt()))
        main.idle()
        assertTrue(trackInfo.value.coverArt != null && trackInfo.value.coverArt !== first)
    }

    @Test
    fun aCoverThatReturnsBeforeTheQueueRunsIsNotSkipped() = withSender {
        fun cover(color: Int) = java.io.ByteArrayOutputStream().also {
            val bitmap = android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(color)
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        val a = cover(0xFF2040A0.toInt())
        val b = cover(0xFFA04020.toInt())
        onCoverArt(a)
        main.idle()
        onCoverArt(b)
        main.idle()
        val shownB = trackInfo.value.coverArt
        onCoverArt(a)
        onCoverArt(b) // compared while b is still the current cover
        main.idle()
        val last = trackInfo.value.coverArt
        assertTrue(last != null && last !== shownB)
        onCoverArt(b)
        main.idle()
        assertTrue("b is current again, so repeating it changes nothing", trackInfo.value.coverArt === last)
    }

    @Test
    fun repeatedProgressAtZeroIsStillReported() = withSender {
        onProgress(0, 0, 44_100L * 60)
        main.idle()
        val before = progressReports.value
        onProgress(0, 0, 44_100L * 60)
        main.idle()
        assertEquals(before + 1, progressReports.value)
    }

    @Test
    fun hlsAndUrlIgnoreCompanionUntilTheSameSetupHasTrackInformation() = withSender {
        withQueuedVideo {
            onVideoPreparing(78)
            onAudioFormat(2, 352, false, audioId = 79)
            onAudioDataStarted(79)
            main.idle()
            assertEquals(Preparation.HLS, preparation.value)
            onVideoPlay("http://localhost/movie", 0f, 78)
            main.idle()
            assertTrue(videoPlaybackActive.value)
            // No second first-packet callback will come when the title arrives late.
            onMetadata("minm".toByteArray() + byteArrayOf(0, 0, 0, 4) + "Song".toByteArray())
            main.idle()
            assertEquals(CastMode.MUSIC, currentCastMode())
            assertEquals("Song", trackInfo.value.title)
            assertFalse(videoPlaybackActive.value)
        }
    }

    @Test
    fun urlYieldsOnlyToMatchingAudioWithFreshMetadataAndPayload() = withSender {
        withQueuedVideo {
            onVideoPlay("http://localhost/movie", 0f, 81)
            main.idle()
            onAudioFormat(2, 352, false, audioId = 82)
            onProgress(0, 0, 88200)
            onAudioFormat(4, 1024, false, audioId = 83)
            onAudioDataStarted(82)
            main.idle()
            assertEquals(CastMode.VIDEO, currentCastMode())
            assertFalse(audioOnly.value)
            onAudioDataStarted(83)
            main.idle()
            assertEquals(CastMode.VIDEO, currentCastMode()) // setup 82's duration is stale
            onAudioFormat(4, 1024, false, audioId = 84)
            onProgress(0, 0, 132300)
            main.idle()
            assertEquals(CastMode.VIDEO, currentCastMode())
            onAudioDataStarted(84)
            main.idle()
            assertFalse(videoPlaybackActive.value)
            assertEquals(CastMode.MUSIC, currentCastMode())
            assertTrue(currentCastMode().canReturn)
            onVideoStop(81)
        }
        assertEquals("AAC-LC", audioRenderer.codecLabel)
        onAudioTeardown()
        onAudioDataStarted(84)
        main.idle()
        assertFalse(playing.value)
        onConnectionDestroy()
        main.idle()
        assertTrue(canFinishIdle())
    }

    @Test
    fun onlyMatchingStandaloneMediaSupersedesAnUnfinishedScreenSetup() = withSender {
        onAudioFormat(8, 480, true, audioId = 84)
        onAudioFormat(2, 352, false, audioId = 85)
        onAudioDataStarted(84)
        main.idle()
        assertEquals(Preparation.SCREEN, preparation.value)
        onAudioDataStarted(85)
        main.idleFor(Preparation.SCREEN.timeoutMs, TimeUnit.MILLISECONDS)
        assertEquals(Preparation.NONE, preparation.value)
        assertNull(airPlayFailure.value)
        assertEquals(CastMode.MUSIC, currentCastMode())
        hardware().submit {}.get(5, TimeUnit.SECONDS)
        assertEquals("ALAC", audioRenderer.codecLabel)
    }

    @Test
    fun liveAirPlayAudioTakesOverDlnaOnlyOnFirstMediaPayload() = withSender {
        val host = ReflectionHelpers.getField<AvTransport.Host>(this, "_dlnaHost")
        host.dlnaLoad("http://localhost/movie.mp4", "test", "video/mp4", true)
        onAudioFormat(2, 352, usingScreen = false, audioId = 88)
        Handler(Looper.getMainLooper()).post {
            assertEquals(AirPlayService.VideoSource.DLNA, videoSource.value)
            assertTrue(videoPlaybackActive.value)
            assertFalse(audioOnly.value)
            assertEquals("", audioRenderer.codecLabel)
        }
        onAudioDataStarted(88)
        main.idle()
        hardware().submit {}.get(5, TimeUnit.SECONDS)
        assertEquals("ALAC", audioRenderer.codecLabel)
        assertFalse(videoPlaybackActive.value)
        assertTrue(trackInfo.value.title.isEmpty())
        assertEquals(0L, durationMs.value)
        assertEquals(CastMode.MUSIC, currentCastMode())
        assertTrue(currentCastMode().canReturn)
        assertFalse(canFinishIdle())
        onAudioTeardown()
        onAudioFormat(2, 352, usingScreen = false, audioId = 89)
        main.idle()
        assertTrue(canFinishIdle())
        assertFalse(currentCastMode().canReturn)
    }

    @Test
    fun pendingVisualAnnouncementsPreventIdleFinishUntilAppliedOrRetired() = withSender {
        assertTrue(canFinishIdle())
        onAudioFormat(8, 480, true, audioId = 98)
        assertFalse(canFinishIdle())
        onAudioTeardown()
        main.idle()
        assertTrue(canFinishIdle())
        onAudioFormat(2, 352, false, audioId = 99)
        main.idle()
        assertTrue(canFinishIdle())
        onAudioDataStarted(99)
        assertFalse(canFinishIdle())
        onAudioTeardown()
        main.idle()
        assertTrue(canFinishIdle())
        onMirrorRunning(true, 100)
        assertEquals(CastMode.IDLE, currentCastMode())
        assertFalse(canFinishIdle())
        main.idle()
        onMirrorRunning(false, 100)
        main.idle()
        assertTrue(canFinishIdle())
        onVideoPreparing(101)
        assertFalse(canFinishIdle())
        onVideoStop(101)
        main.idle()
        assertTrue(canFinishIdle())
        onVideoPlay("http://localhost/movie", 0f, 102)
        assertFalse(canFinishIdle())
        onConnectionDestroy()
        main.idle()
        assertTrue(canFinishIdle())
    }

    @Test
    fun oldActivityPauseFocusLossAndStopCannotCloseTheNewPlayersGate() = withSender {
        val old = Any()
        onPlayerResumed(old)
        onPlayerWindowFocusChanged(old, true)
        onPlayerResumed(player)
        onPlayerWindowFocusChanged(player, true)
        onPlayerPaused(old)
        onPlayerWindowFocusChanged(old, false)
        onPlayerStopped(old)
        assertTrue(isCurrentPlayer(player))
        assertFalse(isCurrentPlayer(old))
        onMirrorRunning(true, 103)
        val surface = bindDisplay()
        main.idleFor(550, TimeUnit.MILLISECONDS)
        assertTrue(ReflectionHelpers.getField<Boolean>(this, "_mirrorGateOpened"))
        unbindDisplay(surface)
    }

    @Test
    @Config(sdk = [31, 34])
    fun stoppingReplacedActivityLeavesHlsPreparationToTheForegroundInstance() = withSender {
        onVideoPreparing(105)
        main.idle()
        // Exercise PlayerActivity's actual pause/stop and release path. Both instances
        // have bound the same video sequence, so a session-id-only check would fail.
        fun openPlayer() = Robolectric.buildActivity(PlayerActivity::class.java).create().start().resume().also {
            val binding = ReflectionHelpers.getField<ServiceBinding>(it.get(), "binding")
            binding.service.value = this
            binding.onConnected!!.invoke(this)
            it.get().onWindowFocusChanged(true)
        }
        val old = openPlayer()
        old.pause()
        val current = openPlayer()
        old.stop().destroy()
        assertEquals(Preparation.HLS, preparation.value)
        assertTrue(ReflectionHelpers.getField<Boolean>(this, "_playerResumed"))
        assertTrue(ReflectionHelpers.getField<Boolean>(this, "_playerWindowFocused"))
        current.pause().stop().destroy()
        assertEquals(Preparation.NONE, preparation.value)
        assertNull(ReflectionHelpers.getField<Runnable?>(this, "_prepareTimeout"))
        assertTrue(canFinishIdle())
    }

    class DisconnectTrackingService : AirPlayService() {
        var disconnects = 0
        override fun disconnectClients() { disconnects++ }
    }

    @Test
    fun cancelledScreenDisconnectsImmediatelyAndRejectsQueuedAndLateSetupsUntilReconnect() {
        val controller = Robolectric.buildService(DisconnectTrackingService::class.java).create()
        try {
            controller.get().apply {
                onConnectionInit()
                onAudioFormat(8, 480, true, audioId = 110)
                main.idle()
                val app = shadowOf(RuntimeEnvironment.getApplication())
                assertEquals(PlayerActivity::class.java.name, app.nextStartedActivity.component?.className)
                onMirrorRunning(true, 111) // announced before TV exit, still queued on main
                releaseVisualSessionSync(reason = "user_leave")
                assertEquals(1, disconnects)
                main.idle()
                assertTrue(canFinishIdle())
                onAudioFormat(8, 480, true, audioId = 112)
                onMirrorRunning(true, 113)
                onMirrorError(114, 1)
                main.idleFor(20, TimeUnit.SECONDS)
                assertTrue(canFinishIdle())
                assertEquals(0L, mirrorSessionId.value)
                assertNull(app.nextStartedActivity)

                onConnectionDestroy()
                onConnectionInit()
                onMirrorRunning(true, 115)
                main.idle()
                assertEquals(115L, mirrorSessionId.value)
                assertEquals(CastMode.MIRROR, currentCastMode())
            }
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun cancellingScreenDoesNotDisconnectANewerAnnouncedUrlOrHlsPreparation() {
        val controller = Robolectric.buildService(DisconnectTrackingService::class.java).create()
        try {
            controller.get().apply {
                onConnectionInit()
                onAudioFormat(8, 480, true, audioId = 120)
                main.idle()
                onVideoPreparing(121)
                releaseVisualSessionSync(reason = "user_leave")
                assertEquals(0, disconnects)
                main.idle()
                assertEquals(Preparation.HLS, preparation.value)
                releaseVisualSessionSync(reason = "user_leave")
                assertEquals(0, disconnects)
                assertTrue(canFinishIdle())
            }
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun leavingScreenAndHlsPreparationCancelsTimersAndLatePlaylist() = withSender {
        onAudioFormat(8, 480, usingScreen = true, audioId = 101)
        main.idle()
        assertTrue(preparingVisualSession())
        releaseVisualSessionSync(reason = "pause_screen_off")
        assertNull(ReflectionHelpers.getField<Runnable?>(this, "_prepareTimeout"))
        assertEquals(Preparation.NONE, preparation.value)
        main.idleFor(Preparation.SCREEN.timeoutMs, TimeUnit.MILLISECONDS)
        assertTrue(canFinishIdle())
        assertNull(airPlayFailure.value)

        onVideoPreparing(102)
        main.idle()
        assertTrue(preparingVisualSession())
        releaseVisualSessionSync(reason = "user_leave")
        assertNull(ReflectionHelpers.getField<Runnable?>(this, "_prepareTimeout"))
        onVideoPlay("http://localhost/delayed.m3u8", 0f, 102)
        main.idleFor(Preparation.HLS.timeoutMs, TimeUnit.MILLISECONDS)
        assertTrue(canFinishIdle())
        assertFalse(videoPlaybackActive.value)
        assertNull(airPlayFailure.value)
    }

    @Test
    fun feedbackStagesIncludeAirPlayDiagnosticEvents() {
        Diagnostics.appendAirPlay("server.bind.ok requestedPort=7000 boundPort=41234 fallback=true deviceid=3A:4B:5C:6D:7E:8F")
        Diagnostics.appendAirPlay("mdns.register.ok type=_airplay._tcp name=轻投 deviceid=3A:4B:5C:6D:7E:8F port=41234 ip=192.168.1.50")
        Diagnostics.appendAirPlay("video.error code=403 https://example.org/movie?token=credential")
        Diagnostics.appendAirPlay("setup.stream type=110 ekey=private-key")
        Diagnostics.appendDlna("DLNA SetAVTransportURI CurrentURIMetaData=<DIDL>private-title</DIDL>")
        val combined = Diagnostics.feedbackStages(
            airPlay = "1700000000.000 tid=100 mirror.session.start",
            dlnaEvents = Diagnostics.dlnaEvents.value.map { it.line } + "12:00:00 DLNA ready",
            airPlayEvents = Diagnostics.airPlayEvents.value.map { it.line },
        )
        assertTrue(combined.contains("server.bind.ok"))
        assertTrue(combined.contains("mdns.register.ok"))
        assertTrue(combined.contains("mirror.session.start"))
        assertTrue(combined.contains("DLNA ready"))
        assertTrue("video.error code=403" in combined)
        assertTrue("setup.stream type=110" in combined)
        for (value in listOf("example.org", "credential", "private-key", "private-title", "192.168.1.50", "3A:4B:5C")) {
            assertFalse("A private field reached feedback", value in combined)
        }
    }
}

private fun preparePlayerTest() {
    val app = RuntimeEnvironment.getApplication()
    shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
    ReflectionHelpers.setStaticField(
        EGL14::class.java,
        "EGL_NO_SURFACE",
        ReflectionHelpers.callConstructor<EGLSurface>(
            EGLSurface::class.java,
            ReflectionHelpers.ClassParameter.from(java.lang.Long.TYPE, 0L),
        ),
    )
    Diagnostics.clearAirPlayEvents()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31, 34], qualifiers = "zh-rCN-w960dp-h540dp-land-television-xhdpi")
class PlayerIdleTimeoutTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun realPlayerCancelsIdleFinishForDelayedVideoThenClosesOnDisconnect() {
        preparePlayerTest()
        val controller = Robolectric.buildService(AirPlayService::class.java).create()
        val service = controller.get()
        val finishes = mutableListOf<String>()
        val main = shadowOf(Looper.getMainLooper())
        try {
            service.onConnectionInit()
            compose.mainClock.autoAdvance = false
            compose.setContent {
                LiteCastTheme {
                    PlayerScreen(service, pin = null, surfaceVisible = false,
                        onFinishReason = { finishes.add(it) }, onFinish = { finishes.add("unexpected") })
                }
            }
            compose.mainClock.advanceTimeBy(1_000)
            compose.onNodeWithTag("player-IDLE").assertIsDisplayed()
            service.onAudioFormat(8, 480, true, audioId = 1)
            main.idle()
            compose.mainClock.advanceTimeBy(5_000)
            compose.onNodeWithTag("player-PREPARING").assertIsDisplayed()
            assertTrue(finishes.isEmpty())

            service.onMirrorRunning(true, 90)
            main.idle()
            compose.mainClock.advanceTimeBy(5_000)
            compose.onNodeWithTag("player-MIRROR").assertIsDisplayed()
            assertTrue(finishes.isEmpty())

            service.onConnectionDestroy()
            main.idle()
            compose.mainClock.advanceTimeBy(5_000)
            compose.onNodeWithTag("player-IDLE").assertIsDisplayed()
            assertEquals(listOf("idle_timeout"), finishes)
        } finally {
            controller.destroy()
        }
    }
}
