/* SPDX-License-Identifier: GPL-3.0-only */
package io.github.litecast.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import io.github.jqssun.airplay.Prefs
import java.io.File
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class DiagnosticSnapshotTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private fun LogShareServer.read(path: String = ""): String =
        URI(url + path).toURL().openConnection().apply {
            connectTimeout = 3000
            readTimeout = 3000
        }.getInputStream().bufferedReader().use { it.readText() }

    @Config(sdk = [23, 30])
    @Test fun eachQrRefreshesBothTracksOnceWithoutChangingRecovery() {
        Diagnostics.install(app)
        val saved = Diagnostics.reports.value
        val recovering = Diagnostics.needsRecovery()
        val prefs = app.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE)
        Prefs.RESOLUTION.write(prefs, "1920x1080")
        Prefs.H265.write(prefs, Prefs.OFF)
        val trace = File(Diagnostics.nativeTracePath())
        trace.writeText("1700000000.000 tid=1 request.other.first-route\n")
        Diagnostics.appendAirPlay("video.codec.error http=403 host=private.local")
        Diagnostics.share(app, "127.0.0.1").use { first ->
            trace.appendText("1700000000.001 tid=1 request.other.next-route\n")
            Prefs.H265.write(prefs, Prefs.ON)
            Diagnostics.appendAirPlay("video.codec.error http=503")
            val html = first.read()
            val full = first.read("/report.txt")
            assertTrue(">" + LogShareServer.escapeHtml(full) + "</textarea>" in html)
            assertTrue("1920x1080" in full && "H.265 关闭" in full)
            assertTrue("request.other.first-route" in full)
            assertTrue("http=403" in html && "private.local" !in html)
            assertFalse("next-route" in html || "http=503" in full)
            assertEquals(full, first.read("/report.txt"))
            Diagnostics.share(app, "127.0.0.1").use { second ->
                assertTrue(first.token != second.token)
                val refreshed = second.read("/report.txt")
                assertTrue("request.other.next-route" in refreshed && "H.265 开启" in refreshed)
                assertTrue("http=503" in refreshed)
            }
        }
        assertEquals(saved, Diagnostics.reports.value)
        assertEquals(recovering, Diagnostics.needsRecovery())
    }

    @Test fun onlyTheMostRecentMainProcessExitCanSignalAnAbnormalExit() {
        Diagnostics.install(app)
        val manager = shadowOf(app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
        fun exit(name: String, reason: Int) {
            manager.addApplicationExitInfo(
                ApplicationExitInfoBuilder.newBuilder().setProcessName(name).setReason(reason).build()
            )
        }
        fun report() = Diagnostics.share(app, "127.0.0.1").use { it.read("/report.txt") }
        exit(app.packageName, ApplicationExitInfo.REASON_ANR)
        exit(app.packageName + ":other", ApplicationExitInfo.REASON_USER_REQUESTED)
        assertTrue("上次进程异常 · ANR" in report())
        exit(app.packageName, ApplicationExitInfo.REASON_LOW_MEMORY)
        assertFalse("上次进程异常" in report())
        exit(app.packageName, ApplicationExitInfo.REASON_CRASH_NATIVE)
        assertTrue("上次进程异常 · NATIVE_CRASH" in report())
    }
}
