package xyz.xszq.bot.chunithm.database

import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import xyz.xszq.bot.database.newSuspendedTransaction
import xyz.xszq.bot.database.suspendedTransactionAsync
import java.util.concurrent.ConcurrentHashMap

/**
 * 玩家状态快照历史表
 *
 * 仅在 Rating、等级、昵称或收藏品变化时写入，按游戏与查分器相互独立
 */
object PlayerSnapshotHistoryTable: Table("PlayerSnapshotHistory") {
    const val GAME_MAIMAI: Byte = 1
    const val GAME_CHUNITHM: Byte = 2
    const val PROBER_DIVING_FISH: Byte = 1
    const val PROBER_LXNS: Byte = 2

    val userId = integer("user_id")
    val game = byte("game")
    val prober = byte("prober")
    val rating = integer("rating")
    val level = short("level")
    val nickname = varchar("nickname", 64).default("")
    val avatar = integer("avatar").default(0)
    val plate = integer("plate").default(0)
    val trophy = integer("trophy").default(0)
    val ts = integer("ts")

    private data class SnapshotKey(
        val userId: Int,
        val game: Byte,
        val prober: Byte
    )

    private data class SnapshotState(
        val rating: Int,
        val level: Short,
        val nickname: String,
        val avatar: Int,
        val plate: Int,
        val trophy: Int
    )

    private val latestCache = ConcurrentHashMap<SnapshotKey, SnapshotState>()

    /**
     * 预热指定游戏的玩家状态缓存
     *
     * @param targetGame 游戏编号 1 为舞萌 2 为中二
     */
    suspend fun warmUp(targetGame: Byte) = suspendedTransactionAsync {
        selectAll().where {
            game eq targetGame
        }.orderBy(ts to SortOrder.ASC).forEach { row ->
            val key = SnapshotKey(
                userId = row[userId],
                game = row[game],
                prober = row[prober]
            )
            latestCache[key] = SnapshotState(
                rating = row[rating],
                level = row[level],
                nickname = row[nickname],
                avatar = row[avatar],
                plate = row[plate],
                trophy = row[trophy]
            )
        }
    }.await()

    /**
     * 在玩家状态变化时追加快照
     *
     * @param openId 用户 OpenID
     * @param game 游戏编号 1 为舞萌 2 为中二 默认值 0 表示未指定
     * @param prober 查分器编号 1 为水鱼 2 为落雪 默认值 0 表示未指定
     * @param rating 玩家 Rating 放大 100 倍后的整数
     * @param level 玩家等级或段位 默认 0
     * @param nickname 玩家昵称 默认空串
     * @param avatar 头像或角色收藏品 ID 默认 0 表示未设置
     * @param plate 姓名框或名牌收藏品 ID 默认 0 表示未设置
     * @param trophy 称号收藏品 ID 默认 0 表示未设置
     * @param ts 记录时间戳（秒）
     * @return 是否实际写入数据库
     */
    suspend fun recordIfChanged(
        openId: String,
        game: Byte,
        prober: Byte,
        rating: Int,
        level: Short = 0,
        nickname: String = "",
        avatar: Int = 0,
        plate: Int = 0,
        trophy: Int = 0,
        ts: Int = (System.currentTimeMillis() / 1000L).toInt()
    ): Boolean {
        val uid = ScoreUserMapTable.getOrCreate(openId)
        val trimmedNickname = nickname.take(64)
        val key = SnapshotKey(uid, game, prober)
        val state = SnapshotState(
            rating = rating,
            level = level,
            nickname = trimmedNickname,
            avatar = avatar,
            plate = plate,
            trophy = trophy
        )
        if (latestCache[key] == state)
            return false
        newSuspendedTransaction {
            insert {
                it[userId] = uid
                it[PlayerSnapshotHistoryTable.game] = game
                it[PlayerSnapshotHistoryTable.prober] = prober
                it[PlayerSnapshotHistoryTable.rating] = rating
                it[PlayerSnapshotHistoryTable.level] = level
                it[PlayerSnapshotHistoryTable.nickname] = trimmedNickname
                it[PlayerSnapshotHistoryTable.avatar] = avatar
                it[PlayerSnapshotHistoryTable.plate] = plate
                it[PlayerSnapshotHistoryTable.trophy] = trophy
                it[PlayerSnapshotHistoryTable.ts] = ts
            }
        }
        latestCache[key] = state
        return true
    }

    /**
     * 清空内存缓存
     */
    fun clearCache() = latestCache.clear()
}