package app.qthrone.mobile.update

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class ReleaseNotesPreviewTest(private val fallback: Boolean) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "fallback={0}")
        fun modes() = listOf(false, true)
    }

    private fun preview(text: String) =
        if (fallback) releaseNotesPreview(text, clusterPattern = null) else releaseNotesPreview(text)

    private fun split(cluster: String, units: Int) {
        val prefix = "a".repeat(3999 - units)
        assertEquals(prefix + "…", preview(prefix + cluster + "tail"))
    }

    @Test fun combining() = split("е\u0301", 1)
    @Test fun flag() = split("🇷🇺", 2)
    @Test fun subdivisionFlag() {
        // England: black flag, tag letters "gbeng", cancel tag.
        val flag = buildString {
            appendCodePoint(0x1F3F4)
            for (letter in "gbeng") appendCodePoint(0xE0000 + letter.code)
            appendCodePoint(0xE007F)
        }
        for (cut in 1 until flag.length) split(flag, cut)
        val prefix = "a".repeat(3999 - flag.length) + flag
        assertEquals(prefix + "…", preview(prefix + "tail"))
    }
    @Test fun adjacentFlags() {
        val prefix = "a".repeat(3995) + "🇷🇺"
        assertEquals(prefix + "…", preview(prefix + "🇰🇿"))
    }
    @Test fun family() = split("👨‍👩‍👧‍👦", 8)
    @Test fun modifiedJoin() = split("👩🏽‍💻", 5)
    @Test fun joinedBefore() = split("👩‍💻", 2)
    @Test fun joinedAfter() = split("👩‍💻", 3)
    @Test fun modifier() = split("👍🏽", 2)
    @Test fun surrogate() = split("🚀", 1)
    @Test fun crlf() = split("\r\n", 1)
    @Test fun variationSelector() = split("✈\uFE0F", 1)
    @Test fun oversizedCluster() = assertEquals("…", preview("a" + "\u0301".repeat(4000)))
    @Test fun ascii() = assertEquals("a".repeat(3999) + "…", preview("a".repeat(5000)))
    @Test fun exactLimit() {
        val s = "a".repeat(3998) + "🚀"
        assertEquals(s, preview(s))
    }
    @Test fun exactCluster() {
        val s = "a".repeat(3995) + "🇷🇺"
        assertEquals(s + "…", preview(s + "xx"))
    }
    @Test fun shortText() = assertEquals("Тест", preview("Тест"))
    @Test fun empty() = assertEquals("", preview(""))
}
