package io.github.litecast.dlna

internal data class DlnaTrackMetadata(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val albumArtUri: String = "",
) {
    companion object {
        fun read(xml: String, log: (String) -> Unit): DlnaTrackMetadata {
            if (xml.isBlank()) return DlnaTrackMetadata()
            return try {
                val doc = Xml.parse(xml)
                fun tag(name: String): String {
                    val nodes = doc.getElementsByTagNameNS("*", name)
                    for (i in 0 until nodes.length) {
                        val value = nodes.item(i).textContent.orEmpty().trim()
                        if (value.isNotEmpty()) return value
                    }
                    return ""
                }
                // DOM decodes normal XML entities. Some senders put an XML-escaped URL inside CDATA
                // or escape the query separator twice. Leave percent-encoded query values intact.
                val art = tag("albumArtURI").replace("&amp;", "&")
                val title = doc.getElementsByTagNameNS("*", "title").item(0)?.textContent.orEmpty().trim()
                DlnaTrackMetadata(title, tag("artist").ifBlank { tag("creator") }, tag("album"), art)
            } catch (e: Exception) {
                log("DLNA DIDL XML failed: $e")
                DlnaTrackMetadata()
            }
        }
    }
}
