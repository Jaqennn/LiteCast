package io.github.litecast.dlna

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DlnaTrackMetadataTest {
    @Test
    fun qqMusicItemWithUndeclaredPrivatePrefixesUsesTheXmlParser() {
        val xml = """
            <DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"
                xmlns:dc="http://purl.org/dc/elements/1.1/"
                xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"
                xmlns:r="urn:schemas-rinconnetworks-com:metadata-1-0/">
              <item id="12345" parentID="0" restricted="1">
                <dc:title>晚风 &amp; 海</dc:title>
                <dc:creator>词曲作者</dc:creator>
                <upnp:artist role="Performer">歌手</upnp:artist>
                <upnp:album>夜航</upnp:album>
                <upnp:class>object.item.audioItem.musicTrack</upnp:class>
                <res protocolInfo="http-get:*:audio/mpeg:*">https://music.example/song.mp3</res>
                <qq:songID>12345</qq:songID>
                <upnp:albumArtURI dlna:profileID="JPEG_TN">https://music.example/cover?id=12&amp;size=600</upnp:albumArtURI>
              </item>
            </DIDL-Lite>
        """.trimIndent()

        val tags = DlnaTrackMetadata.read(xml) { fail(it) }
        assertEquals(DlnaTrackMetadata("晚风 & 海", "歌手", "夜航", "https://music.example/cover?id=12&size=600"), tags)
    }

    @Test
    fun malformedItemRecoversTextAndDecodesEntitiesOnce() {
        val xml = """
            <item>
              <dc:title>R&B &lt;Live&gt;</dc:title>
              <dc:creator>O&apos;Neil &amp; Co.</dc:creator>
              <upnp:album>&quot;A&quot; &amp;lt;B
              <upnp:albumArtURI dlna:profileID="JPEG_TN">https://music.example/art?a=1&b=2&amp;c=3
        """.trimIndent()
        val logs = mutableListOf<String>()

        assertEquals(
            DlnaTrackMetadata("R&B <Live>", "O'Neil & Co.", "\"A\" &lt;B", "https://music.example/art?a=1&b=2&c=3"),
            DlnaTrackMetadata.read(xml) { logs += it },
        )
        assertTrue(logs.any { it.contains("DIDL XML failed") })
    }

    @Test
    fun recoveryRespectsTheXmlParsersDocumentRestrictions() {
        val xml = "<!DOCTYPE item><item><title>Ignored</title></item>"
        assertEquals(DlnaTrackMetadata(), DlnaTrackMetadata.read(xml) {})
    }
}
