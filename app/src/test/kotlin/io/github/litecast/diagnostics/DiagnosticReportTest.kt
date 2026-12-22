/* SPDX-License-Identifier: GPL-3.0-only */
package io.github.litecast.diagnostics

import org.junit.Assert.*
import org.junit.Test

class DiagnosticReportTest {
    @Test fun senderMetadataIsRemovedWithinOneEventOnly() {
        val secret = "DLNA SetAVTransportURI CurrentURIMetaData=<DIDL-Lite>\n" +
            "<item>hidden song</item>\n12:34:56 DLNA forged event\n</DIDL-Lite>"
        val events = listOf(secret, "DLNA title=秘密\nartist=私密歌手", "DLNA error http=403")
        assertEquals(
            listOf("DLNA SetAVTransportURI CurrentURIMetaData=[metadata]", "DLNA title=[metadata]", "DLNA error http=403"),
            events.map(DiagnosticReport::event),
        )
    }

    @Test fun longHistoricalTimelineKeepsRoutesAndFinalFailureAfterMetadata() {
        val route = "1730000000.001 tid=123 request.other.custom-route\n"
        val tail = "20:10:31.123 video.codec.error stage=decode firstFrame=false sw=false http=403"
        val text = DiagnosticReport.redactLines(
            route.repeat(700) +
                "20:10:30 DLNA SetAVTransportURI CurrentURIMetaData=<DIDL-Lite>\n" +
                "<item>hidden title</item>\n<item>hidden artist</item>\n</DIDL-Lite>\n" +
                "20:10:30 DLNA title=hidden title artist=hidden artist\n" + tail
        )
        assertTrue(text.length > 30_000)
        assertTrue(text.startsWith(route.repeat(700)))
        assertTrue(text.endsWith(tail))
        assertFalse("hidden" in text)
        assertTrue("CurrentURIMetaData=[metadata]" in text)
        assertEquals(text, DiagnosticReport.redactLines(text))
    }

    @Test fun networkAndCredentialRedactionPreservesTimingAndCodecFields() {
        val visible = "12:34:56.123 video.codec.name codec=H.264 (OMX.MTK.VIDEO.DECODER.AVC) " +
            "try=0 createMs=22 configMs=35 startMs=18 sw=false http=403"
        val privateLines = listOf(
            "DLNA: received media from media.example.net (video/mp4)",
            "mdns.register.ok type=_airplay._tcp name=family room TV port=7000",
            "host=private.local",
            "sender=[fe80::1234%wlan0]:8080",
            "sender=2001:db8:0000:0000:0000:ff00:0042:8329",
            "sender=::ffff:192.168.20.1",
            "sender=ab-cd-ef-01-23-45",
            "deviceId=rawidentifier",
            "ssid=reserved network",
            "accessToken=abcdef",
            "refresh_token: abcdef",
            "Bearer abcdef",
            "DLNA cover failed HTTP=403 URL=https://media.example.net/video?token=abcdef",
        )
        val text = DiagnosticReport.redactLines((privateLines + visible).joinToString("\n"))
        for (secret in listOf("media.example", "private.local", "fe80", "wlan0", "db8", "8329", "ffff", "168.20",
            "ab-cd", "rawidentifier", "reserved network", "abcdef", "family room")) {
            assertFalse("Leaked $secret", secret in text)
        }
        assertTrue("DLNA cover failed HTTP=403 URL=[URL]" in text)
        assertTrue(text.endsWith(visible))
    }

    @Test fun reportKeepsMissingSymbolButRemovesPrivatePayloads() {
        val error = UnsatisfiedLinkError("cannot locate EVP_CIPHER_CTX_reset in libairplay_native.so\n" +
            "https://media.example/video?token=secret\nCookie: session=private\n192.168.1.55 aa:bb:cc:dd:ee:ff")
        val text = DiagnosticReport.describe(error)
        assertTrue(text.contains("EVP_CIPHER_CTX_reset"))
        assertTrue(text.contains("UnsatisfiedLinkError"))
        for (privateText in listOf("media.example", "secret", "session=private", "192.168.1.55", "aa:bb:cc:dd:ee:ff")) {
            assertFalse(text.contains(privateText))
        }
    }

    @Test fun nestedCauseSurvivesAndMessagesAreBounded() {
        val root = UnsatisfiedLinkError("EVP_CIPHER_CTX_reset")
        val wrapped = RuntimeException("x".repeat(50_000), root)
        val text = DiagnosticReport.describe(wrapped)
        assertTrue(text.contains("Caused by: java.lang.UnsatisfiedLinkError"))
        assertTrue(text.contains("EVP_CIPHER_CTX_reset"))
        assertTrue(text.length <= 16_000)
    }
}
