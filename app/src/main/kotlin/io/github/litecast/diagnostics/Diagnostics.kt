/* SPDX-License-Identifier: GPL-3.0-only */
package io.github.litecast.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.system.OsConstants
import android.util.AtomicFile
import androidx.annotation.RequiresApi
import io.github.jqssun.airplay.Prefs
import io.github.jqssun.airplay.get
import io.github.litecast.DeviceInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Local, bounded crash record. No network upload and no attempt to restart a dying process. */
object Diagnostics {
    private lateinit var app: Context
    private val current = MutableStateFlow<DiagnosticReport?>(null)
    val reports = current.asStateFlow()
    internal val sessions = DiagnosticSessionTracker()
    private val dlna = MutableStateFlow<List<DiagnosticEvent>>(emptyList())
    internal val dlnaEvents = dlna.asStateFlow()
    private val airPlay = MutableStateFlow<List<DiagnosticEvent>>(emptyList())
    internal val airPlayEvents = airPlay.asStateFlow()
    private var previousTrailId: String? = null

    /** Sanitize before retaining events, including the independent artwork logger. */
    internal fun appendDlna(message: String): String {
        val safe = DiagnosticReport.event(message.take(8192))
        val line = DiagnosticEvent(System.currentTimeMillis(), safe)
        dlna.update { events -> events.takeLast(95) + line }
        return safe
    }

    /** Current-process AirPlay discovery, bind, video codec and player lifecycle events for feedback export. */
    internal fun appendAirPlay(message: String): String {
        val safe = DiagnosticReport.event(message.take(2048))
        val line = DiagnosticEvent(System.currentTimeMillis(), safe)
        airPlay.update { events -> events.takeLast(119) + line }
        return safe
    }

    internal fun clearAirPlayEvents() {
        airPlay.value = emptyList()
    }

    internal fun feedbackStages(
        airPlay: String,
        dlnaEvents: List<String>,
        airPlayEvents: List<String> = emptyList(),
    ): String = buildList {
        if (airPlayEvents.isNotEmpty()) add("AirPlay 诊断事件 / AirPlay events\n" + airPlayEvents.joinToString("\n", transform = DiagnosticReport::event))
        if (airPlay.isNotBlank()) add("AirPlay 当前运行阶段 / Current process stages\n" + DiagnosticReport.redactLines(airPlay.trim()))
        if (dlnaEvents.isNotEmpty()) add("DLNA 运行日志 / DLNA events\n" + dlnaEvents.joinToString("\n", transform = DiagnosticReport::event))
    }.joinToString("\n\n")
    @Volatile private var stage = "application"
    private var installed = false
    private val lock = Any()
    private val preferences get() = app.getSharedPreferences("litecast.diagnostics", Context.MODE_PRIVATE)
    private val file get() = AtomicFile(File(app.filesDir, "litecast-diagnostic.json"))

    @Synchronized
    fun install(context: Context) {
        if (installed) return
        app = context.applicationContext ?: context
        current.value = read()
        val interrupted = preferences.getString("startup_stage", null)
        if (interrupted != null) {
            // A low-memory kill during startup is not a crash and must not block later starts
            if (!endedByLowMemory(app, preferences.getLong("startup_time", 0L))) {
                record("LC-START-INTERRUPTED", interrupted,
                    "Previous startup did not finish. No crash stack was captured; the process may have crashed or been ended by the system/user.", true)
            }
            endStartup()
        }
        // Preserve the previous process trail before the new receiver starts appending.
        val trace = File(app.filesDir, "litecast-airplay-trace.txt")
        if (trace.exists()) {
            val trail = readNativeTrace(trace)
            if (trail.isNotBlank()) {
                val existing = current.value
                val detail = "Last saved AirPlay stages. This is not a crash stack; a normal process termination can also leave this record.\n" + trail
                if (existing?.recoveryRequired == true) {
                    // Extra breadcrumbs enrich the same failure; they must not create a
                    // fresh crash ID/time or invalidate a previous acknowledgement.
                    persist(existing.copy(detail = DiagnosticReport.redact(existing.detail + "\n\n" + detail)))
                } else if (!trail.trimEnd().endsWith("server.destroy.done")) {
                    previousTrailId = record("LC-AIRPLAY-LAST-RUN", "AirPlay previous process", detail).id
                }
            }
            trace.delete()
        }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                record("LC-JAVA-CRASH", stage, DiagnosticReport.describe(error), true)
                endStartup()
            } catch (_: Throwable) {
                // Never replace the original exception or block the system's crash handling.
            } finally {
                if (previous != null) previous.uncaughtException(thread, error)
                else {
                    android.os.Process.killProcess(android.os.Process.myPid())
                    kotlin.system.exitProcess(10)
                }
            }
        }
        installed = true
    }

    fun device(context: Context): String {
        val info = DeviceInfo.current(context)
        @Suppress("DEPRECATION")
        val versionCode = context.packageManager.getPackageInfo(context.packageName, 0).versionCode
        return "${info.brand} / ${info.model}\n${info.android} / API ${Build.VERSION.SDK_INT}\n" +
            "LiteCast ${info.app} ($versionCode) / ${Build.SUPPORTED_ABIS.joinToString()}\nBuild: ${Build.DISPLAY}"
    }

    fun record(code: String, at: String, error: Throwable): DiagnosticReport =
        record(code, at, DiagnosticReport.describe(error))

    fun record(code: String, at: String, detail: String, recovery: Boolean = false): DiagnosticReport {
        val report = DiagnosticReport(UUID.randomUUID().toString().take(8), System.currentTimeMillis(), code,
            at, runCatching { device(app) }.getOrDefault("Device information unavailable"),
            DiagnosticReport.redact(detail), recovery)
        return persist(report)
    }

    private fun persist(report: DiagnosticReport): DiagnosticReport {
        synchronized(lock) {
            runCatching {
                val json = JSONObject().put("id", report.id).put("time", report.time).put("code", report.code)
                    .put("stage", report.stage).put("device", report.device).put("detail", report.detail)
                    .put("recovery", report.recoveryRequired)
                val target = file
                val stream = target.startWrite()
                try {
                    stream.write(json.toString().toByteArray(Charsets.UTF_8))
                    target.finishWrite(stream)
                } catch (error: Exception) {
                    target.failWrite(stream)
                    throw error
                }
            }
            current.value = report
        }
        return report
    }

    fun needsRecovery(): Boolean = current.value?.let {
        it.recoveryRequired && preferences.getString("retry_id", null) != it.id
    } ?: false

    fun needsAttention(report: DiagnosticReport): Boolean =
        report.code != "LC-AIRPLAY-LAST-RUN" && preferences.getString("viewed_id", null) != report.id
    fun acknowledge(report: DiagnosticReport) { preferences.edit().putString("viewed_id", report.id).apply() }
    fun allowRetry() { current.value?.let { preferences.edit().putString("retry_id", it.id).commit() } }

    fun beginStartup(at: String) {
        stage = at
        // Synchronous: a native crash cannot run the Java uncaught exception handler.
        preferences.edit().putString("startup_stage", at).putLong("startup_time", System.currentTimeMillis()).commit()
    }

    /** Android 11+ records why a process ended. Unknown causes still count as a failed startup. */
    private fun endedByLowMemory(context: Context, startedAt: Long): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || startedAt == 0L) return false
        return runCatching {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            manager.getHistoricalProcessExitReasons(null, 0, 5)
                .firstOrNull { it.processName == context.packageName && it.timestamp >= startedAt }
                ?.let { isLowMemoryKill(it.reason, it.status, ActivityManager.isLowMemoryKillReportSupported()) }
        }.getOrNull() ?: false
    }

    /** Only devices that cannot report low-memory kills show them as a plain SIGKILL. */
    @RequiresApi(Build.VERSION_CODES.R)
    internal fun isLowMemoryKill(reason: Int, status: Int, reportSupported: Boolean): Boolean =
        reason == ApplicationExitInfo.REASON_LOW_MEMORY ||
            (!reportSupported && reason == ApplicationExitInfo.REASON_SIGNALED && status == OsConstants.SIGKILL)

    fun endStartup() {
        preferences.edit().remove("startup_stage").remove("startup_time").commit()
        stage = "receiver runtime"
    }

    fun nativeTracePath(): String = File(app.filesDir, "litecast-airplay-trace.txt").absolutePath

    fun nativeTraceText(): String = readNativeTrace(File(nativeTracePath()))

    /** Both QR entry points call this once on a worker, without starting or binding the receiver. */
    internal fun share(context: Context, lanIp: String): LogShareServer {
        val info = DeviceInfo.current(context)
        val config = runCatching {
            val prefs = context.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE)
            val resolution = when (val value = prefs[Prefs.RESOLUTION]) {
                Prefs.AUTO -> "自动"
                Prefs.PORTRAIT -> "竖屏"
                Prefs.LANDSCAPE -> "横屏"
                else -> value
            }
            val hevc = when (prefs[Prefs.H265]) {
                Prefs.ON -> "开启"
                Prefs.OFF -> "关闭"
                else -> "自动"
            }
            "$resolution / ${prefs[Prefs.MAX_FPS]} fps 上限 / H.265 $hevc"
        }.getOrDefault("未知")
        val saved = current.value
        val snapshot = DiagnosticSnapshot(
            capturedAtMs = System.currentTimeMillis(),
            device = "${info.brand} ${info.model} · ${info.android} · 轻投 ${info.app}",
            settings = "镜像设置 $config · ${networkType(context, lanIp)}",
            airPlay = airPlay.value,
            dlna = dlna.value,
            native = nativeTraceText(),
            sessions = sessions.snapshot(),
            report = saved,
            previousExit = if (Build.VERSION.SDK_INT >= 30) previousExit(context) else null,
            // An acknowledged crash can survive several restarts. Keep it in the attachment,
            // but stop treating it as the latest failure once recovery has been allowed.
            reportRelevant = when {
                saved == null -> false
                saved.code == "LC-AIRPLAY-LAST-RUN" -> saved.id == previousTrailId
                saved.recoveryRequired -> preferences.getString("retry_id", null) != saved.id
                else -> true
            },
        )
        return LogShareServer.start(lanIp, DiagnosticFormatter.export(snapshot))
    }

    @Suppress("DEPRECATION")
    private fun networkType(context: Context, lanIp: String): String = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.allNetworks.firstOrNull { net ->
            cm.getLinkProperties(net)?.linkAddresses?.any { it.address.hostAddress == lanIp } == true
        } ?: return@runCatching null
        val caps = cm.getNetworkCapabilities(network) ?: return@runCatching null
        when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "有线"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            else -> null
        }
    }.getOrNull() ?: "局域网"

    @RequiresApi(30)
    private fun previousExit(context: Context): DiagnosticSnapshot.PreviousExit? = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        // Look at the most recent exit only. Do not skip over a normal exit to find an older crash.
        val prior = am.getHistoricalProcessExitReasons(null, 0, 5)
            .firstOrNull { it.processName == context.packageName }
        when (prior?.reason) {
            ApplicationExitInfo.REASON_CRASH -> DiagnosticSnapshot.PreviousExit.CRASH
            ApplicationExitInfo.REASON_CRASH_NATIVE -> DiagnosticSnapshot.PreviousExit.NATIVE_CRASH
            ApplicationExitInfo.REASON_ANR -> DiagnosticSnapshot.PreviousExit.ANR
            else -> null
        }
    }.getOrNull()

    private fun readNativeTrace(trace: File): String = runCatching {
        java.io.RandomAccessFile(trace, "r").use { input ->
            val count = minOf(input.length(), 12000L).toInt()
            input.seek(input.length() - count)
            val data = ByteArray(count)
            input.readFully(data)
            String(data, Charsets.UTF_8)
        }
    }.getOrDefault("")

    private fun read(): DiagnosticReport? = runCatching {
        val data = file.openRead().use { input ->
            val bytes = ByteArray(96_001)
            var size = 0
            while (size < bytes.size) {
                val n = input.read(bytes, size, bytes.size - size)
                if (n < 0) break
                size += n
            }
            check(size <= 96_000)
            String(bytes, 0, size, Charsets.UTF_8)
        }
        val json = JSONObject(data)
        DiagnosticReport(json.getString("id"), json.getLong("time"), json.getString("code"),
            json.getString("stage"), json.getString("device"), json.getString("detail"), json.optBoolean("recovery"))
    }.getOrNull()
}
