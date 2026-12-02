package io.github.jqssun.airplay.renderer

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionParameters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoTrackFormatterTest {

    @Test
    fun formatsCommonIsoLanguageCodesForChineseAndEnglishUi() {
        assertEquals("中文", VideoTrackFormatter.formatLanguageName("zh", chineseUi = true))
        assertEquals("中文", VideoTrackFormatter.formatLanguageName("chi", chineseUi = true))
        assertEquals("中文", VideoTrackFormatter.formatLanguageName("zho", chineseUi = true))
        assertEquals("简体中文", VideoTrackFormatter.formatLanguageName("zh-Hans", chineseUi = true))
        assertEquals("繁体中文", VideoTrackFormatter.formatLanguageName("zh_TW", chineseUi = true))
        assertEquals("粤语", VideoTrackFormatter.formatLanguageName("yue", chineseUi = true))
        assertEquals("英语", VideoTrackFormatter.formatLanguageName("eng", chineseUi = true))
        assertEquals("日语", VideoTrackFormatter.formatLanguageName("jpn", chineseUi = true))
        assertEquals("韩语", VideoTrackFormatter.formatLanguageName("kor", chineseUi = true))
        assertEquals("", VideoTrackFormatter.formatLanguageName("und", chineseUi = true))
        assertEquals("", VideoTrackFormatter.formatLanguageName(null, chineseUi = true))

        assertEquals("Simplified Chinese", VideoTrackFormatter.formatLanguageName("zh-CN", chineseUi = false))
        assertEquals("English", VideoTrackFormatter.formatLanguageName("eng", chineseUi = false))
        assertEquals("Japanese", VideoTrackFormatter.formatLanguageName("ja", chineseUi = false))
    }

    @Test
    fun formatsTrackLabelsWithFallbackAndDeduplication() {
        assertEquals("音轨 2", VideoTrackFormatter.formatAudioLabel(null, null, 2, chineseUi = true))
        assertEquals("Audio 2", VideoTrackFormatter.formatAudioLabel("und", "", 2, chineseUi = false))
        assertEquals("字幕 1", VideoTrackFormatter.formatSubtitleLabel(null, null, 1, chineseUi = true))
        assertEquals("Subtitle 3", VideoTrackFormatter.formatSubtitleLabel("und", "  ", 3, chineseUi = false))

        assertEquals("英语 · Commentary", VideoTrackFormatter.formatAudioLabel("eng", "Commentary", 1, chineseUi = true))
        // Avoid redundant "中文 · 简体中文" when label already includes the language name.
        assertEquals("简体中文", VideoTrackFormatter.formatSubtitleLabel("zho", "简体中文", 1, chineseUi = true))
        assertEquals("简体中文", VideoTrackFormatter.formatSubtitleLabel("zh-Hans", "简体中文", 1, chineseUi = true))
    }

    @Test
    fun formatsAudioCodecsChannelsAndSubtitleFormats() {
        assertEquals("AAC 5.1", VideoTrackFormatter.formatAudioDetail("audio/mp4a-latm", null, 6))
        assertEquals("E-AC-3 5.1", VideoTrackFormatter.formatAudioDetail("audio/eac3-joc", null, 6))
        assertEquals("DTS-HD 7.1", VideoTrackFormatter.formatAudioDetail("audio/vnd.dts.hd", null, 8))
        assertEquals("TrueHD 7.1", VideoTrackFormatter.formatAudioDetail("audio/true-hd", null, 8))
        assertEquals("Opus 2.0", VideoTrackFormatter.formatAudioDetail(null, "opus", 2))
        assertEquals("FLAC", VideoTrackFormatter.formatAudioDetail("audio/flac", null, -1))

        assertEquals("SRT", VideoTrackFormatter.formatSubtitleDetail("application/x-subrip"))
        assertEquals("ASS", VideoTrackFormatter.formatSubtitleDetail("text/x-ssa"))
        assertEquals("VTT", VideoTrackFormatter.formatSubtitleDetail("text/vtt"))
        assertEquals("PGS", VideoTrackFormatter.formatSubtitleDetail("application/pgs"))
        assertEquals("TX3G", VideoTrackFormatter.formatSubtitleDetail("application/x-quicktime-tx3g"))
    }

    @Test
    fun tracksStateMenuVisibilityAndSubtitleOffState() {
        val singleAudio = VideoTracksState(
            audioTracks = listOf(MediaTrackItem(0, 0, "中文", "AAC 2.0", selected = true, supported = true)),
        )
        assertFalse(singleAudio.hasSelectableMenu)

        val multiAudio = VideoTracksState(
            audioTracks = listOf(
                MediaTrackItem(0, 0, "中文", "AAC 2.0", selected = true, supported = true),
                MediaTrackItem(1, 0, "英语", "DTS-HD 7.1", selected = false, supported = false),
            ),
        )
        assertTrue(multiAudio.hasSelectableMenu)

        val withUnselectedSub = VideoTracksState(
            audioTracks = listOf(MediaTrackItem(0, 0, "英语", "AAC 5.1", selected = true, supported = true)),
            subtitleTracks = listOf(MediaTrackItem(1, 0, "简体中文", "SRT", selected = false, supported = true)),
            subtitlesDisabled = false,
        )
        assertTrue(withUnselectedSub.hasSelectableMenu)
        assertTrue(withUnselectedSub.isSubtitleOffSelected)

        val withSelectedSub = withUnselectedSub.copy(
            subtitleTracks = listOf(MediaTrackItem(1, 0, "简体中文", "SRT", selected = true, supported = true)),
        )
        assertFalse(withSelectedSub.isSubtitleOffSelected)
        assertTrue(withSelectedSub.copy(subtitlesDisabled = true).isSubtitleOffSelected)
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun subtitleDisableReEnableAndResetParametersRoundTrip() {
        val audioGroup = TrackGroup(
            Format.Builder().setSampleMimeType("audio/mp4a-latm").setLanguage("eng").build(),
        )
        val subtitleGroup = TrackGroup(
            Format.Builder().setSampleMimeType("application/x-subrip").setLanguage("zh").build(),
        )

        val disabled = AirPlayVideoPlayer.withDisabledSubtitles(TrackSelectionParameters.DEFAULT)
        assertTrue(disabled.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))
        assertTrue(disabled.overrides.isEmpty())

        // Selecting a subtitle track after disabling must re-enable C.TRACK_TYPE_TEXT and apply the override.
        val reEnabled = AirPlayVideoPlayer.withSelectedSubtitle(disabled, subtitleGroup, 0)
        assertFalse(reEnabled.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))
        assertEquals(listOf(0), reEnabled.overrides[subtitleGroup]?.trackIndices)

        // Resetting for next video clears both audio/subtitle overrides and disabled flags.
        val withAudioAndSubOff = AirPlayVideoPlayer.withDisabledSubtitles(
            AirPlayVideoPlayer.withSelectedAudio(reEnabled, audioGroup, 0),
        )
        val reset = AirPlayVideoPlayer.withResetTrackSelections(withAudioAndSubOff)
        assertTrue(reset.overrides.isEmpty())
        assertFalse(reset.disabledTrackTypes.contains(C.TRACK_TYPE_AUDIO))
        assertFalse(reset.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))
    }
}
