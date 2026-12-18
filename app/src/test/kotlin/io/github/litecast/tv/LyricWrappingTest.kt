package io.github.litecast.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricWrappingTest {
    // One em per Han character, a quarter em for spaces and half an em for Latin letters.
    private fun wrap(text: String, em: Int): String = balanceLyric(text, em * 4) { end ->
        text.take(end).sumOf { if (it == ' ') 1L else if (it.code < 128) 2L else 4L }.toFloat()
    }

    @Test fun balancesAtSpacesWithoutBreakingWordsOrChangingTheCue() {
        val text = "下次看影碟 换我选 动作片 难道你看不累 找部感动的 流眼泪 让你靠肩"
        assertEquals("下次看影碟 换我选\n动作片 难道你看不累\n找部感动的 流眼泪 让你靠肩", wrap(text, 15))
        for (width in 8..24) {
            val result = wrap(text, width)
            assertTrue("width=$width", result.contains("动作片"))
            assertEquals(text, result.replace('\n', ' '))
        }
    }

    @Test fun keepsPunctuationWithThePhraseAndUsesVisualWidths() {
        assertEquals("你说“回家！”\n我说，好。", wrap("你说“回家！”我说，好。", 7))
        assertEquals("甲乙，\n丙丁。\n戊己！", wrap("甲乙，丙丁。戊己！", 4))
        assertEquals("听歌 ABCD\n晚安 世界", wrap("听歌 ABCD 晚安 世界", 5))
        assertEquals("一句放不下的歌词\n动作片", wrap("一句放不下的歌词 动作片", 5))
    }

    @Test fun leavesShortLyricsEnglishAndUnsegmentedTextToThePlatform() {
        for (text in listOf("晚风 轻轻", "风吹过，", "轻轻地我走了正如我轻轻地来", "I'm here, don't go away")) {
            assertEquals(text, wrap(text, 6))
        }
    }
}
