package io.github.litecast.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Locale

class LyricSimplifierTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun convertsCommonLyricCharactersAndPreservesNonChineseText() {
        assertEquals("你的头发 后面 里面 里面 干脆 反复 复杂 看着我 怎么了？ I'm here 🎶",
            LyricSimplifier.convert("妳的頭髮 後面 裡面 裏面 乾脆 反復 複雜 看著我 怎麼了？ I'm here 🎶"))
        assertEquals("爱与梦 风里的声音 听见你的心 还会想念吗",
            LyricSimplifier.convert("愛與夢 風裡的聲音 聽見妳的心 還會想念嗎"))
    }

    @Test fun handlesPhraseExceptionsBeforeApplyingSingleCharacterMappings() {
        assertEquals("乾坤 乾隆 干杯 干脆 著名的著作 看着 显著 原著",
            LyricSimplifier.convert("乾坤 乾隆 乾杯 乾脆 著名的著作 看著 顯著 原著"))
        assertEquals("以译著著称 编著 专著 著书", LyricSimplifier.convert("以譯著著称 編著 专著 著書"))
        assertEquals("仿佛反复回忆 了解你的借口 望着项链 等你的回复",
            LyricSimplifier.convert("彷彿反覆回憶 瞭解妳的藉口 望著項鍊 等妳的回覆"))
    }

    @Test fun explicitScriptTakesPriorityAndLocaleSwitchDoesNotChangeRawOrCachedLyrics() {
        val raw = "[00:03][00:06]愛作對'\n[00:09]下次看影碟&apos;　妳說 I&apos;m here"
        val doc = LyricsDocument.parse(raw)!!
        val dir = temp.newFolder()
        val cache = LyricsCache(dir)
        cache.write("track", doc)
        val original = listOf("愛作對", "愛作對", "下次看影碟 妳說 I'm here")
        val simplified = listOf("爱作对", "爱作对", "下次看影碟 你说 I'm here")
        fun LyricsDocument.forTag(tag: String) = linesFor(prefersSimplifiedLyrics(Locale.forLanguageTag(tag)))
        val first = doc.forTag("zh-CN")
        assertEquals(listOf(3000L, 6000L, 9000L), first.map { it.timeMs })
        assertSame(first[0].text, first[1].text)
        for (tag in listOf("zh-Hans", "zh-CN", "zh-Hans-HK", "zh-SG")) {
            val hit = cache.read("track")!!.forTag(tag)
            assertSame(first, hit)
            assertEquals(tag, simplified, hit.map { it.text })
        }
        for (tag in listOf("zh-Hant", "zh-Hant-CN", "zh-TW", "zh-HK", "zh-MO", "en-US", "ja-JP")) {
            val hit = cache.read("track")!!.forTag(tag)
            assertSame(doc.lines, hit)
            assertEquals(tag, original, hit.map { it.text })
        }
        val reopened = LyricsCache(dir).read("track")!!
        assertEquals(raw, reopened.lrc)
        assertEquals(original, reopened.forTag("zh-TW").map { it.text })
        assertEquals(simplified, reopened.forTag("zh-CN").map { it.text })
    }
}
