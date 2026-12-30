package xyz.xszq.bot.audio.voice

import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File

/**
 * 本地拼音 token 谐音过滤器
 *
 * 对最终输出的拼音 token 序列做逐音节归一化精确匹配
 * 词表仅从本地配置文件读取，不写入源码与日志
 */
class PhoneticFilter(
    val config: Config,
    private val toTokens: (String) -> List<String>
) {
    /**
     * 过滤配置
     *
     * @property enabled 是否启用过滤
     * @property action 命中动作，可选 log 或 block
     * @property terms 词条列表
     */
    data class Config(
        val enabled: Boolean = false,
        val action: String = "log",
        val terms: List<String> = emptyList()
    )

    /**
     * 命中结果
     *
     * @property termLength 命中词条的音节长度
     */
    data class MatchResult(
        val termLength: Int
    )

    private val compiledTerms: List<List<String>> = if (!config.enabled) {
        emptyList()
    } else {
        config.terms.mapNotNull { raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty())
                return@mapNotNull null
            if (isShortChineseOnly(trimmed))
                return@mapNotNull null
            val tokens = toTokens(trimmed).map { normalizeToken(it) }
            if (tokens.size < 3)
                return@mapNotNull null
            tokens
        }
    }

    /**
     * 是否在命中时直接拦截
     */
    fun shouldBlock(): Boolean = config.action.equals("block", ignoreCase = true)

    /**
     * 检查输入文本是否命中本地拼音 token 词表
     *
     * @param input 用户输入文本
     * @return 命中结果，未命中时返回 null
     */
    fun match(input: String): MatchResult? {
        if (!config.enabled || compiledTerms.isEmpty())
            return null
        val inputTokens = toTokens(input).map { normalizeToken(it) }
        if (inputTokens.isEmpty())
            return null

        compiledTerms.forEach { term ->
            if (containsSubsequence(inputTokens, term)) {
                return MatchResult(termLength = term.size)
            }
        }
        return null
    }

    private fun containsSubsequence(
        input: List<String>,
        target: List<String>
    ): Boolean {
        if (target.size > input.size)
            return false
        for (start in 0..(input.size - target.size)) {
            var matched = true
            for (offset in target.indices) {
                if (input[start + offset] != target[offset]) {
                    matched = false
                    break
                }
            }
            if (matched)
                return true
        }
        return false
    }

    private fun isShortChineseOnly(text: String): Boolean {
        val hasOnlyHan = text.all {
            Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN
        }
        return hasOnlyHan && text.length < 3
    }

    companion object {
        private val logger = KotlinLogging.logger {}

        /**
         * 从指定配置文件加载本地音素过滤器
         *
         * @param path 配置文件路径
         * @param toTokens 文本转最终拼音 token 列表的函数
         * @return 已初始化的过滤器实例
         */
        fun load(
            path: String,
            toTokens: (String) -> List<String>
        ): PhoneticFilter {
            val file = File(path)
            if (!file.exists()) {
                logger.info { "[音频] 未找到本地音素过滤配置，跳过启用。" }
                return PhoneticFilter(Config(enabled = false), toTokens)
            }
            return runCatching {
                val cfg = parseUtf8Config(file.readText(Charsets.UTF_8))
                PhoneticFilter(cfg, toTokens).also {
                    logger.info {
                        "[音频] 已加载本地音素过滤，词条数 ${it.compiledTerms.size}。"
                    }
                }
            }.getOrElse { e ->
                logger.error(e) { "[音频] 本地音素过滤配置加载失败，跳过启用。" }
                PhoneticFilter(Config(enabled = false), toTokens)
            }
        }

        private fun parseUtf8Config(content: String): Config {
            var enabled = false
            var action = "log"
            val terms = mutableListOf<String>()
            var inTerms = false
            content.lines().forEach { rawLine ->
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#"))
                    return@forEach
                when {
                    line.startsWith("enabled:") -> {
                        inTerms = false
                        enabled = line.substringAfter(":").trim()
                            .equals("true", ignoreCase = true)
                    }
                    line.startsWith("action:") -> {
                        inTerms = false
                        action = line.substringAfter(":").trim()
                            .trim('"', '\'')
                    }
                    line.startsWith("terms:") -> {
                        inTerms = true
                    }
                    inTerms && line.startsWith("-") -> {
                        val term = line.removePrefix("-").trim()
                            .trim('"', '\'')
                        if (term.isNotEmpty())
                            terms.add(term)
                    }
                }
            }
            return Config(
                enabled = enabled,
                action = action,
                terms = terms
            )
        }

        /**
         * 归一化单个拼音 token，合并常见前后鼻音与平翘舌
         *
         * @param raw 原始拼音 token
         * @return 归一化后的 token
         */
        fun normalizeToken(raw: String): String {
            var s = raw.lowercase().filter { it in 'a'..'z' }
            s = when {
                s.startsWith("zh") -> "z" + s.removePrefix("zh")
                s.startsWith("ch") -> "c" + s.removePrefix("ch")
                s.startsWith("sh") -> "s" + s.removePrefix("sh")
                else -> s
            }
            s = when {
                s.endsWith("ing") -> s.removeSuffix("ing") + "in"
                s.endsWith("eng") -> s.removeSuffix("eng") + "en"
                s.endsWith("ang") -> s.removeSuffix("ang") + "an"
                else -> s
            }
            return s
        }
    }
}