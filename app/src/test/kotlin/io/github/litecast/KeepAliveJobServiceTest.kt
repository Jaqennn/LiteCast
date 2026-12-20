/* SPDX-License-Identifier: GPL-3.0-only */
package io.github.litecast

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import io.github.jqssun.airplay.BootReceiver
import io.github.jqssun.airplay.Prefs
import io.github.jqssun.airplay.service.AirPlayService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class KeepAliveJobServiceTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val prefs get() = app.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE)

    @Before fun reset() {
        prefs.edit().clear().commit()
        KeepAliveJobService.reschedule(app)
        shadowOf(app).clearStartedServices()
        setBootCount(7)
    }

    private fun setBootCount(n: Int) = Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, n)
    private fun setMinutes(n: Int) = Prefs.KEEP_ALIVE_MINUTES.write(prefs, n).also { shadowOf(android.os.Looper.getMainLooper()).idle() }
    private fun runJob() = Robolectric.buildService(KeepAliveJobService::class.java).create().get().onStartJob(null)

    private fun assertReceiverStarted() {
        val started = shadowOf(app).nextStartedService
        assertEquals(ComponentName(app, AirPlayService::class.java), started?.component)
        assertEquals(AirPlayService.ACTION_START_SERVER, started?.action)
    }

    private fun assertNothingStarted() = assertNull(shadowOf(app).nextStartedService)

    @Test fun offByDefault() {
        KeepAliveJobService.ensureScheduled(app)
        assertTrue(KeepAliveJobService.pending(app).isEmpty())
        assertFalse(runJob())
        assertNothingStarted()
    }

    @Test fun settingTheIntervalSchedulesChangesAndCancels() {
        for (minutes in listOf(5, 15, 30)) {
            setMinutes(minutes)
            val job = KeepAliveJobService.pending(app).single()
            assertEquals(minutes * 60_000L, job.minLatencyMillis)
            assertTrue(job.isPersisted)
        }
        setMinutes(0)
        assertTrue(KeepAliveJobService.pending(app).isEmpty())
    }

    @Test fun startingTheAppDoesNotPostponeAPendingCheck() {
        setMinutes(5)
        val first = KeepAliveJobService.pending(app).single()
        KeepAliveJobService.ensureScheduled(app)
        assertTrue(first === KeepAliveJobService.pending(app).single())
    }

    @Test fun jobStartsTheReceiverStaysActiveAndKeepsTheChain() {
        setMinutes(5)
        assertTrue(runJob())
        assertReceiverStarted()
        assertEquals(5 * 60_000L, KeepAliveJobService.pending(app).first().minLatencyMillis)
    }

    @Test fun runningReceiverIsLeftAlone() {
        setMinutes(5)
        val manager = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(manager).setServices(listOf(ActivityManager.RunningServiceInfo().apply {
            service = ComponentName(app, AirPlayService::class.java); foreground = true; pid = 1
        }))
        assertFalse(runJob())
        assertNothingStarted()
        assertFalse(KeepAliveJobService.pending(app).isEmpty())
    }

    @Test fun receivingTurnedOffIsHonoured() {
        setMinutes(5)
        prefs.edit().putBoolean(LiteCast.PREF_RECEIVER_ENABLED, false).commit()
        runJob()
        assertNothingStarted()
    }

    @Test fun withoutBootStartOnlyTheCurrentBootIsRecovered() {
        setMinutes(5)
        Prefs.BOOT_AUTO_START.write(prefs, false)
        KeepAliveJobService.markStarted(app)
        runJob()
        assertReceiverStarted()
        setBootCount(8)
        assertFalse(runJob())
        assertNothingStarted()
    }

    @Test fun choicesCycleThroughOff() {
        assertEquals(listOf(5, 15, 30, 0), generateSequence(5) { KeepAliveJobService.nextChoice(it) }.take(4).toList())
        assertEquals(15, KeepAliveJobService.nextChoice(10))
        assertEquals(0, KeepAliveJobService.nextChoice(60))
    }

    @Test fun bootBroadcastHonoursItsOwnSetting() {
        BootReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertReceiverStarted()
        BootReceiver().onReceive(app, Intent(Intent.ACTION_SCREEN_ON))
        assertNothingStarted()
        Prefs.BOOT_AUTO_START.write(prefs, false)
        BootReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertNothingStarted()
    }
}
