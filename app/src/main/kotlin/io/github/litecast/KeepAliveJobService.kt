/*
 * Copyright (C) 2026 LiteCast contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.litecast

import android.app.ActivityManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.edit
import io.github.jqssun.airplay.BootReceiver
import io.github.jqssun.airplay.Prefs
import io.github.jqssun.airplay.get
import io.github.jqssun.airplay.service.AirPlayService

/**
 * "Keep LiteCast running" (off by default). Made for the XGIMI Z9X, whose firmware does not deliver
 * BOOT_COMPLETED to third-party apps and never restarts their services after a low-memory kill.
 *
 * Periodic jobs cannot run more often than every 15 minutes, so each job schedules the next one. Two
 * ids alternate because scheduling the id of a running job would stop it.
 */
class KeepAliveJobService : JobService() {
    private val handler = Handler(Looper.getMainLooper())
    private var nextScheduled = true

    override fun onStartJob(params: JobParameters?): Boolean {
        val prefs = getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE)
        val minutes = prefs[Prefs.KEEP_ALIVE_MINUTES]
        if (minutes == 0) return false
        // First, so that being killed during this check does not break the chain
        nextScheduled = schedule(this, if (params?.jobId == JOB_A) JOB_B else JOB_A, minutes)
        val running = isReceiverRunning(this)
        if (!shouldRun(this, prefs) || (running && !processJustStarted())) {
            if (nextScheduled) return false
            finish(params, 0L)
            return true
        }
        // Waking the process for this job can also revive the sticky receiver just before this point
        if (!running) BootReceiver.startReceiver(this, background = true)
        // A running job protects the process; without it the app can be killed while AirPlay starts
        finish(params, STARTUP_MS)
        return true
    }

    private fun processJustStarted(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
        SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime() < STARTUP_MS

    /** Without a next check, JobScheduler retries this one with its own backoff. */
    private fun finish(params: JobParameters?, delayMs: Long) {
        handler.postDelayed({ jobFinished(params, !nextScheduled) }, delayMs)
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        handler.removeCallbacksAndMessages(null)
        return !nextScheduled
    }

    companion object {
        private const val TAG = "KeepAliveJob"
        private const val STARTUP_MS = 20_000L
        private const val PREF_STARTED_BOOT = "litecast_started_boot"
        internal const val JOB_A = 0x4C43
        internal const val JOB_B = 0x4C44

        /** Choices in settings; 0 is off. */
        private val CHOICES = intArrayOf(0, 5, 15, 30)

        fun nextChoice(minutes: Int): Int = CHOICES.firstOrNull { it > minutes } ?: 0

        /** Jobs survive reboots and updates; this only fills in a missing one. */
        fun ensureScheduled(context: Context) {
            val minutes = context.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE)[Prefs.KEEP_ALIVE_MINUTES]
            if (minutes > 0 && pending(context).isEmpty()) schedule(context, JOB_A, minutes)
        }

        /** Applies a changed interval immediately. */
        fun reschedule(context: Context) {
            runCatching { scheduler(context).run { cancel(JOB_A); cancel(JOB_B) } }
            ensureScheduled(context)
        }

        /**
         * With "Start with the TV" off, only recover a receiver that already ran since this boot. When
         * the boot cannot be identified, leave it off rather than start it against the setting.
         */
        internal fun shouldRun(context: Context, prefs: SharedPreferences): Boolean {
            if (!prefs.getBoolean(LiteCast.PREF_RECEIVER_ENABLED, true)) return false
            if (prefs[Prefs.BOOT_AUTO_START]) return true
            val boot = bootCount(context) ?: return false
            return prefs.getInt(PREF_STARTED_BOOT, -1) == boot
        }

        fun markStarted(context: Context) {
            val prefs = context.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE)
            val boot = bootCount(context) ?: return
            if (prefs.getInt(PREF_STARTED_BOOT, -1) != boot) prefs.edit { putInt(PREF_STARTED_BOOT, boot) }
        }

        /** Android 12+ refuses to start the receiver from the background without this exemption. */
        fun needsBatteryExemption(context: Context): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !(context.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(context.packageName)

        internal fun pending(context: Context): List<JobInfo> =
            runCatching { scheduler(context).allPendingJobs.filter { it.id == JOB_A || it.id == JOB_B } }.getOrDefault(emptyList())

        private fun schedule(context: Context, id: Int, minutes: Int): Boolean {
            val scheduled = try {
                scheduler(context).schedule(
                    JobInfo.Builder(id, ComponentName(context, KeepAliveJobService::class.java))
                        .setMinimumLatency(minutes * 60_000L)
                        .setPersisted(true)
                        .build()
                ) == JobScheduler.RESULT_SUCCESS
            } catch (e: RuntimeException) {
                Log.w(TAG, "could not schedule", e)
                false
            }
            if (!scheduled) Log.w(TAG, "the next check was not scheduled")
            return scheduled
        }

        private fun scheduler(context: Context) = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler

        /** Null before Android 7, and wherever the counter is missing. */
        private fun bootCount(context: Context): Int? =
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) null
            else Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0).takeIf { it > 0 }

        @Suppress("DEPRECATION") // still returns the app's own services
        private fun isReceiverRunning(context: Context): Boolean {
            val receiver = ComponentName(context, AirPlayService::class.java)
            return (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getRunningServices(Int.MAX_VALUE)
                .any { it.service == receiver && it.foreground && it.pid != 0 }
        }
    }
}
