package xyz.xszq.bot.chunithm.component

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import xyz.xszq.bot.chunithm.Chunithm
import xyz.xszq.bot.chunithm.api.ChunithmAPI
import xyz.xszq.bot.chunithm.api.LXNS
import xyz.xszq.bot.chunithm.database.ChunithmRecordHistoryTable
import xyz.xszq.bot.chunithm.database.PlayerSnapshotHistoryTable
import xyz.xszq.bot.chunithm.database.ProberBindTable
import xyz.xszq.bot.chunithm.database.QueryEventHistoryTable
import xyz.xszq.bot.chunithm.database.RhythmGameSettingsTable
import xyz.xszq.bot.chunithm.exception.*
import xyz.xszq.bot.chunithm.music.*
import xyz.xszq.bot.chunithm.music.Rating.ratingFloor
import xyz.xszq.bot.event.GroupMessageEvent
import xyz.xszq.bot.event.MessageEvent
import xyz.xszq.bot.util.Metrics

/**
 * Chunithm 查询组件
 */
class ChunithmQuery(
    val chunithm: Chunithm
) {
    companion object {
        const val NO_RECORDS = "在当前筛选条件下未查询到歌曲记录。"
        const val TOO_MANY_RECORDS = "在当前条件下查询到的歌曲过多，请缩小范围。"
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
    ): List<ChunithmAPI> {
        var backends = listOf(
            chunithm.backend("lxns"),
            chunithm.backend("diving-fish"),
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
    ): PlayerSettings? {
        val merged = when {
            userSettings == null -> existing
            existing == null ->
                if (userSettings.trophy == null && userSettings.avatar == null &&
                    userSettings.plate == null) null
                else userSettings
            else -> PlayerSettings(
                trophy = userSettings.trophy ?: existing.trophy,
                plate = userSettings.plate ?: existing.plate,
                avatar = userSettings.avatar ?: existing.avatar
            )
        } ?: return null
        return PlayerSettings(
            trophy = merged.trophy,
            plate = merged.plate ?.takeIf { it in chunithm.chunithmData.plateIds } ?: 22,
            avatar = merged.avatar ?.takeIf { it in chunithm.chunithmData.avatarIds } ?: 0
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
    ): Pair<RatingResponse, ChunithmAPI> {
        if (user.isMaxScore())
            return Metrics.time(
                "karenbot.rating.query",
                "game" to "chunithm",
                "provider" to "local"
            ) {
                Pair(maxScoreRating(), listBackends(user).first())
            }
        val result = Metrics.time(
            "karenbot.rating.query",
            "game" to "chunithm",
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
    ): Pair<RecordsResponse, ChunithmAPI> {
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
    ): Pair<RecordsResponse, ChunithmAPI> {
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
            ProberBindTable.findIdByValue("lxns", "chunithm-friend-code", user.friendCode)
        else -> null
    }

    private suspend fun recordHistory(
        user: UserQueryParams,
        backend: ChunithmAPI,
        queryType: Byte,
        targetId: Int = 0,
        player: PlayerInfo ?= null,
        settings: PlayerSettings ?= null,
        records: List<Record> = emptyList()
    ) {
        val openId = resolveHistoryOpenId(user) ?: return
        val prober = ChunithmRecordHistoryTable.proberCode(backend.id)
        val ts = (System.currentTimeMillis() / 1000L).toInt()
        runCatching {
            QueryEventHistoryTable.record(
                openId = openId,
                game = PlayerSnapshotHistoryTable.GAME_CHUNITHM,
                prober = prober,
                queryType = queryType,
                targetId = targetId,
                ts = ts
            )
            player ?.let { info ->
                PlayerSnapshotHistoryTable.recordIfChanged(
                    openId = openId,
                    game = PlayerSnapshotHistoryTable.GAME_CHUNITHM,
                    prober = prober,
                    rating = (info.rating * 100).toInt(),
                    level = info.level.toShort(),
                    nickname = info.nickname,
                    avatar = settings ?.avatar ?: 0,
                    plate = settings ?.plate ?: 0,
                    trophy = settings ?.trophy ?: 0,
                    ts = ts
                )
            }
            ChunithmRecordHistoryTable.recordChanges(
                openId = openId,
                prober = prober,
                records = records,
                ts = ts
            )
        }.onFailure { e ->
            logger.warn(e) { "[中二] 保存查分历史失败" }
        }
    }

    private suspend fun <T: Any, A: ChunithmAPI> queryBackends(
        user: UserQueryParams,
        backends: List<A>,
        block: suspend (A) -> T?
    ): Pair<T, A> {
        val failures = mutableListOf<QueryFailure>()
        backends.forEach { backend ->
            runCatching {
                Metrics.time(
                    "karenbot.prober.request",
                    "game" to "chunithm",
                    "provider" to backend.id,
                    outcome = ::requestOutcome
                ) {
                    block(backend)
                }
            }.onSuccess { result ->
                if (result != null) {
                    Metrics.count(
                        "karenbot.prober.request",
                        "game" to "chunithm",
                        "provider" to backend.id,
                        "outcome" to "success"
                    )
                    return Pair(result, backend)
                }
                Metrics.count(
                    "karenbot.prober.request",
                    "game" to "chunithm",
                    "provider" to backend.id,
                    "outcome" to "empty"
                )
            }.onFailure { e ->
                if (e is CancellationException)
                    throw e
                Metrics.count(
                    "karenbot.prober.request",
                    "game" to "chunithm",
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
                logger.warn(failure.exception) { "[中二] ${failure.backend.name} 查询失败" }
            else
                logger.debug { "[中二] ${failure.backend.name} 查询失败：${failure.exception.message}" }
        }
        throw failures.selectException()
    }

    private fun requestOutcome(e: Throwable): String =
        if (expectedExceptions.any { it.isInstance(e) }) "expected" else "error"

    private data class QueryFailure(
        val backend: ChunithmAPI,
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
    private fun maxScoreRecords(): List<Record> = chunithm.musics().flatMap {
        it.charts
    }.filter {
        it.difficulty != MusicDifficulty.WorldsEnd
    }.map { chart ->
        Record(
            music = chart.music,
            chart = chart,
            achievement = 1010000,
            comboStatus = ComboStatus.AllJusticeCritical,
            chainStatus = ChainStatus.Platinum,
            clear = "catastrophy",
            rate = "sssp",
            rating = Rating.calc(chart, 1010000)
        )
    }.sortedByDescending { it.rating }
    private fun maxScoreRating(): RatingResponse {
        val scores = maxScoreRecords()
        val old = scores.filter { !it.music.isNew }.take(30)
        val new = scores.filter { it.music.isNew }.take(20)
        val rating = (old.sumOf { it.rating } + new.sumOf { it.rating } / 50).ratingFloor()
        return RatingResponse(
            player = PlayerInfo("理论值", rating, 23),
            oldRatingList = old,
            newRatingList = new,
        )
    }
}