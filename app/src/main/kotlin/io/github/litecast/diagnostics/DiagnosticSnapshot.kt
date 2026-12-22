/* SPDX-License-Identifier: GPL-3.0-only */
package io.github.litecast.diagnostics

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Keep the date for cross-midnight comparisons, even though the TV only displays local time. */
internal data class DiagnosticEvent(val timeMs: Long, val text: String) {
    val line: String get() = "${clock.get()!!.format(Date(timeMs))} $text"

    private companion object {
        val clock = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue() = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
        }
    }
}

internal data class DiagnosticExport(val compactText: String, val fullText: String, val capturedAtMs: Long)

/** One capture per QR dialog. Never pass raw events or Android objects to the web server. */
internal class DiagnosticSnapshot(
    val capturedAtMs: Long,
    device: String,
    settings: String,
    airPlay: List<DiagnosticEvent> = emptyList(),
    dlna: List<DiagnosticEvent> = emptyList(),
    native: String = "",
    sessions: List<DiagnosticSession> = emptyList(),
    report: DiagnosticReport? = null,
    val previousExit: PreviousExit? = null,
    val reportRelevant: Boolean = true,
) {
    enum class PreviousExit { CRASH, NATIVE_CRASH, ANR }

    val device = DiagnosticReport.event(device)
    val settings = DiagnosticReport.event(settings)
    val sessions = sessions.map {
        it.copy(
            endReason = it.endReason?.let(DiagnosticReport::event),
            lastError = it.lastError?.let(DiagnosticReport::event),
        )
    }
    val report = report?.copy(
        id = DiagnosticReport.event(report.id),
        code = DiagnosticReport.event(report.code),
        stage = DiagnosticReport.event(report.stage),
        device = DiagnosticReport.redactLines(report.device),
        detail = DiagnosticReport.redactLines(report.detail),
    )
    val native = DiagnosticReport.redactLines(native)
    val airPlay: List<DiagnosticEvent>
    val dlna: List<DiagnosticEvent>

    init {
        // The shared player logs both protocols through appendAirPlay, even after switching owners.
        val dlnaSeq = sessions.filter { it.protocol == DiagnosticProtocol.DLNA }.map { it.id }
        val (shared, other) = airPlay.map { it.sanitized() }.partition {
            val message = it.text
            when {
                message.startsWith("player.mode ") -> "source=DLNA" in message
                message.startsWith("video.end ") ->
                    "reason=DLNA" in message || seq.find(message)?.groupValues?.get(1)?.toLongOrNull() in dlnaSeq
                else -> false
            }
        }
        this.airPlay = other
        this.dlna = (dlna.map { it.sanitized() } + shared).sortedBy { it.timeMs }
    }

    private fun DiagnosticEvent.sanitized() = copy(text = DiagnosticReport.event(text))

    private companion object {
        val seq = Regex("""\bseq=(\d+)\b""")
    }
}
