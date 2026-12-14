package io.github.jqssun.airplay.renderer

import android.graphics.Bitmap
import java.util.Locale

data class MediaTrackItem(
    val groupIndex: Int,
    val trackIndex: Int,
    val label: String,
    val detail: String,
    val selected: Boolean,
    val supported: Boolean,
)

data class VideoTracksState(
    val audioTracks: List<MediaTrackItem> = emptyList(),
    val subtitleTracks: List<MediaTrackItem> = emptyList(),
    val subtitlesDisabled: Boolean = false,
    val audioOnly: Boolean = false,
) {
    val hasSelectableMenu: Boolean
        get() = audioTracks.size > 1 || subtitleTracks.isNotEmpty()

    val isSubtitleOffSelected: Boolean
        get() = subtitlesDisabled || subtitleTracks.none { it.selected }
}

data class SubtitleCue(
    val text: String = "",
    val bitmap: Bitmap? = null,
)

/** Pure Kotlin track metadata formatter for TV audio and subtitle menus. */
internal object VideoTrackFormatter {

    fun formatAudioLabel(
        language: String?,
        rawLabel: String?,
        ordinal: Int,
        chineseUi: Boolean,
    ): String {
        val langName = formatLanguageName(language, chineseUi)
        val cleanLabel = rawLabel?.trim().orEmpty()
        return combineName(langName, cleanLabel)
            ?: if (chineseUi) "音轨 $ordinal" else "Audio $ordinal"
    }

    fun formatSubtitleLabel(
        language: String?,
        rawLabel: String?,
        ordinal: Int,
        chineseUi: Boolean,
    ): String {
        val langName = formatLanguageName(language, chineseUi)
        val cleanLabel = rawLabel?.trim().orEmpty()
        return combineName(langName, cleanLabel)
            ?: if (chineseUi) "字幕 $ordinal" else "Subtitle $ordinal"
    }

    fun formatAudioDetail(
        mimeType: String?,
        codecs: String?,
        channelCount: Int,
    ): String {
        val codec = formatAudioCodec(mimeType, codecs)
        val channels = formatChannels(channelCount)
        return listOf(codec, channels).filter { it.isNotEmpty() }.joinToString(" ")
    }

    fun formatSubtitleDetail(mimeType: String?): String = when (mimeType?.lowercase(Locale.ROOT)) {
        "application/x-subrip" -> "SRT"
        "text/x-ssa" -> "ASS"
        "text/vtt" -> "VTT"
        "application/ttml+xml" -> "TTML"
        "application/x-quicktime-tx3g", "application/x-mp4-vtt" -> "TX3G"
        "application/pgs" -> "PGS"
        "application/vobsub" -> "VobSub"
        "application/dvbsubs" -> "DVB"
        "application/cea-608", "application/cea-708" -> "CC"
        else -> ""
    }

    fun formatLanguageName(raw: String?, chineseUi: Boolean): String {
        val cleaned = raw?.trim().orEmpty()
        if (cleaned.isEmpty()) return ""
        val normalized = cleaned.replace('_', '-').lowercase(Locale.ROOT)
        if (normalized == "und" || normalized == "unknown" || normalized == "mul" || normalized == "zxx") {
            return ""
        }

        // Handle Chinese script / region variants first so Hans/Hant/Cantonese read clearly.
        when (normalized) {
            "zh-hans", "zh-cn", "zh-sg", "zh-hans-cn", "zh-hans-sg", "chs", "sc" ->
                return if (chineseUi) "简体中文" else "Simplified Chinese"
            "zh-hant", "zh-tw", "zh-hk", "zh-mo", "zh-hant-tw", "zh-hant-hk", "cht", "tc" ->
                return if (chineseUi) "繁体中文" else "Traditional Chinese"
            "yue", "zh-yue" ->
                return if (chineseUi) "粤语" else "Cantonese"
        }

        val primary = normalized.substringBefore('-')
        val mapped = when (primary) {
            "zh", "chi", "zho", "cmn" -> if (chineseUi) "中文" else "Chinese"
            "en", "eng" -> if (chineseUi) "英语" else "English"
            "ja", "jpn" -> if (chineseUi) "日语" else "Japanese"
            "ko", "kor" -> if (chineseUi) "韩语" else "Korean"
            "fr", "fra", "fre" -> if (chineseUi) "法语" else "French"
            "de", "deu", "ger" -> if (chineseUi) "德语" else "German"
            "es", "spa" -> if (chineseUi) "西班牙语" else "Spanish"
            "ru", "rus" -> if (chineseUi) "俄语" else "Russian"
            "it", "ita" -> if (chineseUi) "意大利语" else "Italian"
            "pt", "por" -> if (chineseUi) "葡萄牙语" else "Portuguese"
            "ar", "ara" -> if (chineseUi) "阿拉伯语" else "Arabic"
            "th", "tha" -> if (chineseUi) "泰语" else "Thai"
            "vi", "vie" -> if (chineseUi) "越南语" else "Vietnamese"
            "id", "ind" -> if (chineseUi) "印尼语" else "Indonesian"
            "hi", "hin" -> if (chineseUi) "印地语" else "Hindi"
            "nl", "nld", "dut" -> if (chineseUi) "荷兰语" else "Dutch"
            "pl", "pol" -> if (chineseUi) "波兰语" else "Polish"
            "tr", "tur" -> if (chineseUi) "土耳其语" else "Turkish"
            else -> ""
        }
        if (mapped.isNotEmpty()) return mapped

        val displayLocale = if (chineseUi) Locale.SIMPLIFIED_CHINESE else Locale.ENGLISH
        val resolved = runCatching { Locale.forLanguageTag(normalized).getDisplayLanguage(displayLocale) }
            .getOrDefault("")
            .trim()
        return if (resolved.isNotEmpty() && !resolved.equals(normalized, ignoreCase = true)) {
            resolved
        } else {
            primary.uppercase(Locale.ROOT)
        }
    }

    private fun combineName(langName: String, rawLabel: String): String? {
        if (langName.isEmpty() && rawLabel.isEmpty()) return null
        if (langName.isEmpty()) return rawLabel
        if (rawLabel.isEmpty()) return langName
        if (rawLabel.equals(langName, ignoreCase = true)) return langName
        if (rawLabel.contains(langName, ignoreCase = true)) return rawLabel
        if (langName.contains(rawLabel, ignoreCase = true)) return langName
        return "$langName · $rawLabel"
    }

    private fun formatAudioCodec(mimeType: String?, codecs: String?): String {
        val byMime = when (mimeType?.lowercase(Locale.ROOT)) {
            "audio/mp4a-latm" -> "AAC"
            "audio/ac3" -> "AC-3"
            "audio/eac3", "audio/eac3-joc" -> "E-AC-3"
            "audio/vnd.dts" -> "DTS"
            "audio/vnd.dts.hd" -> "DTS-HD"
            "audio/vnd.dts.uhd" -> "DTS:X"
            "audio/true-hd" -> "TrueHD"
            "audio/opus" -> "Opus"
            "audio/flac" -> "FLAC"
            "audio/mpeg", "audio/mpeg-l1", "audio/mpeg-l2" -> "MP3"
            "audio/vorbis" -> "Vorbis"
            "audio/raw" -> "PCM"
            else -> ""
        }
        if (byMime.isNotEmpty()) return byMime

        val c = codecs?.lowercase(Locale.ROOT).orEmpty()
        return when {
            c.startsWith("mp4a") || c.contains("aac") -> "AAC"
            c.startsWith("ec-3") || c.contains("eac3") -> "E-AC-3"
            c.startsWith("ac-3") || c.contains("ac3") -> "AC-3"
            c.startsWith("dtsh") || c.startsWith("dtsl") -> "DTS-HD"
            c.startsWith("dtsx") -> "DTS:X"
            c.startsWith("dts") -> "DTS"
            c.startsWith("mlpa") || c.contains("truehd") -> "TrueHD"
            c.contains("opus") -> "Opus"
            c.contains("flac") -> "FLAC"
            else -> ""
        }
    }

    private fun formatChannels(channelCount: Int): String = when (channelCount) {
        1 -> "1.0"
        2 -> "2.0"
        6 -> "5.1"
        8 -> "7.1"
        else -> if (channelCount > 0) "${channelCount}ch" else ""
    }
}
