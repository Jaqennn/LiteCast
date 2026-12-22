/* SPDX-License-Identifier: GPL-3.0-only */
package io.github.litecast.diagnostics

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Presentation only. Counts describe retained records, not packets sent by a client. */
internal object DiagnosticFormatter {
    private const val TARGET = 1000
    internal const val LIMIT = 1200
    private const val LAST_RUN = "LC-AIRPLAY-LAST-RUN"
    private val nativeLine = Regex("""^(\d+)\.(\d{3}) (?:tid=\d+ )?(.+)$""")
    private val status = Regex("""(?i)\bhttp[ =]([45]\d\d)\b""")
    private val audioErrors = Regex("""\berrors=(\d+)\b""")
    private val fault = Regex("""(?i)\b(?:error(?:_occurred)?(?!=(?:false|0)\b)|failed|failure|timeout|refused|rejected|timed out|exhausted)\b|_timeout\b|\btimeout_|\.fail\b|error=true|completed=false""")
    private val field = Regex("""(\w+)=(\S+)""")
    private val failureCode = Regex("""\b(?:ERROR_CODE_[A-Z_]+|0x[0-9a-fA-F]+|codecCode=-?\d+|[A-Za-z.]+Exception)\b""")

    fun export(s: DiagnosticSnapshot): DiagnosticExport {
        val owner = s.sessions.firstOrNull()
        // Rejection before the player starts creates no owner. It may follow an ended cast,
        // but a failed command must never take over a live cast.
        val rejected = if (owner != null && owner.endedAtMs == null) null else s.dlna.lastOrNull {
            it.timeMs > (owner?.endedAtMs ?: 0L) && rejectedUri.matches(it.text)
        }
        val latest = if (rejected == null) owner else DiagnosticSession(
            DiagnosticProtocol.DLNA, -1, rejected.timeMs, rejected.timeMs, "SetAVTransportURI rejected", rejected.text,
        )
        val primary = latest?.protocol ?: inferProtocol(s)
        val dlnaFirst = primary == DiagnosticProtocol.DLNA
        val history = historySummary(s)
        val native = s.native.lineSequence().mapNotNull { line ->
            val match = nativeLine.matchEntire(line) ?: return@mapNotNull null
            val (seconds, ms, text) = match.destructured
            val time = (seconds + ms).toLongOrNull() ?: return@mapNotNull null
            DiagnosticEvent(time, text)
        }.toList()
        val events = if (dlnaFirst) s.dlna else (s.airPlay + native).sortedBy { it.timeMs }
        val selected = when {
            rejected != null -> listOf(rejected)
            latest != null -> events.filter { belongsTo(it, latest) }
            else -> events
        }
        val lastFailure = selected.lastOrNull {
            isError(it.text) && !it.text.startsWith("DLNA cover ") && !it.text.startsWith("video.end ") &&
                !it.text.startsWith("mirror.session.end ") && !it.text.startsWith("player.mode ")
        }
        val dlnaMessage = selected.lastOrNull { it.text.startsWith("DLNA AVTransport ERROR_OCCURRED: ") }
            ?.text?.substringAfter(": ")
        val header = summary(s, primary, latest, lastFailure?.text, dlnaMessage, history)
        val lines = timeline(selected)
        val previous = if (rejected != null) owner else s.sessions.getOrNull(1)
        val extra = buildList {
            if (history != null && s.report != null && s.reportRelevant) {
                val important = s.report.detail.lineSequence().map(::stageOf).filter { line ->
                    line.isNotBlank() && !line.startsWith("Last saved AirPlay stages.") && noise(line) == null
                }.toList()
                val context = if (s.report.code == LAST_RUN) important.takeLast(3) else important.take(2)
                if (context.isNotEmpty()) add(Row(1, context.joinToString("\n") { it.abbreviate(105) }))
            }
            if (previous != null) add(Row(2, "上次 " + describe(previous) + " · " + result(previous)))
        }
        val compact = fit(header, lines + extra)
        val airPlay = listOfNotNull(
            section("AirPlay 诊断事件", s.airPlay),
            s.native.takeIf { it.isNotBlank() }?.let { "AirPlay 当前运行阶段\n$it" },
        ).joinToString("\n\n")
        val dlna = section("DLNA 运行日志", s.dlna)
        val full = listOfNotNull(
            header, if (dlnaFirst) dlna else airPlay, if (dlnaFirst) airPlay else dlna,
            s.report?.text(),
        ).filter { it.isNotBlank() }.joinToString("\n\n")
        return DiagnosticExport(compact, full, s.capturedAtMs)
    }

    private fun section(title: String, events: List<DiagnosticEvent>): String? =
        if (events.isEmpty()) null else title + "\n" + events.joinToString("\n") { it.line }

    private val rejectedUri = Regex("""DLNA AVTransport/SetAVTransportURI HTTP=[45]\d\d\b.*""")
    private val sid = Regex("""\bsid=(\d+)\b""")
    private val seq = Regex("""\bseq=(\d+)\b""")

    private fun belongsTo(event: DiagnosticEvent, session: DiagnosticSession): Boolean {
        val text = event.text
        // The asynchronous probe is logged before its ownership check. Only the tracker can
        // attribute a probe failure. Keep all raw probe events in the full attachment.
        if (text.startsWith("DLNA format probe ")) return false
        val mirror = session.protocol == DiagnosticProtocol.MIRROR
        val terminal = if (mirror) text.startsWith("mirror.session.end ") else text.startsWith("video.end ")
        val id = (if (mirror) sid else seq).find(text)?.groupValues?.get(1)?.toLongOrNull()
        if (id != null && id != session.id) return false
        if (mirror && text.startsWith("video.end ") || !mirror && text.startsWith("mirror.session.")) return false
        // The service closes the tracker before logging the terminal event. Do not widen
        // the whole time window for an unrelated player, discovery or polling event.
        if (terminal && id == session.id && event.timeMs >= session.startedAtMs) return true
        if (text.startsWith("airplay.failed reason=")) {
            return text.substringAfter("reason=") == session.lastError?.substringBefore(" http=") && event.timeMs >= session.startedAtMs
        }
        return event.timeMs >= session.startedAtMs && (session.endedAtMs == null || event.timeMs <= session.endedAtMs)
    }

    // Discovery and UI logs do not vote.
    private fun inferProtocol(s: DiagnosticSnapshot): DiagnosticProtocol? {
        val air = s.airPlay.lastOrNull {
            it.text.startsWith("video.play ") || it.text.startsWith("mirror.session.start ") ||
                it.text.startsWith("video.codec.error ") || it.text.startsWith("airplay.failed ")
        }
        val dlna = s.dlna.lastOrNull {
            it.text == "DLNA play" || it.text.startsWith("DLNA error ") ||
                it.text.startsWith("DLNA AVTransport ERROR_OCCURRED")
        }
        return when {
            dlna != null && (air == null || dlna.timeMs > air.timeMs) -> DiagnosticProtocol.DLNA
            air == null -> null
            air.text.startsWith("video.play ") -> DiagnosticProtocol.VIDEO
            air.text.startsWith("airplay.failed ") && "mirror" !in air.text -> DiagnosticProtocol.VIDEO
            else -> DiagnosticProtocol.MIRROR
        }
    }

    private fun historySummary(s: DiagnosticSnapshot): String? {
        val report = s.report?.takeIf { s.reportRelevant }
        return when {
            report?.code == "LC-JAVA-CRASH" -> "上次 Java 崩溃 · ${report.code} #${report.id}"
            report?.code == "LC-START-INTERRUPTED" -> "上次启动中断 · ${report.stage}"
            report != null && report.code != LAST_RUN -> "故障 ${report.code} · ${report.stage}"
            s.previousExit != null -> "上次进程异常 · ${s.previousExit}"
            report != null && interrupted(report.detail) -> "上次投屏未正常结束 · $LAST_RUN"
            else -> null
        }?.abbreviate(112)
    }

    private fun stageOf(line: String): String =
        nativeLine.matchEntire(line)?.groupValues?.get(3) ?: line.trim()

    /** Missing a destroy marker alone proves nothing. A later start supersedes a clean shutdown. */
    internal fun interrupted(trail: String): Boolean {
        var mirror: String? = null
        var video = false
        for (line in trail.lineSequence()) {
            val stage = stageOf(line)
            when (stage.substringBefore(' ')) {
                "server.init.begin", "server.destroy.done" -> { mirror = null; video = false }
                "mirror.listener.start" -> mirror = stage.substringAfter("runId=", "")
                "mirror.session.start", "video.first-frame", "video.first-display" -> if (mirror == null) mirror = ""
                "mirror.listener.end" -> if (mirror.isNullOrEmpty() || stage.substringAfter("runId=", "") == mirror) mirror = null
                "mirror.session.end", "mirror.disconnect" -> mirror = null
                "callback.video-play", "video.play" -> video = true
                "callback.video-play.failed", "request.stop", "video.end" -> video = false
                "request.teardown", "connection.destroy.done" -> { mirror = null; video = false }
            }
        }
        return mirror != null || video
    }

    private fun describe(session: DiagnosticSession): String {
        val clock = SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT)
        val start = clock.format(Date(session.startedAtMs))
        val end = session.endedAtMs?.let { clock.format(Date(it)) }
        val until = if (end == null) "至今" else if (end.take(5) == start.take(5)) end.drop(6) else end
        return "${session.protocol.label} · $start–$until"
    }

    private fun result(session: DiagnosticSession): String {
        val reason = session.endReason ?: return if (session.endedAtMs == null) "进行中" else "已结束"
        return when (reason) {
            "DLNA playback failed", "AirPlay player error" -> "播放失败"
            "decoder_failed" -> "解码失败"
            "mirror_frame_timeout" -> "镜像首帧超时"
            "screen_setup_timeout" -> "镜像连接超时"
            "SetAVTransportURI rejected" -> "媒体地址被拒绝"
            "AirPlay sender stop", "DLNA stopped by sender" -> "发送端停止"
            "AirPlay Video stopped (local)", "DLNA stopped (local)" -> "本机停止"
            "AirPlay Video stopped (player)", "DLNA stopped (player)" -> "播放结束"
            "user_leave" -> "用户退出"
            "receiver_shutdown" -> "接收服务已关闭"
            "replaced", "url_play", "dlna" -> "切换投屏"
            else -> when {
                "timeout" in reason || "timed out" in reason -> "超时 · $reason"
                isError(reason) || reason == session.lastError -> "失败 · $reason"
                else -> "已结束 · $reason"
            }.abbreviate(90)
        }
    }

    private fun summary(
        s: DiagnosticSnapshot,
        primary: DiagnosticProtocol?,
        latest: DiagnosticSession?,
        failure: String?,
        dlnaMessage: String?,
        history: String?,
    ): String {
        val detail = listOfNotNull(latest?.lastError, failure).joinToString(" ")
        val http = status.find(detail)?.groupValues?.get(1)
        val error = buildList {
            if (http != null) add("HTTP $http")
            when {
                !dlnaMessage.isNullOrBlank() -> add(dlnaMessage)
                http != null -> Unit // ExoPlayer exception names stay on the timeline.
                "decoder_failed" in detail || "video.codec.error" in detail -> {
                    add("解码器报错")
                    failureCode.find(detail)?.let { add(it.value) }
                }
                detail.isNotBlank() -> add(failureCode.find(detail)?.value ?: latest?.lastError ?: detail)
            }
        }.joinToString(" · ")
        return listOf(
            s.device.abbreviate(96),
            s.settings.abbreviate(96),
            "最近投屏 " + (latest?.let(::describe) ?: primary?.label ?: "未记录"),
            "结果 " + (latest?.let(::result) ?: if (failure != null) "记录到异常" else "暂无会话结果"),
            "关键异常 " + listOfNotNull(error.takeIf { it.isNotEmpty() }?.abbreviate(100), history)
                .joinToString(" · ").ifEmpty { "未记录" },
        ).joinToString("\n")
    }

    private fun isError(text: String) =
        status.containsMatchIn(text) || fault.containsMatchIn(text) ||
            (audioErrors.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L) > 0L

    private fun noise(text: String): String? = when {
        text == "request.playback-info" -> "playback-info"
        text == "request.feedback" -> "feedback"
        text.startsWith("request.other.") || text == "request.other" -> "request.other"
        text.startsWith("SSDP search from ") -> "SSDP search"
        text.startsWith("audio ") && audioErrors.find(text)?.groupValues?.get(1) == "0" -> "audio"
        else -> null
    }

    // P0 faults, P1 session boundaries and recovery, P2 state, P3 folded polling, P4 context.
    private data class Row(val priority: Int, val text: String)
    private val timing = Regex("""\b(create|config|start)Ms=(\d+)""")
    private val milestones = Regex("""^(?:DLNA (?:play|stop|AVTransport)|video\.(?:play|end|first|codec\.name)|mirror\.(?:session|listener|gate))|fallback|recovery""")

    private fun timeline(events: List<DiagnosticEvent>): List<Row> = buildList {
        val clock = SimpleDateFormat("HH:mm:ss", Locale.ROOT)
        var previousMode = emptyMap<String, String>()
        val counts = linkedMapOf<String, Int>()
        var since = ""
        fun flush() {
            if (counts.isEmpty()) return
            val folded = counts.entries.joinToString(" · ") { (key, count) ->
                "$key x$count" + if (key == "audio") " errors=0" else ""
            }
            add(Row(3, "$since $folded"))
            counts.clear()
        }

        for (event in events) {
            val text = event.text
            val failure = isError(text)
            val heartbeat = if (failure) null else noise(text)
            val time = clock.format(Date(event.timeMs))
            if (heartbeat != null) {
                if (counts.isEmpty()) since = time
                counts[heartbeat] = (counts[heartbeat] ?: 0) + 1
                continue
            }
            flush()
            val mode = text.startsWith("player.mode ")
            val message = when {
                mode -> {
                    val fields = field.findAll(text.replace("reason=mode=", "mode="))
                        .associate { it.groupValues[1] to it.groupValues[2] }
                    if (fields == previousMode && !failure) continue
                    val compact = compactMode(fields, previousMode)
                    previousMode = fields
                    compact
                }
                text.startsWith("video.codec.name ") -> text.replace(" sw=false", "")
                    .replace(timing) { "${it.groupValues[1]}=${it.groupValues[2]}ms" }
                else -> text
            }
            val priority = when {
                failure -> 0
                milestones.containsMatchIn(text) -> 1
                mode || text.startsWith("video.") || text.startsWith("mirror.") || text.startsWith("DLNA ") -> 2
                else -> 4
            }
            add(Row(priority, "$time " + message.abbreviate(if (failure) 250 else 165)))
        }
        flush()
    }

    private fun compactMode(fields: Map<String, String>, previous: Map<String, String>): String =
        fields.entries.mapNotNull { (field, value) ->
            val key = if (field == "source") "src" else field
            when {
                field == "selected" && value == fields["mode"] -> null
                field == "video" && value == "true" && fields["mode"] == "VIDEO" -> null
                value == "true" -> key
                value in listOf("false", "0", "NONE") && (field !in previous || previous[field] == value) -> null
                else -> "$key=$value"
            }
        }.joinToString(" ").ifBlank { "player.mode" }

    /** Allocate whole lines by importance, newest first within each tier, then restore chronology. */
    private fun fit(header: String, rows: List<Row>): String {
        val keep = BooleanArray(rows.size)
        var used = header.length + 1
        for (priority in 0..4) {
            val limit = if (priority <= 1) LIMIT else TARGET
            for (i in rows.indices.reversed()) {
                val row = rows[i]
                if (row.priority != priority || used + 1 + row.text.length > limit) continue
                keep[i] = true
                used += 1 + row.text.length
            }
        }
        return buildString {
            append(header)
            if (keep.any { it }) append('\n')
            rows.forEachIndexed { i, row -> if (keep[i]) append('\n').append(row.text) }
        }
    }

    private fun String.abbreviate(limit: Int): String {
        if (length <= limit) return this
        val tail = limit / 3
        val end = (limit - tail - 1).let { if (this[it].isLowSurrogate()) it - 1 else it }
        val start = (length - tail).let { if (this[it].isLowSurrogate()) it + 1 else it }
        return substring(0, end) + "…" + substring(start)
    }
}
