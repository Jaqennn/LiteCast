package io.github.litecast.dlna

import org.xml.sax.SAXException

internal data class DlnaTrackMetadata(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val albumArtUri: String = "",
) {
    companion object {
        private val fieldNames = setOf("title", "creator", "artist", "album", "albumArtURI")

        // Read text up to the next tag or EOF, so a missing end tag does not swallow later fields.
        private val recoveryField = Regex(
            """<(?:[\w.-]+:)?(${fieldNames.joinToString("|")})(?:\s[^<>]*)?(?<!/)>\s*(?:<!\[CDATA\[(.*?)]]>|([^<]*))""",
            RegexOption.DOT_MATCHES_ALL,
        )

        fun read(xml: String, log: (String) -> Unit): DlnaTrackMetadata {
            if (xml.isBlank()) return DlnaTrackMetadata()
            val fields = mutableMapOf<String, String>()
            fun record(name: String, text: String) {
                if (name !in fields && text.isNotBlank()) fields[name] = text.trim()
            }
            try {
                // QQ Music sends qq:songID without declaring qq. Only the DIDL element names matter here.
                val nodes = Xml.parse(xml, false).getElementsByTagName("*")
                for (i in 0 until nodes.length) {
                    val node = nodes.item(i)
                    val name = node.nodeName.substringAfterLast(':')
                    if (name in fieldNames) record(name, node.textContent.orEmpty())
                }
            } catch (e: Exception) {
                log("DLNA DIDL XML failed: $e")
                // Recover syntax errors only. Documents rejected by the DTD or nesting guards stay rejected.
                if (e !is SAXException) return DlnaTrackMetadata()
                for (match in recoveryField.findAll(xml)) {
                    val text = match.groups[2]?.value ?: unescapeText(match.groupValues[3])
                    record(match.groupValues[1], text)
                }
            }
            // Some senders double-escape URL separators or leave &amp; inside CDATA.
            return DlnaTrackMetadata(
                fields["title"].orEmpty(), fields["artist"] ?: fields["creator"].orEmpty(),
                fields["album"].orEmpty(), fields["albumArtURI"].orEmpty().replace("&amp;", "&"),
            )
        }

        private fun unescapeText(text: String): String = text
            .replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&apos;", "'")
            .replace("&amp;", "&")
    }
}
