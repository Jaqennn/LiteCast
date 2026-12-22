/* SPDX-License-Identifier: GPL-3.0-only */
package io.github.litecast.diagnostics

import io.github.litecast.diagnostics.DiagnosticProtocol.DLNA
import io.github.litecast.diagnostics.DiagnosticProtocol.MIRROR
import io.github.litecast.diagnostics.DiagnosticProtocol.VIDEO
import java.text.SimpleDateFormat
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticFormatterTest {
    private val start = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).parse("2026-12-22 20:09:10")!!.time
    private val mode = "player.mode selected=VIDEO reason=mode=VIDEO phase=NONE connections=0 sid=0 " +
        "mirror=false gate=false video=true source=DLNA seq=7 playId=0 ready=true audio=false " +
        "title=false duration=false hasPin=false resumed=true focused=true mirrorSurface=false error=false"

    private fun event(offset: Int, text: String) = DiagnosticEvent(start + offset, text)
    private fun previous(text: String) =
        DiagnosticReport("abcd1234", start - 10000, "LC-AIRPLAY-LAST-RUN", "AirPlay previous process", "TV", text)

    private fun export(
        air: List<DiagnosticEvent> = emptyList(),
        dlna: List<DiagnosticEvent> = emptyList(),
        native: String = "",
        sessions: List<DiagnosticSession> = emptyList(),
        report: DiagnosticReport? = null,
        exit: DiagnosticSnapshot.PreviousExit? = null,
        fresh: Boolean = true,
    ) = DiagnosticFormatter.export(
        DiagnosticSnapshot(
            start + 10000, "索尼（Sony） BRAVIA VH1 · Android 9 · 轻投 0.3.6", "镜像设置 1920x1080 / 60 fps 上限 / H.265 自动 · Wi-Fi",
            air, dlna, native, sessions, report, exit, fresh,
        )
    )

    @Test fun thirtyKiBOfMixedTrafficPreservesTheLastDlnaFailure() {
        val trace = (1..214).joinToString("\n") {
            "${start / 1000 - 240 + it}.012 tid=3579 request." +
                if (it % 2 == 0) "playback-info" else "other.custom-route"
        }
        val old = previous("$trace\n1700000000.001 tid=2 server.destroy.done\n1700000000.002 tid=2 audio.focus.abandon")
        val shared = List(24) { event(-60000 + it, mode.replace("seq=7", "seq=6")) } +
            event(35, mode) + event(6000, "video.end seq=7 playId=0 reason=DLNA playback failed") +
            event(7000, "video.end seq=4 reason=AirPlay sender stop")
        val traffic = List(60) { event(-60000 + it, "SSDP search from 192.168.1.8") } +
            event(0, "DLNA play") + event(15, "exo.init play=10") +
            List(14) { event(100 + it * 50, "SSDP search from 192.168.1.7") } +
            event(1100, "DLNA AVTransport ERROR_OCCURRED: 播放链接已失效") +
            event(1101, "DLNA error code=2004 name=ERROR_CODE_IO_BAD_HTTP_STATUS cause=InvalidResponseCodeException http=403") +
            event(8000, "SSDP search from 192.168.1.9")
        val history = listOf(
            DiagnosticSession(DLNA, 7, start, start + 6000, "DLNA playback failed", "ERROR_CODE_IO_BAD_HTTP_STATUS http=403"),
            DiagnosticSession(VIDEO, 5, start - 94000, start - 91000, "AirPlay sender stop"),
            DiagnosticSession(MIRROR, 3, start - 96000, start - 95000, "older"),
        )
        val (short, full) = export(shared, traffic, trace, history, old)
        val bytes = full.toByteArray().size
        println("Fixture bytes=$bytes compact=${short.length}\n$short")
        assertTrue("fixture: $bytes", bytes in 29_000..32_000)
        assertTrue(short.length <= 1000)
        val header = short.substringBefore("\n\n")
        assertEquals(5, header.lines().size)
        assertTrue("结果 播放失败" in header && "HTTP 403 · 播放链接已失效" in header)
        assertFalse("InvalidResponseCodeException" in header)
        for (part in listOf("最近投屏 DLNA", "HTTP 403", "SSDP search x14", "mode=VIDEO src=DLNA seq=7 ready resumed focused",
            "DLNA error code=2004", "http=403", "video.end seq=7", "上次 AirPlay 视频")) assertTrue(part, part in short)
        for (noise in listOf("192.168", "seq=4", "seq=6", "older", "=false", "phase=NONE", "previous process", "LAST-RUN")) {
            assertFalse(noise, noise in short)
        }
        assertTrue(full.indexOf("DLNA 运行日志") in 1 until full.indexOf("AirPlay 诊断事件"))
        assertTrue(full.indexOf("request.other.custom-route") in 1 until full.indexOf("LC-AIRPLAY-LAST-RUN"))
        assertTrue(full.endsWith("audio.focus.abandon"))
        assertFalse("192.168" in full)
    }

    @Test fun priorityBudgetProtectsTailFaultEvenWithHundredsOfLongRecords() {
        val flood = List(120) { event(it, "video.codec.error try=$it " + "📺".repeat(200)) } +
            event(150, "video.codec.error " + "x".repeat(400) + " timeout 0x80001000") +
            List(120) { event(200 + it, "mirror.gate.open sid=1") }
        val (short, full) = export(air = flood, sessions = listOf(DiagnosticSession(MIRROR, 1, start)))
        assertTrue(short.length <= 1200)
        assertTrue("timeout 0x80001000" in short.substringAfter("\n\n"))
        assertFalse("try=0 " in short)
        assertEquals(short, short.toByteArray().toString(Charsets.UTF_8))
        assertTrue(full.length > 16000)
        assertTrue(full.endsWith("mirror.gate.open sid=1"))
    }

    @Test fun modeAndHeartbeatFoldingPreserveChangesAndFailures() {
        val air = listOf(event(0, mode), event(1, mode), event(2, mode.replace("ready=true", "ready=false")))
        val dlna = export(air = air, sessions = listOf(DiagnosticSession(DLNA, 7, start)))
        assertTrue("ready=false" in dlna.compactText)
        assertEquals(2, dlna.compactText.lines().count { "mode=VIDEO" in it })
        assertTrue("关键异常 未记录" in dlna.compactText)
        val trace = buildList {
            repeat(14) { add("1700000000.010 tid=3 request.playback-info") }
            repeat(5) { add("1700000000.011 tid=3 request.feedback") }
            repeat(12) { add("1700000000.012 audio ct=1 queue_ms=12 errors=0 packets=250") }
            add("1700000000.013 audio ct=1 queue_ms=33 errors=2 packets=10")
            add("1700000000.014 tid=3 request.feedback HTTP=503")
            add("1700000000.015 tid=3 request.other.discovery")
        }.joinToString("\n")
        val codec = "video.codec.name codec=H.264 (OMX.MTK.VIDEO.DECODER.AVC) size=498x1080 " +
            "sw=false try=0 createMs=22 configMs=35 startMs=18 sid=1"
        val (short, full) = export(listOf(event(50, codec)), native = trace)
        for (part in listOf("playback-info x14", "feedback x5", "audio x12 errors=0", "errors=2 packets=10",
            "request.feedback HTTP=503", "try=0 create=22ms config=35ms start=18ms")) assertTrue(part, part in short)
        assertTrue("request.other.discovery" in full)
        assertTrue(codec in full)
    }

    @Test fun normalPreviousProcessIsFullOnlyAndCrashSignalsSurvive() {
        val open = "1700000000.001 tid=1 mirror.listener.start runId=5\n1700000000.002 tid=1 mirror.session.start"
        val closed = "$open\n1700000000.003 tid=1 server.destroy.done\n1700000000.004 tid=1 audio.focus.abandon"
        for (text in listOf(closed, "request.info", "$open\nmirror.listener.end runId=5", "callback.video-play\nrequest.stop")) {
            val (short, full) = export(report = previous(text))
            assertFalse("LC-AIRPLAY-LAST-RUN" in short)
            assertTrue(full.endsWith(text))
        }
        assertTrue("上次投屏未正常结束" in export(report = previous(open)).compactText)
        assertFalse("上次投屏未正常结束" in export(report = previous(open), fresh = false).compactText)
        assertTrue(DiagnosticFormatter.interrupted("$closed\ncallback.video-play"))
        assertTrue(DiagnosticFormatter.interrupted("1700000000.000 tid=31 video.first-frame"))
        assertFalse(DiagnosticFormatter.interrupted("video.first-display\nmirror.disconnect"))
        assertTrue(DiagnosticFormatter.interrupted("$open\nmirror.listener.end runId=3"))
        for (exit in DiagnosticSnapshot.PreviousExit.entries) {
            assertTrue(exit.name in export(report = previous(closed), exit = exit).compactText)
        }
        val crash = previous("IllegalStateException: crash\n at Main.run").copy(code = "LC-JAVA-CRASH")
        assertTrue("IllegalStateException" in export(report = crash).compactText)
        val handled = export(report = crash, fresh = false)
        assertFalse("IllegalStateException" in handled.compactText)
        assertTrue("IllegalStateException" in handled.fullText)
        val startup = crash.copy(code = "LC-START-INTERRUPTED", stage = "receiver")
        assertTrue("上次启动中断" in export(report = startup).compactText)
    }

    @Test fun eachTrackRedactsSingleEventsWithoutLosingTheNextLineOrTheEnd() {
        val events = mutableListOf(event(0, "DLNA play"), event(1, "DLNA title=hidden\nartist=private"),
            event(2, "DLNA SetAVTransportURI CurrentURIMetaData=<item>hidden</item>"),
            event(3, "DLNA: received media from confidential.local (video/mp4)"))
        events += List(80) { event(it + 4, "exo.state " + "x".repeat(215)) }
        events += event(100, "DLNA cover failed HTTP=403 URL=https://private.example/art?token=secret")
        val snapshot = DiagnosticSnapshot(start, "TV", "Wi-Fi", dlna = events)
        events.clear()
        val (short, full) = DiagnosticFormatter.export(snapshot)
        for (text in listOf(short, full)) {
            for (secret in listOf("hidden", "private", "confidential", "secret")) assertFalse(secret in text)
            assertTrue("DLNA cover failed HTTP=403 URL=[URL]" in text)
        }
        assertTrue(full.length > 16000)
        assertTrue(full.endsWith("URL=[URL]"))
        assertTrue("CurrentURIMetaData=[metadata]" in full)
    }

    @Test fun onlyARejectedLoadAfterAnEndedCastOutranksThatCast() {
        val active = DiagnosticSession(VIDEO, 3, start)
        val ended = active.copy(endedAtMs = start + 5, endReason = "AirPlay sender stop")
        val poll = event(6, "DLNA AVTransport/GetPositionInfo HTTP=500 UPnP=501")
        val load = event(7, "DLNA AVTransport/SetAVTransportURI HTTP=500 UPnP=714: Unsupported")
        val dlna = listOf(poll, load, event(8, "SSDP search from private.local"))
        assertTrue("最近投屏 AirPlay 视频" in export(dlna = dlna, sessions = listOf(active)).compactText)
        assertTrue("最近投屏 AirPlay 视频" in export(dlna = listOf(poll), sessions = listOf(ended)).compactText)
        val latest = export(dlna = dlna, sessions = listOf(ended)).compactText
        assertTrue("最近投屏 DLNA" in latest)
        assertTrue("HTTP 500" in latest && "UPnP=714" in latest && "GetPositionInfo" !in latest)
    }

    @Test fun sameMillisecondOwnershipAndDelayedTerminalEventsAreResolvedById() {
        val session = DiagnosticSession(DLNA, 7, start, start + 10, "DLNA stopped (local)")
        val shared = listOf(event(0, mode.replace("seq=7", "seq=6")), event(1, mode),
            event(5, "video.end seq=6 reason=DLNA playback failed"),
            event(11, "video.end seq=7 reason=AirPlay Video stopped (local)"))
        val dlna = listOf(event(2, "DLNA format probe HTTP=403"), event(15, "SSDP search from 192.168.1.4"))
        val (short, full) = export(shared, dlna, sessions = listOf(session))
        assertTrue("video.end seq=7" in short)
        assertTrue("最近投屏 DLNA" in short && "关键异常 未记录" in short)
        assertFalse("seq=6" in short || "403" in short || "SSDP" in short)
        assertTrue("seq=6" in full && "probe HTTP=403" in full)
        assertTrue("HTTP 403" in export(shared, dlna, sessions = listOf(session.copy(lastError = "probe http=403"))).compactText)
        val mirror = DiagnosticSession(MIRROR, 11, start, start + 10, "decoder_failed", "decoder_failed")
        val end = listOf(event(10, "video.codec.error sid=10"), event(20, "mirror.session.end sid=11 reason=decoder_failed"),
            event(21, "airplay.failed reason=decoder_failed"))
        val text = export(end, sessions = listOf(mirror)).compactText
        assertTrue("sid=10" !in text && "mirror.session.end sid=11" in text && "airplay.failed" in text)
    }

    @Test fun discoveryAndUnownedPlayerLogsNeverTakeOverAnAirPlaySession() {
        val air = listOf(event(0, "mirror.session.start sid=42"), event(5, "video.codec.error codecCode=7"),
            event(6, mode), event(7, "video.end seq=7 reason=DLNA stopped by sender"))
        val dlna = listOf(event(10, "SSDP search from 192.168.1.1"))
        val (short, full) = export(air, dlna, sessions = listOf(DiagnosticSession(MIRROR, 42, start)))
        assertTrue("最近投屏 AirPlay 镜像" in short)
        assertFalse("DLNA" in short)
        assertTrue(full.indexOf("AirPlay 诊断事件") in 1 until full.indexOf("DLNA 运行日志"))
        assertTrue("最近投屏 未记录" in export(dlna = dlna).compactText)
    }
}
