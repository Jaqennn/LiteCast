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
            """(?i)\b(?:authorization|cookie|password|(?:(?:access|refresh|auth|id)[_-]?)?token|secret|pin|""" +
                """(?:(?:api|private|aes)[_-]?)?key|ekey|eiv|pk|signature|device[_-]?id|ssid|receiver[_-]?name)["']?[ \t]*[:=][^\r\n]*"""
        )
        private val bearer = Regex("""(?i)\bBearer[ \t]+[^\s,;]+""")
        // Recheck old reports from before AvTransport stopped logging the media host.
        private val host = Regex("""(?i)(\bDLNA: received media from[ \t]+|\bhost(?:name)?=)[^\s]+""")
        private val mdnsName = Regex("""(?i)(\bmdns\.register\.\w+\b[^\r\n]*?\bname=)[^\r\n]*""")
        private val ip = Regex("""\b(?:[0-9]{1,3}\.){3}[0-9]{1,3}\b""")
        // Require a compressed address or at least six colons to spare timestamps and MACs.
        private val ipv6 = Regex("""(?i)(?<![a-z0-9:])(?=[a-f0-9:]{0,40}::|(?:[a-f0-9]{1,4}:){6})[a-f0-9:.]{2,45}(?:%[a-z0-9_.-]+)?""")
        private val mac = Regex("""(?i)\b(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}\b""")
        private val senderData = Regex("""(?i)\b(?:CurrentURIMetaData|AVTransportURIMetaData|CurrentTrackMetaData|DLNA title)[ \t]*[:=]""")

        private fun sanitize(value: String): String = value
            .replace(url, "[URL]")
            .replace(credential, "[private data]")
            .replace(bearer, "[private data]")
            .replace(host, "$1[host]")
            .replace(mdnsName, "$1[private data]")
            .replace(ipv6, "[IP]")
            .replace(ip, "[IP]")
            .replace(mac, "[MAC]")

        fun redact(value: String): String = sanitize(value.take(64_000)).take(LIMIT)

        /** One sender event may contain newlines, even strings that resemble another log entry. */
        internal fun event(value: String): String {
            val marker = senderData.find(value) ?: return redact(value)
            return redact(value.take(marker.range.last + 1) + "[metadata]")
        }

        private val logStart = Regex("""^(?:\d{2}:\d{2}:\d{2}(?:\.\d+)?|\d+\.\d+|\s*at|Caused by:)\s""")
        private val xmlRoot = Regex("""(?i)<(DIDL(?:-Lite)?|item)\b""")

        /** Historical text and native traces contain separate records, with no aggregate LIMIT. */
        internal fun redactLines(value: String): String {
            var closingTag: String? = null
            return value.lineSequence().mapNotNull { line ->
                val end = closingTag
                if (end != null && !logStart.containsMatchIn(line)) {
                    if (line.contains(end, ignoreCase = true)) closingTag = null
                    return@mapNotNull null
                }
                closingTag = null
                val marker = senderData.find(line) ?: return@mapNotNull sanitize(line)
                val payload = line.substring(marker.range.last + 1).trimStart()
                val root = if (payload.isEmpty()) "DIDL-Lite" else xmlRoot.find(payload)?.groupValues?.get(1)
                if (root != null && !payload.contains("</$root>", ignoreCase = true)) closingTag = "</$root>"
                sanitize(line.take(marker.range.last + 1) + "[metadata]")
            }.joinToString("\n")
        }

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
