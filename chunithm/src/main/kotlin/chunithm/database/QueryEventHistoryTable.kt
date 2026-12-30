package xyz.xszq.bot.chunithm.database

import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.insert
import xyz.xszq.bot.database.newSuspendedTransaction

/**
 * 查分行为历史表
 *
 * 用于年度总结统计查询次数与常查曲目，纯追加写入不读取
 */
object QueryEventHistoryTable: Table("QueryEventHistory") {
    const val TYPE_UNKNOWN: Byte = 0
    const val TYPE_RATING: Byte = 1
    const val TYPE_SINGLE: Byte = 2
    const val TYPE_MULTI: Byte = 3
    const val TYPE_RECENT: Byte = 4

    val userId = integer("user_id")
    val game = byte("game")
    val prober = byte("prober")
    val queryType = byte("query_type")
    val targetId = integer("target_id")
    val ts = integer("ts")

    /**
     * 记录一次查分事件
     *
     * @param openId 用户 OpenID
     * @param game 游戏编号 1 为舞萌 2 为中二 默认值 0 表示未指定
     * @param prober 查分器编号 1 为水鱼 2 为落雪 默认值 0 表示未指定
     * @param queryType 查询类型 0 未知默认 1 B50 2 单曲 3 多曲 4 最近游玩
     * @param targetId 目标歌曲 ID 非单曲查询默认 0
     * @param ts 记录时间戳（秒）
     */
    suspend fun record(
        openId: String,
        game: Byte,
        prober: Byte,
        queryType: Byte = TYPE_UNKNOWN,
        targetId: Int = 0,
        ts: Int = (System.currentTimeMillis() / 1000L).toInt()
    ) {
        val uid = ScoreUserMapTable.getOrCreate(openId)
        newSuspendedTransaction {
            insert {
                it[userId] = uid
                it[QueryEventHistoryTable.game] = game
                it[QueryEventHistoryTable.prober] = prober
                it[QueryEventHistoryTable.queryType] = queryType
                it[QueryEventHistoryTable.targetId] = targetId
                it[QueryEventHistoryTable.ts] = ts
            }
        }
    }
}