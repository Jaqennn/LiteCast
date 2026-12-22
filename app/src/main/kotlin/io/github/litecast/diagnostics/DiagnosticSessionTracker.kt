/* SPDX-License-Identifier: GPL-3.0-only */
package io.github.litecast.diagnostics

import java.util.concurrent.atomic.AtomicReference

internal enum class DiagnosticProtocol(val label: String) {
    MIRROR("AirPlay 镜像"), VIDEO("AirPlay 视频"), DLNA("DLNA"),
}

internal data class DiagnosticSession(
    val protocol: DiagnosticProtocol,
    val id: Long, // Mirror sid or the shared video sequence (including DLNA).
    val startedAtMs: Long,
    val endedAtMs: Long? = null,
    val endReason: String? = null,
    val lastError: String? = null,
)

/**
 * Observe only accepted casts. The service owns playback and checks sender generations.
 * Insertion order, not the wall clock or the most recent log line, determines recency.
 * Reasons are internal stage/error codes, never sender payloads.
 */
internal class DiagnosticSessionTracker(private val clock: () -> Long = System::currentTimeMillis) {
    private val recent = AtomicReference(emptyList<DiagnosticSession>())

    fun snapshot(): List<DiagnosticSession> = recent.get().toList()

    fun start(protocol: DiagnosticProtocol, id: Long) = update { history, now ->
        val current = history.firstOrNull()
        if (current?.protocol == protocol && current.id == id && current.endedAtMs == null) return@update null
        // A replacement (e.g. DLNA takeover) need not emit a separate stop for the old owner.
        listOf(DiagnosticSession(protocol, id, now)) + history.take(3).map {
            if (it.endedAtMs == null) it.copy(endedAtMs = now, endReason = "replaced") else it
        }
    }

    fun failedAttempt(protocol: DiagnosticProtocol, id: Long, reason: String) = update { history, now ->
        // A failed listener setup has no playback start and must never displace a live cast.
        if (history.firstOrNull()?.let { it.endedAtMs == null } == true) return@update null
        listOf(DiagnosticSession(protocol, id, now, now, reason, reason)) + history.take(3)
    }

    fun error(protocol: DiagnosticProtocol, id: Long, reason: String, httpStatus: Int = 0) =
        updateCurrent(protocol, id) { current, _ ->
            current.copy(lastError = if (httpStatus > 0) "$reason http=$httpStatus" else reason)
        }

    fun end(protocol: DiagnosticProtocol, id: Long, reason: String) = updateCurrent(protocol, id) { current, now ->
        // The shared player emits AirPlay-labelled stops even when a DLNA load owns it.
        val label = if (protocol == DiagnosticProtocol.DLNA) reason.replace("AirPlay Video stopped", "DLNA stopped") else reason
        current.copy(endedAtMs = now, endReason = label)
    }

    fun shutdown() = update { history, now ->
        val active = history.firstOrNull()?.takeIf { it.endedAtMs == null } ?: return@update null
        listOf(active.copy(endedAtMs = now, endReason = "receiver_shutdown")) + history.drop(1)
    }

    private inline fun updateCurrent(
        protocol: DiagnosticProtocol,
        id: Long,
        change: (DiagnosticSession, Long) -> DiagnosticSession,
    ) = update { history, now ->
        val active = history.firstOrNull() ?: return@update null
        if (active.protocol != protocol || active.id != id || active.endedAtMs != null) return@update null
        listOf(change(active, now)) + history.drop(1)
    }

    private inline fun update(change: (List<DiagnosticSession>, Long) -> List<DiagnosticSession>?) {
        // No I/O, locks or calls back into playback. A failed observation must not affect a cast.
        runCatching {
            while (true) {
                val before = recent.get()
                val after = change(before, clock()) ?: return
                if (recent.compareAndSet(before, after)) return
            }
        }
    }
}
