package xyz.xszq.bot.maimai

import com.sksamuel.hoplite.ConfigLoaderBuilder
import com.sksamuel.hoplite.ExperimentalHoplite
import com.sksamuel.hoplite.addFileSource
import korlibs.io.file.std.localCurrentDirVfs
import korlibs.math.roundDecimalPlaces
import kotlinx.coroutines.*
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.exists
import org.jetbrains.exposed.sql.transactions.transaction
import xyz.xszq.bot.Plugin
import xyz.xszq.bot.event.ChannelEvent
import xyz.xszq.bot.event.Event
import xyz.xszq.bot.event.MessageEvent
import xyz.xszq.bot.maimai.api.DivingFish
import xyz.xszq.bot.maimai.api.LXNS
import xyz.xszq.bot.maimai.api.MaimaiAPI
import xyz.xszq.bot.maimai.component.AliasesSearch
import xyz.xszq.bot.maimai.component.MaimaiData
import xyz.xszq.bot.maimai.component.MaimaiQuery
import xyz.xszq.bot.maimai.component.MarkdownTemplates
import xyz.xszq.bot.maimai.component.image.MaimaiImage
import xyz.xszq.bot.maimai.config.MaimaiConfig
import xyz.xszq.bot.maimai.controller.ApiController
import xyz.xszq.bot.maimai.controller.Controller
import xyz.xszq.bot.maimai.database.*
import xyz.xszq.bot.maimai.payload.DivingFishStats
import xyz.xszq.bot.maimai.query.ComboQuery
import xyz.xszq.bot.util.cpuDispatcher
import xyz.xszq.bot.util.json
import kotlin.reflect.full.primaryConstructor

/**
 * 舞萌DX 插件
 */
@Suppress("unused")
class Maimai: Plugin() {
    var configPath = "./config/maimai.yml"
    var dataPath = "./data/maimai"

    // 配置文件
    lateinit var config: MaimaiConfig
    // 后端
    lateinit var backends: List<MaimaiAPI>

    // 初始化查分器
    var createBackends: () -> List<MaimaiAPI> = {
        listOf(
            DivingFish(
                oauthId = config.tokens["diving-fish-oa-id"].toString(),
                oauthSecret = config.tokens["diving-fish-oa-secret"].toString(),
                maimaiData = maimaiData
            ),
            LXNS(
                token = config.tokens["lxns"].toString(),
                oauthId = config.tokens["lxns-oa-id"].toString(),
                oauthSecret = config.tokens["lxns-oa-secret"].toString(),
                oauthCallback = config.tokens["lxns-oa-callback"].toString(),
                maimaiData = maimaiData
            )
        )
    }

    // 组件
    lateinit var maimaiData: MaimaiData
    lateinit var image: MaimaiImage
    lateinit var query: MaimaiQuery
    lateinit var aliases: AliasesSearch
    lateinit var api: ApiController
    private val controllers = mutableListOf<Controller>()

    // 其他
    var pluginStopped: Boolean = false
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 按 ID 获取查分器后端
     *
     * @param name ID，`diving-fish`/`lxns`
     * @return 后端
     */
    fun backend(name: String) = backends.first { it.id == name }

    /**
     * 初始化插件
     */
    @OptIn(ExperimentalHoplite::class, DelicateCoroutinesApi::class)
    override suspend fun load() {
        // 载入配置
        config = ConfigLoaderBuilder.default()
            .addFileSource(configPath)
            .withExplicitSealedTypes()
            .build()
            .loadConfigOrThrow<MaimaiConfig>()

        maimaiData = MaimaiData(dataPath = dataPath)
        maimaiData.load()

        backends = createBackends()

        // 各组件初始化
        image = MaimaiImage(maimaiData, dataPath = dataPath)
        query = MaimaiQuery(this)
        aliases = AliasesSearch(this)
        api = ApiController(this)

        image.init()
        ComboQuery.init(maimaiData)
        MarkdownTemplates.init(this)

        // 数据库初始化
        transaction(database) {
            listOf(
                QQBindTable, ProberBindTable, MaimaiMusicAliasTable, MaimaiMusicAliasVoteTable,
                RhythmGameSettingsTable, ArcadeTable, ArcadeGroupTable, ArcadeGroupBindTable,
                MaimaiGuessGameTable, DivingFishBindTable, RhythmGameTokens, MaimaiPreviewSettingsTable,
                ScoreUserMapTable, PlayerSnapshotHistoryTable, QueryEventHistoryTable,
                MaimaiRecordHistoryTable
            ).forEach { table ->
                SchemaUtils.createMissingTablesAndColumns(table)
            }
        }
        runCatching {
            ScoreUserMapTable.warmUp()
            PlayerSnapshotHistoryTable.warmUp(PlayerSnapshotHistoryTable.GAME_MAIMAI)
            MaimaiRecordHistoryTable.warmUp()
        }.onFailure { e ->
            logger.warn(e) { "[舞萌] 查分历史缓存预热失败" }
        }
        api.start()
        scope.launch(cpuDispatcher) {
            logger.info { "[舞萌] 正在加载图片中……" }
            image.load(scope)
            logger.info { "[舞萌] 图片载入完毕。" }
        }
        scope.launch(cpuDispatcher) {
            logger.info { "[舞萌] 别名初始化中……" }
            aliases.init()
            logger.info { "[舞萌] 别名初始化完毕。" }
        }
        scope.launch(cpuDispatcher) {
            logger.info { "[舞萌] 载入拟合定数中……" }
            loadFitLevelValues()
            logger.info { "[舞萌] 拟合定数载入完毕。" }
        }
        scope.launch(cpuDispatcher) {
            // Controller初始化
            Controller::class.sealedSubclasses.forEach {
                val controller = it.primaryConstructor!!.call(this@Maimai)
                controller.setRoute()
                controllers.add(controller)
            }
        }

        // 各API初始化
        api.listen()
        backends.forEach { backend ->
            scope.launch {
                logger.info { "[舞萌] 正在加载数据源 ${backend.id}……" }
                backend.load()
                logger.info { "[舞萌] 数据源 ${backend.id}加载完毕。" }
            }
        }

        RhythmGameSettingsTable.publisher = { openId ->
            pluginLoader.subscribes.handle(ChannelEvent(
                bot = pluginLoader.bot,
                channelName = RhythmGameSettingsTable.CACHE_CHANNEL,
                data = openId
            ))
        }

        // 配置路由
        setRoute()

        logger.info { "[舞萌] 插件加载完成。" }
    }

    /**
     * 获取全部歌曲
     */
    fun musics() = maimaiData.musics.values

    /**
     * 按 ID 获取歌曲
     *
     * @param id 歌曲 ID
     * @return 歌曲
     */
    fun music(id: Int) = maimaiData.musics[id]

    /**
     * 获取全部谱面
     */
    fun charts() = musics().flatMap { it.charts }

    /**
     * 配置路由
     */
    suspend fun setRoute() = route("/mai") {
        channel(RhythmGameSettingsTable.CACHE_CHANNEL) { openId ->
            RhythmGameSettingsTable.clearCache(openId)
        }
    }

    override suspend fun unload() {
        aliases.close()
        api.close()
        pluginStopped = true
        scope.cancel()
        controllers.forEach { controller ->
            controller.unload()
        }
        logger.info { "[舞萌] 插件已卸载。" }
    }

    /**
     * 拉取水鱼统计的各谱面拟合定数，失败时载入本地缓存
     */
    suspend fun loadFitLevelValues() {
        val local = localCurrentDirVfs["$dataPath/diving-fish-stats.json"]
        val stats = runCatching {
            (backend("diving-fish") as DivingFish).getStats()
        }.onFailure {
            logger.warn { "[舞萌] 拟合定数拉取失败" }
            if (local.exists())
                runCatching {
                    json.decodeFromString<DivingFishStats>(local.readString())
                }.getOrNull()
        }.getOrNull()

        stats ?.charts ?.forEach { (id, chartStats) ->
            chartStats.forEachIndexed { difficulty, stat ->
                music(id.toInt()) ?.charts ?.getOrNull(difficulty)
                    ?.fitLevelValue = stat.fitLevelValue ?.roundDecimalPlaces(1) ?: return@forEachIndexed
            }
        }
        stats ?.let {
            local.writeString(json.encodeToString(stats))
        }
    }

    companion object {
        /**
         * 判断是否开启兼容模式
         */
        suspend fun Event.textMode() = if (this is MessageEvent)
            RhythmGameSettingsTable[sender.id, "text-mode"] == "1" else false
    }
}