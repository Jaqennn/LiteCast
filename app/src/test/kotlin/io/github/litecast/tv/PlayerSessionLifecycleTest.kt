package io.github.litecast.tv

import android.opengl.EGL14
import android.opengl.EGLSurface
import io.github.jqssun.airplay.service.AirPlayService
import io.github.litecast.diagnostics.Diagnostics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 29])
class PlayerSessionLifecycleTest {

    @Before
    fun setup() {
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
            service.onPlayerResumed()
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertNull(shadowOf(app).nextStartedActivity)

            service.onPlayerPaused()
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
            service.onMirrorRunning(true)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            val sid1 = service.mirrorSessionId.value
            assertTrue("Session 1 must get positive monotonic ID", sid1 > 0L)
            assertTrue(service.mirroringActive.value)

            // Session 2 starts before session 1's native thread finishes tearing down
            service.onMirrorRunning(true)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            val sid2 = service.mirrorSessionId.value
            assertTrue("Session ID must strictly increase", sid2 > sid1)
            assertTrue(service.mirroringActive.value)

            // Delayed onMirrorRunning(false) from session 1 must NOT kill session 2
            service.onMirrorRunning(false)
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
                    it.contains("player.release.ignored") && it.contains("expectedSid=$sid1")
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
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun feedbackStagesIncludeAirPlayDiagnosticEvents() {
        Diagnostics.appendAirPlay("server.bind.ok requestedPort=7000 boundPort=41234 fallback=true deviceid=3A:4B:5C:6D:7E:8F")
        Diagnostics.appendAirPlay("mdns.register.ok type=_airplay._tcp name=轻投 deviceid=3A:4B:5C:6D:7E:8F port=41234 ip=192.168.1.50")
        val combined = Diagnostics.feedbackStages(
            airPlay = "1700000000.000 tid=100 mirror.session.start",
            dlnaEvents = listOf("12:00:00 DLNA ready"),
            airPlayEvents = Diagnostics.airPlayEvents.value,
        )
        assertTrue(combined.contains("server.bind.ok"))
        assertTrue(combined.contains("mdns.register.ok"))
        assertTrue(combined.contains("mirror.session.start"))
        assertTrue(combined.contains("DLNA ready"))
    }
}
