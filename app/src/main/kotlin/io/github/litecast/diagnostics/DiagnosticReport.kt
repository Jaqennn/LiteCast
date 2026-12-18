/* SPDX-License-Identifier: GPL-3.0-only */
package io.github.litecast.diagnostics

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Deliberately contains no URLs, device identifiers, cast titles, credentials or network log. */
data class DiagnosticReport(
    val id: String,
    val time: Long,
    val code: String,
    val stage: String,
    val device: String,
    val detail: String,
    val recoveryRequired: Boolean = false,
) {
    fun text(): String = "LiteCast $code / $id\n" +
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.ROOT).format(Date(time)) +
        "\n$device\nStage: $stage\n\n$detail"

    companion object {
        private const val LIMIT = 16_000
        // Both crash messages and live feedback may contain signed URLs or pairing data.
        private val url = Regex("""(?i)\b(?:https?|rtsps?|file|content|airplay|mlhls)://[^\s<>"]+""")
        private val credential = Regex(
            """(?i)\b(?:authorization|cookie|password|(?:access[_-]?)?token|secret|pin|(?:api[_-]?|private[_-]?|aes)?key|ekey|eiv|pk|signature)["']?\s*[:=][^\r\n]*"""
        )
        private val ip = Regex("""\b(?:[0-9]{1,3}\.){3}[0-9]{1,3}\b""")
        private val mac = Regex("""(?i)\b(?:[0-9a-f]{2}:){5}[0-9a-f]{2}\b""")
        private val senderData = Regex("""(?is)\b(?:CurrentURIMetaData|DLNA title)=(.+)""")

        fun redact(value: String): String = value.take(64_000)
            .replace(url, "[URL]")
            .replace(credential, "[private data]")
            .replace(ip, "[IP]")
            .replace(mac, "[MAC]")
            .take(LIMIT)

        internal fun event(value: String): String = redact(
            value.replace(senderData) { it.value.substringBefore('=') + "=[metadata]" }
        )

        /** Bound recursion and output even for malformed/cyclic exception chains. */
        fun describe(error: Throwable): String {
            val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
            val text = StringBuilder()
            var cause: Throwable? = error
            while (cause != null && seen.size < 8 && seen.add(cause)) {
                if (text.isNotEmpty()) text.append("Caused by: ")
                text.append(cause.javaClass.name).append(": ").append(cause.message.orEmpty().take(2000)).append('\n')
                cause.stackTrace.take(35).forEach { text.append("  at ").append(it).append('\n') }
                cause = cause.cause
            }
            return redact(text.toString())
        }
    }
}
