/* SPDX-License-Identifier: GPL-3.0-only */
package io.github.litecast.diagnostics

import android.content.Intent
import android.opengl.EGL14
import android.opengl.EGLSurface
import io.github.jqssun.airplay.service.AirPlayService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
@Config(sdk = [31, 34])
class BackgroundRecoveryRefusedTest {
    /** Same device stand-ins as ReceiverFailureTest. */
    @Before fun prepareService() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        ReflectionHelpers.setStaticField(EGL14::class.java, "EGL_NO_SURFACE",
            ReflectionHelpers.callConstructor<EGLSurface>(EGLSurface::class.java,
                ReflectionHelpers.ClassParameter.from(java.lang.Long.TYPE, 0L)))
    }

    private fun startRefused(background: Boolean) {
        val controller = Robolectric.buildService(AirPlayService::class.java, Intent(AirPlayService.ACTION_START_SERVER)
            .putExtra(AirPlayService.EXTRA_BACKGROUND_RECOVERY, background)).create()
        try {
            shadowOf(controller.get()).setThrowInStartForeground(IllegalStateException("startForeground not allowed"))
            controller.startCommand(0, 1)
            assertFalse(controller.get().isReceiverActive)
        } finally {
            controller.destroy()
        }
    }

    @Test fun refusedBackgroundRecoveryIsOnlyLogged() {
        val before = Diagnostics.reports.value?.id
        startRefused(background = true)
        assertEquals(before, Diagnostics.reports.value?.id)
    }

    @Test fun otherRefusedStartsAreStillReported() {
        val before = Diagnostics.reports.value?.id
        startRefused(background = false)
        assertNotEquals(before, Diagnostics.reports.value?.id)
        assertEquals("LC-SERVICE-START", Diagnostics.reports.value?.code)
    }
}
