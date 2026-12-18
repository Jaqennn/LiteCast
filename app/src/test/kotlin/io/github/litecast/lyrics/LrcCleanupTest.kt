package io.github.litecast.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LrcCleanupTest {
    private fun clean(text: String) = LrcParser.parse("[00:01][00:02]$text").first().text

    @Test fun cleansEachPhysicalLineBeforeSharingItAcrossTimeTags() {
        val lines = LrcParser.parse("\u200b[00:04]\ufeff[00:01]愛作對'\n[00:03]下次看影碟&apos;\n[offset:+250]")
        assertEquals(listOf(750L, 2750L, 3750L), lines.map { it.timeMs })
        assertEquals(listOf("愛作對", "下次看影碟", "愛作對"), lines.map { it.text })
        assertSame(lines.first().text, lines.last().text)
        assertEquals("下次看影碟", clean("下次看影碟'"))
        assertEquals("愛作對", clean("愛‘作對‘"))
        assertEquals("愛作對 也是我", clean("愛作對　，　也是我|"))
        assertEquals("甲·乙 丙，丁。", clean("甲·乙· 丙，丁。"))
        assertEquals("愛作對 下次看影碟", clean("愛'作`對’ \t·　下&#39;次看影碟`"))
    }

    @Test fun leavesContractionsPossessivesQuotesAndPunctuationIntact() {
        val words = "I'm don't it's rock'n'roll John's friends' don’t"
        assertEquals(words, clean(words))
        assertEquals("我說‘愛你’，'你好'！別走…", clean("我說&lsquo;愛你&rsquo;，'你好'！別走&hellip;"))
        assertEquals("你說 I'm here, don't go!", clean("你說 I&apos;m here, don&#x27;t go!"))
    }

    @Test fun decodesEntitiesOnceAndNormalizesWhitespaceWithoutSplittingEmoji() {
        assertEquals("\"A & B\" <3 🎵", clean("　&quot;A\t　&amp;&nbsp;  B&quot; &#32;&lt;3 &#x1F3B5;　"))
        assertEquals("愛作對 👩‍🎤", clean("\u200b愛\u200c作\u200d對\u2060\ufeff\t 👩‍🎤"))
        assertEquals("&apos; &unknown; &#xD800; &#1114112;", clean("&amp;apos; &unknown; &#xD800; &#1114112;"))
    }

    @Test fun emptyOrMetadataRowsDoNotBecomeLyricsAfterCleaning() {
        val blanks = "[00:00]&nbsp; \u200b\n[00:01]`\n[00:02]\ufeff[ti:Title]\n[00:03]&#x200B;"
        assertTrue(LrcParser.parse("$blanks\n[00:04]only").isEmpty())
        assertEquals(listOf("a", "b"), LrcParser.parse("$blanks\n[00:04]a\n[00:05]b").map { it.text })
    }
}
