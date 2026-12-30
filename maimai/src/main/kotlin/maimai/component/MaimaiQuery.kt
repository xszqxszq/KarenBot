package xyz.xszq.bot.maimai.component

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import xyz.xszq.bot.event.GroupMessageEvent
import xyz.xszq.bot.event.MessageEvent
import xyz.xszq.bot.llm.LLMClient
import xyz.xszq.bot.maimai.Maimai
import xyz.xszq.bot.maimai.api.LXNS
import xyz.xszq.bot.maimai.api.MaimaiAPI
import xyz.xszq.bot.maimai.database.MaimaiRecordHistoryTable
import xyz.xszq.bot.maimai.database.PlayerSnapshotHistoryTable
import xyz.xszq.bot.maimai.database.ProberBindTable
import xyz.xszq.bot.maimai.database.QueryEventHistoryTable
import xyz.xszq.bot.maimai.database.RhythmGameSettingsTable
import xyz.xszq.bot.maimai.exception.*
import xyz.xszq.bot.maimai.music.*
import xyz.xszq.bot.util.Metrics

/**
 * 舞萌成绩查询
 */
class MaimaiQuery(
    val maimai: Maimai
) {
    companion object {
        const val NO_RECORDS = "在当前筛选条件下未查询到歌曲记录。"
        const val TOO_MANY_RECORDS = "在当前条件下查询到的曲目过多，请缩小范围。"
        const val USER_NOT_FOUND = "您查询的用户不存在。"
        const val USER_DENIED = "您查询的用户设置了查分器隐私或未同意查分器协议，请检查设置。"
        const val USER_EULA = "请先前往查分器同意用户协议再进行查询。"
        const val NEED_AUTHORIZATION = "该功能需要您在查分器授权BOT访问您的成绩信息"
        const val QUERY_FAILED = "查询失败，请重试"

        private val queryExceptionOrder = listOf(
            FilterNoResultException::class.java,
            FilterTooManyException::class.java,
            UserDeniedException::class.java,
            AuthorizationException::class.java,
            NoDataException::class.java,
            RecentUnavailableException::class.java,
            UserNotFoundException::class.java,
            NotSupportedException::class.java,
            UnknownException::class.java,
            UserBindRequiredException::class.java,
        )
    }

    private val logger = KotlinLogging.logger {}

    /**
     * 获取用户查询参数
     *
     * @param event 消息事件
     * @param queryArgs 查询参数
     * @return 用户查询参数
     */
    suspend fun getQueryParams(
        event: MessageEvent,
        queryArgs: String ?= null
    ): UserQueryParams {
        val mention = (event as? GroupMessageEvent)?.mentions?.firstOrNull { !it.isBot }
        if (mention != null) {
            val username = ProberBindTable[mention.id, "diving-fish", "username"]
                ?: throw UserQueriedNoBindingException()
            return UserQueryParams.Username(username, event)
        }
        return when {
            queryArgs.isNullOrBlank() ->
                UserQueryParams.Self(event, RhythmGameSettingsTable.settings(event.sender.id))
            queryArgs.all { it.isDigit() } ->
                UserQueryParams.FriendCode(queryArgs, event)
            else ->
                UserQueryParams.Username(queryArgs, event)
        }
    }

    /**
     * 列出可用的查分器后端
     *
     * @param user 用户查询参数
     * @param listAll 是否强制使用全部
     * @return 查分器后端列表
     */
    suspend fun listBackends(
        user: UserQueryParams,
        listAll: Boolean = false
    ): List<MaimaiAPI> {
        var backends = listOf(
            maimai.backend("diving-fish"),
            maimai.backend("lxns"),
        ).toMutableList()
        if (user.isSelf && !listAll)
            RhythmGameSettingsTable[user.event.sender.id, "prober"] ?.let { prefer ->
                if (prefer.isBlank())
                    return@let
                backends = backends.filter { it.id == prefer }.toMutableList()
            }
        return backends
    }

    private fun mergeSettings(
        existing: PlayerSettings?,
        userSettings: PlayerSettings?
    ): PlayerSettings? = when {
        userSettings == null -> existing
        existing == null ->
            if (userSettings.avatar == null && userSettings.plate == null) null
            else userSettings
        else -> PlayerSettings(
            avatar = userSettings.avatar ?: existing.avatar,
            plate = userSettings.plate ?: existing.plate
        )
    }

    /**
     * 查询玩家的 Best 50
     *
     * @param user 用户查询参数
     * @return 查询结果，查分器
     */
    suspend fun rating(
        user: UserQueryParams
    ): Pair<RatingResponse, MaimaiAPI> {
        if (user.isMaxScore())
            return Metrics.time(
                "karenbot.rating.query",
                "game" to "maimai",
                "provider" to "local"
            ) {
                Pair(maxScoreRating(), listBackends(user).first())
            }
        val result = Metrics.time(
            "karenbot.rating.query",
            "game" to "maimai",
            "provider" to "prober"
        ) {
            queryBackends(user, listBackends(user)) { backend ->
                val response = backend.getPlayerRating(user) ?: return@queryBackends null
                if (response.oldRatingList.isEmpty() && response.newRatingList.isEmpty())
                    throw NoDataException(api = backend)
                response
            }
        }
        result.first.settings = mergeSettings(result.first.settings, user.settings)
        recordHistory(
            user = user,
            backend = result.second,
            queryType = QueryEventHistoryTable.TYPE_RATING,
            player = result.first.player,
            settings = result.first.settings,
            records = result.first.oldRatingList + result.first.newRatingList
        )
        return result
    }

    /**
     * 查询玩家一些歌曲的成绩
     *
     * @param user 用户查询参数
     * @param musics 歌曲列表
     * @return 查询结果，查分器
     */
    suspend fun records(
        user: UserQueryParams,
        musics: List<MusicInfo>
    ): Pair<RecordsResponse, MaimaiAPI> {
        if (user.isMaxScore())
            return Pair(maxScoreRecordsResponse(musics), listBackends(user).first())
        val result = queryBackends(user, listBackends(user)) { backend ->
            backend.getPlayerRecords(user, musics)
        }
        result.first.settings = mergeSettings(result.first.settings, user.settings)
        recordHistory(
            user = user,
            backend = result.second,
            queryType = QueryEventHistoryTable.TYPE_MULTI,
            player = result.first.player,
            settings = result.first.settings,
            records = result.first.records
        )
        return result
    }

    /**
     * 查询玩家一首歌曲的成绩
     *
     * @param user 用户查询参数
     * @param music 歌曲信息
     * @return 成绩列表
     */
    suspend fun record(
        user: UserQueryParams,
        music: MusicInfo
    ): List<Record> {
        if (user.isMaxScore())
            return maxScoreRecord(music)
        val result = queryBackends(user, listBackends(user)) { backend ->
            backend.getPlayerRecord(user, music)
        }
        recordHistory(
            user = user,
            backend = result.second,
            queryType = QueryEventHistoryTable.TYPE_SINGLE,
            targetId = music.id,
            records = result.first
        )
        return result.first
    }
    /**
     * 查询最近游玩记录记录
     *
     * 目前仅落雪查分器支持
     *
     * @param user 用户查询参数
     * @return 查询结果，查分器
     */
    suspend fun recent(
        user: UserQueryParams,
    ): Pair<RecordsResponse, MaimaiAPI> {
        val backends = listBackends(user).filterIsInstance<LXNS>()
        if (backends.isEmpty())
            throw NotSupportedException("该功能仅支持落雪查分器")
        val result = queryBackends(user, backends) { backend ->
            backend.getPlayerRecent(user)
        }
        val response = result.first
        val backend = result.second
        response.settings = mergeSettings(response.settings, user.settings)
        recordHistory(
            user = user,
            backend = backend,
            queryType = QueryEventHistoryTable.TYPE_RECENT,
            player = response.player,
            settings = response.settings,
            records = response.records
        )
        return Pair(response, backend)
    }

    private suspend fun resolveHistoryOpenId(
        user: UserQueryParams
    ): String? = when {
        user.isSelf -> user.event.sender.id
        user is UserQueryParams.Username ->
            ProberBindTable.findIdByValue("diving-fish", "username", user.username)
        user is UserQueryParams.FriendCode ->
            ProberBindTable.findIdByValue("lxns", "friend-code", user.friendCode)
        else -> null
    }

    private suspend fun recordHistory(
        user: UserQueryParams,
        backend: MaimaiAPI,
        queryType: Byte,
        targetId: Int = 0,
        player: PlayerInfo ?= null,
        settings: PlayerSettings ?= null,
        records: List<Record> = emptyList()
    ) {
        val openId = resolveHistoryOpenId(user) ?: return
        val prober = MaimaiRecordHistoryTable.proberCode(backend.id)
        val ts = (System.currentTimeMillis() / 1000L).toInt()
        runCatching {
            QueryEventHistoryTable.record(
                openId = openId,
                game = PlayerSnapshotHistoryTable.GAME_MAIMAI,
                prober = prober,
                queryType = queryType,
                targetId = targetId,
                ts = ts
            )
            player ?.let { info ->
                PlayerSnapshotHistoryTable.recordIfChanged(
                    openId = openId,
                    game = PlayerSnapshotHistoryTable.GAME_MAIMAI,
                    prober = prober,
                    rating = info.rating * 100,
                    level = info.course.toShort(),
                    nickname = info.nickname,
                    avatar = settings ?.avatar ?: 0,
                    plate = settings ?.plate ?: 0,
                    ts = ts
                )
            }
            MaimaiRecordHistoryTable.recordChanges(
                openId = openId,
                prober = prober,
                records = records,
                ts = ts
            )
        }.onFailure { e ->
            logger.warn(e) { "[舞萌] 保存查分历史失败" }
        }
    }

    /**
     * 识别图片中游戏歌曲
     *
     * @param client LLM 客户端
     * @param urls 图片地址列表
     * @return 识别到的歌曲列表
     */
    suspend fun parseImage(
        client: LLMClient,
        urls: List<String>
    ): List<ImageParseResult> {
        if (urls.isEmpty())
            return emptyList()

        val json = Json { ignoreUnknownKeys = true }
        return runCatching {
            val content = client.chat(scene = "rhythm-game") {
                responseFormat("json_object")
                system(buildString {
                    appendLine("你的职责是解析每张图片并以json格式返回结果。")
                    appendLine("对于每张图片，首先判断是否是音乐游戏相关的列表图或者成绩图，如果不是则不要加入结果列表；")
                    appendLine("如果是，那么在列表中对应位置加入一项，格式参考如下：")
                    appendLine("{\"title\": \"曲目标题\"}")
                    appendLine("title是曲目标题。如果图中没有曲目标题，那么不放入结果；")
                    appendLine("你的回复必须严格使用以下 json 格式：")
                    appendLine("{\"results\": [{\"title\": \"曲目标题\"}]}")
                    appendLine("其中 results 是一个数组。")
                })
                user {
                    urls.forEach { url ->
                        image(url)
                    }
                }
            }
            json.decodeFromString<ImageParseResponse>(content).results
        }.getOrDefault(emptyList())
    }

    /**
     * 识别成绩图中的信息
     *
     * @param client LLM 客户端
     * @param urls 图片地址列表
     * @return 识别出的结果
     */
    suspend fun parseScoreImage(client: LLMClient, urls: List<String>): List<ImageParseResult> {
        if (urls.isEmpty())
            return emptyList()

        val json = Json { ignoreUnknownKeys = true }
        return runCatching {
            val content = client.chat(scene = "rhythm-game") {
                responseFormat("json_object")
                system(buildString {
                    appendLine("你的职责是解析每张图片并以json格式返回结果。")
                    appendLine("对于每张图片，首先判断是否是音游成绩图，如果不是则不要加入结果列表；")
                    appendLine("如果是音游成绩图，那么在列表中对应位置加入一项，格式参考如下：")
                    appendLine("{\"game\": \"游戏名称\", \"title\": \"曲目标题\", \"achievement\": \"100.3249%\", \"difficulty\": \"谱面难度\", \"combo\": \"fc\", \"sync\": \"fs\", \"type\": \"DX\", \"deluxeScore\": 1400}")
                    appendLine("game一项为游戏名称。对于maimai/舞萌DX，这一项为maimai；对于chunithm/中二节奏，这一项为chunithm；其他音游则不加入结果列表。")
                    appendLine("game一项只允许出现列表中的值：[\"maimai\", \"chunithm\"]，其他音游不得加入结果列表。")
                    appendLine("title一项为曲目标题。")
                    appendLine("achievement一项为达成率，maimai的带有小数点和%，而chunithm则不带任何符号。")
                    appendLine("difficulty为谱面难度，maimai有的谱面难度为：Basic/Advanced/Expert/Master/ReMaster/Utage，对应绿色/黄色/红色/紫色/浅紫色/紫红色，UI中可能出现的中文翻译为初级/高级/专家/大师/宗师/宴会场。如果你不确定是不是宴会场难度，那么则不要判断为宴会场难度。")
                    appendLine("chunithm有的谱面难度为：Basic/Advanced/Expert/Master/Ultima/WorldsEnd，对应绿色/黄色/红色/紫色/黑色/彩虹色，UI中可能出现中文翻译为初级/高级/专家/大师/究极/世界末日。如果你不确定是不是世界末日难度，那么则不要判断为世界末日难度。")
                    appendLine("combo一项为fc/fc+/ap/ap+/aj/ajc等在对应游戏里表示combo或ap/aj等状态值，可为空字符串。maimai有的combo值为：fc/fcp/ap/app。其中fc/fcp/ap/app的图标可能是全连击/全连击+/完美无缺/完美无缺+。chunithm有的combo值为：fc/aj/ajc。其中fc/aj/ajc的图标可能是全连/全正义/AJC。")
                    appendLine("sync一项为sync/fs/fs+/fdx/fdx+/fullchain等着对应游戏里表示同步游玩状态的状态值，可为空字符串。maimai有的sync值为：sync/fs/fsp/fsd/fsdp。其中fs/fsp的图标可能是fs/fs+或者完全同步/完全同步+，fsd/fsdp的图标可能是fdx/fdx+或者完全同步DX/完全同步DX+。chunithm有的sync值为：fullchain/fullchain2，其中金色为fullchain，白金色为fullchain2。")
                    appendLine("type一项只有maimai有，值为DX/SD，对应DX谱和标准谱面。其他游戏此项请保持空字符串。")
                    appendLine("deluxeScore一项只有maimai有，值为DX分数/でらっくすスコア（不是DX评分/DX Rating！！！），是整数。此项位于成绩图右下角，而非左下角/左上角，数值最大不超过四位数，显示格式是“当前DX分数/总DX分数”，你需要识别的是“/”前的左半部分。其他游戏此项请保持0。")
                    appendLine("如果图中只拍到了曲目标题，那么achievement一项为\"\"；")
                    appendLine("如果图中只拍到了达成率而没有曲目标题，那么title一项为\"\"；")
                    appendLine("如果两者都没有，请不要加入结果列表。")
                    appendLine("如果图中有combo/ap/aj状态，则填写combo字段，否则该字段为空值\"\"")
                    appendLine("如果图中有sync状态，则填写sync字段，否则该字段为空值\"\"")
                    appendLine("如果图中有DX分数/でらっくすスコア（不是DX评分！！！），则填写deluxeScore字段，否则该字段为0")
                    appendLine("你的回复必须严格使用以下 json 格式：")
                    appendLine("{\"results\": [{\"game\": \"maimai\", \"title\": \"曲目标题\", \"achievement\": \"100.3249%\", \"difficulty\": \"Master\", \"combo\": \"fcp\", \"sync\": \"fsd\", \"type\": \"DX\", \"deluxeScore\": 1400}]}")
                    appendLine("其中 results 是一个数组，数组长度必须小于等于传入的图片数量。")
                })
                user {
                    urls.forEach { url ->
                        image(url)
                    }
                }
            }
            json.decodeFromString<ImageParseResponse>(content).results
        }.getOrDefault(emptyList())
    }

    private suspend fun <T: Any, A: MaimaiAPI> queryBackends(
        user: UserQueryParams,
        backends: List<A>,
        block: suspend (A) -> T?
    ): Pair<T, A> {
        val failures = mutableListOf<QueryFailure>()
        backends.forEach { backend ->
            runCatching {
                Metrics.time(
                    "karenbot.prober.request",
                    "game" to "maimai",
                    "provider" to backend.id,
                    outcome = ::requestOutcome
                ) {
                    block(backend)
                }
            }.onSuccess { result ->
                if (result != null) {
                    Metrics.count(
                        "karenbot.prober.request",
                        "game" to "maimai",
                        "provider" to backend.id,
                        "outcome" to "success"
                    )
                    return Pair(result, backend)
                }
                Metrics.count(
                    "karenbot.prober.request",
                    "game" to "maimai",
                    "provider" to backend.id,
                    "outcome" to "empty"
                )
            }.onFailure { e ->
                if (e is CancellationException)
                    throw e
                Metrics.count(
                    "karenbot.prober.request",
                    "game" to "maimai",
                    "provider" to backend.id,
                    "outcome" to requestOutcome(e)
                )
                if (e is Exception)
                    failures.add(QueryFailure(backend, e))
            }
        }
        if (failures.isEmpty())
            throw if (user is UserQueryParams.Self)
                UserBindRequiredException()
            else
                UnknownException()
        failures.forEach { failure ->
            if (failure.exception is UnknownException)
                logger.warn(failure.exception) { "[舞萌] ${failure.backend.name} 查询失败" }
            else
                logger.debug { "[舞萌] ${failure.backend.name} 查询失败：${failure.exception.message}" }
        }
        throw failures.selectException()
    }

    private fun requestOutcome(e: Throwable): String =
        if (expectedExceptions.any { it.isInstance(e) }) "expected" else "error"

    private data class QueryFailure(
        val backend: MaimaiAPI,
        val exception: Exception
    )

    private val expectedExceptions = queryExceptionOrder.filter {
        it != UnknownException::class.java
    }

    private fun List<QueryFailure>.selectException(): Exception =
        queryExceptionOrder.firstNotNullOfOrNull { type ->
            firstOrNull { type.isInstance(it.exception) } ?.exception
        } ?: first().exception

    private fun UserQueryParams.isMaxScore(): Boolean {
        if (this !is UserQueryParams.Username)
            return false
        return username.lowercase() in listOf("maxscore", "理论", "理论值")
    }
    private fun maxScoreRecords(): List<Record> = maxScoreRecords(maimai.musics().toList())

    private fun maxScoreRecords(musics: List<MusicInfo>): List<Record> = musics.flatMap {
        it.charts
    }.filter {
        it.difficulty != MusicDifficulty.Utage
    }.map { chart ->
        Record(
            music = chart.music,
            chart = chart,
            achievement = 1010000,
            comboStatus = ComboStatus.AllPerfectPlus,
            syncStatus = SyncStatus.FullSyncDeluxePlus,
            deluxeScore = chart.maxDeluxeScore,
            rate = "sssp",
            rating = Rating.calc(
                chart = chart,
                achievement = 1010000,
                comboStatus = ComboStatus.AllPerfectPlus
            )
        )
    }.sortedByDescending { it.rating }

    private data class RatingSummary(val old: List<Record>, val new: List<Record>, val rating: Int)

    private fun summarizeRating(scores: List<Record>): RatingSummary {
        val old = scores.filter { !it.music.isNew }.take(35)
        val new = scores.filter { it.music.isNew }.take(15)
        return RatingSummary(old, new, old.sumOf { it.rating } + new.sumOf { it.rating })
    }

    private fun maxScoreRecordsResponse(musics: List<MusicInfo>): RecordsResponse {
        val records = maxScoreRecords(musics)
        val summary = summarizeRating(maxScoreRecords())
        return RecordsResponse(
            player = PlayerInfo("理论值", summary.rating, 23),
            records = records
        )
    }

    private fun maxScoreRecord(music: MusicInfo): List<Record> = music.charts
        .filter { it.difficulty != MusicDifficulty.Utage }
        .map { chart ->
            Record(
                music = chart.music,
                chart = chart,
                achievement = 1010000,
                comboStatus = ComboStatus.AllPerfectPlus,
                syncStatus = SyncStatus.FullSyncDeluxePlus,
                deluxeScore = chart.maxDeluxeScore,
                rate = "sssp",
                rating = Rating.calc(
                    chart = chart,
                    achievement = 1010000,
                    comboStatus = ComboStatus.AllPerfectPlus
                )
            )
        }

    private fun maxScoreRating(): RatingResponse {
        val summary = summarizeRating(maxScoreRecords())
        return RatingResponse(
            player = PlayerInfo("理论值", summary.rating, 23),
            oldRatingList = summary.old,
            newRatingList = summary.new,
        )
    }
}