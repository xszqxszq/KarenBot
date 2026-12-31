package xyz.xszq.bot

import com.sksamuel.hoplite.ConfigLoaderBuilder
import com.sksamuel.hoplite.ExperimentalHoplite
import com.sksamuel.hoplite.addFileSource
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.exists
import org.jetbrains.exposed.sql.transactions.transaction
import xyz.xszq.bot.config.BotConfig
import xyz.xszq.bot.config.COSConfig
import xyz.xszq.bot.config.ForwardConfig
import xyz.xszq.bot.database.*
import xyz.xszq.bot.event.MessageEvent
import xyz.xszq.bot.llm.LLMClient
import xyz.xszq.bot.llm.LLMConfig
import xyz.xszq.bot.message.MessageChain
import xyz.xszq.bot.message.PlainText
import xyz.xszq.bot.service.Blacklist
import xyz.xszq.bot.service.OpenAPI
import xyz.xszq.bot.service.TencentCOS
import xyz.xszq.bot.service.WordFilter
import xyz.xszq.bot.subscribe.SubscribeManager
import xyz.xszq.bot.util.Metrics
import xyz.xszq.bot.util.json
import xyz.xszq.bot.webhook.WebhookRouter
import java.io.File

/**
 * Bot 运行装配时
 *
 * 负责配置加载、数据库连接和组件组装
 */
class BotRuntime : RuntimeControl {
    private val appLogger = org.slf4j.LoggerFactory.getLogger("xyz.xszq") as ch.qos.logback.classic.Logger
    override var debugLog: Boolean
        get() = appLogger.level == ch.qos.logback.classic.Level.DEBUG
        set(value) {
            appLogger.level = if (value)
                ch.qos.logback.classic.Level.DEBUG
            else
                ch.qos.logback.classic.Level.INFO
        }

    private val logger = KotlinLogging.logger {}
    private lateinit var pluginLoader: PluginLoader
    private val blacklist = Blacklist(File("./config/blacklist.txt"))

    var forwardConfig: ForwardConfig ?= null

    /**
     * 重载 Bot 相关配置
     */
    override fun reloadConfig() {
        val botConfig = loadBotConfig()
        val forwardConfig = loadForwardConfig(botConfig)

        pluginLoader.api.reloadConfig(botConfig)
        this.forwardConfig = forwardConfig
        blacklist.load()
    }

    override fun blockUser(openId: String): Boolean = blacklist.blockUser(openId)

    override fun blockGroup(openId: String): Boolean = blacklist.blockGroup(openId)

    override fun unblockUser(openId: String): Boolean = blacklist.unblockUser(openId)

    override fun unblockGroup(openId: String): Boolean = blacklist.unblockGroup(openId)

    /**
     * 启动 Bot
     */
    @OptIn(ExperimentalHoplite::class, DelicateCoroutinesApi::class)
    suspend fun start() {
        // 加载配置
        val botConfig = loadBotConfig()
        forwardConfig = loadForwardConfig(botConfig)
        val cosConfig = loadCOSConfig()
        val sensitiveWords = File("./config/sensitive.txt").let {
            if (it.exists()) it.readText().replace("\r", "").split("\n")
            else listOf()
        }
        val llmConfig = loadLLMConfig()
        blacklist.load()

        startMetricsServer(botConfig.metricsPort)

        // 组装组件
        val database = DatabasePool.connect(botConfig.database)
        transaction(database) {
            listOf(
                GroupCommandSettings, GroupInfoTable, GroupMemberTable, UserInfoTable
            ).forEach { table ->
                if (!table.exists())
                    SchemaUtils.create(table)
            }
        }
        val filter = WordFilter(sensitiveWords)
        val api = OpenAPI(botConfig, filter)
        val cos = TencentCOS(cosConfig)
        val llmClient = llmConfig?.let { LLMClient(it) }

        // 拉取 Bot 自身详情
        val me = runCatching { api.getMe() }.onFailure { e ->
            logger.error { "获取机器人信息失败: ${e.message}" }
        }.getOrNull()
        if (me != null)
            logger.info { "机器人 ${me.username}（${me.id}）已就绪" }

        pluginLoader = PluginLoader(
            api = api,
            cos = cos,
            database = database,
            llmClient = llmClient,
            subscribes = SubscribeManager(blacklist = blacklist),
            control = this,
            botInfo = me,
            blacklist = blacklist
        )
        // 载入群与用户信息缓存
        pluginLoader.infoCache.load()
        pluginLoader.files.start()
        pluginLoader.reloadAllPlugins()

        // 命令行入口
        if (System.getProperty("cli") != null) {
            GlobalScope.launch(Dispatchers.IO) {
                readInput()
            }
        }

        // 启动 Webhook 服务
        embeddedServer(
            Netty,
            port = botConfig.port,
            host = "0.0.0.0"
        ) {
            install(ContentNegotiation) {
                json(json)
            }
            WebhookRouter(logger, pluginLoader, filter) { forwardConfig }.configure(this)
        }.start(wait = true)
    }

    /**
     * 启动本机监控服务
     */
    private fun startMetricsServer(port: Int) = runCatching {
        embeddedServer(
            Netty,
            port = port,
            host = "127.0.0.1"
        ) {
            routing {
                get("/metrics") {
                    call.respondText(
                        Metrics.scrape(),
                        ContentType.Text.Plain.withCharset(Charsets.UTF_8)
                    )
                }
            }
        }.start(wait = false)
    }.onFailure { e ->
        logger.warn { "启动指标服务失败: ${e.message}" }
    }

    @OptIn(DelicateCoroutinesApi::class)
    fun readInput() {
        while (true) {
            val input = readln()
            val event = MessageEvent(
                pluginLoader.bot, "", "",
                MessageChain(PlainText(input)),
                User(pluginLoader.bot, "BD11EC5ADAE7A0CA792984F3EC63A165")
            )
            GlobalScope.launch(Dispatchers.IO) {
                pluginLoader.manualTrigger(event)
            }
        }
    }

    @OptIn(ExperimentalHoplite::class)
    private fun loadBotConfig() = ConfigLoaderBuilder.default()
        .addFileSource("./config/bot.yml")
        .withExplicitSealedTypes()
        .build()
        .loadConfigOrThrow<BotConfig>()

    @OptIn(ExperimentalHoplite::class)
    private fun loadForwardConfig(botConfig: BotConfig) = if (botConfig.forward)
        ConfigLoaderBuilder.default()
            .addFileSource("./config/forward.yml")
            .withExplicitSealedTypes()
            .build()
            .loadConfigOrThrow<ForwardConfig>()
    else
        null

    @OptIn(ExperimentalHoplite::class)
    private fun loadCOSConfig() = ConfigLoaderBuilder.default()
        .addFileSource("./config/cos.yml")
        .withExplicitSealedTypes()
        .build()
        .loadConfigOrThrow<COSConfig>()

    @OptIn(ExperimentalHoplite::class)
    private fun loadLLMConfig() = runCatching {
        ConfigLoaderBuilder.default()
            .addFileSource("./config/llm.yml")
            .withExplicitSealedTypes()
            .build()
            .loadConfigOrThrow<LLMConfig>()
    }.getOrNull()
}