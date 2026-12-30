package xyz.xszq.bot.audio.voice

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PhoneticFilterTest {
    private val fakeTokens: Map<String, List<String>> = mapOf(
        "苹果香蕉" to listOf("ping", "guo", "xiang", "jiao"),
        "瓶果香浇" to listOf("ping", "guo", "xiang", "jiao"),
        "平国相交" to listOf("pin", "guo", "xiang", "jiao"),
        "今天天气不错" to listOf("jin", "tian", "tian", "qi", "bu", "cuo"),
        "二字" to listOf("er", "zi")
    )

    private fun lookup(text: String): List<String> =
        fakeTokens[text] ?: emptyList()

    @Test
    fun shouldMatchNormalizedHomophones() {
        val filter = PhoneticFilter(
            config = PhoneticFilter.Config(
                enabled = true,
                action = "block",
                terms = listOf("苹果香蕉")
            ),
            toTokens = ::lookup
        )
        assertNotNull(filter.match("瓶果香浇"))
        assertNotNull(filter.match("平国相交"))
    }

    @Test
    fun shouldIgnoreShortChineseTerms() {
        val filter = PhoneticFilter(
            config = PhoneticFilter.Config(
                enabled = true,
                action = "block",
                terms = listOf("二字")
            ),
            toTokens = ::lookup
        )
        assertNull(filter.match("二字"))
    }

    @Test
    fun shouldNotMatchUnrelatedText() {
        val filter = PhoneticFilter(
            config = PhoneticFilter.Config(
                enabled = true,
                action = "block",
                terms = listOf("苹果香蕉")
            ),
            toTokens = ::lookup
        )
        assertNull(filter.match("今天天气不错"))
    }

    @Test
    fun shouldDisableWhenConfigMissing() {
        val filter = PhoneticFilter.load(
            path = "non-existent-sensitive-hard.yml",
            toTokens = ::lookup
        )
        assertEquals(false, filter.config.enabled)
        assertNull(filter.match("苹果香蕉"))
    }
}