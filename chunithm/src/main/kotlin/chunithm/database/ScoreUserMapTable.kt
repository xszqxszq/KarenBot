package xyz.xszq.bot.chunithm.database

import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import xyz.xszq.bot.database.newSuspendedTransaction
import xyz.xszq.bot.database.suspendedTransactionAsync
import java.util.concurrent.ConcurrentHashMap

/**
 * 查分历史用户映射表
 *
 * 将 OpenID 映射为整型 user_id，避免各历史表重复存储字符串
 */
object ScoreUserMapTable: Table("ScoreUserMap") {
    val userId = integer("user_id").autoIncrement()
    val openId = varchar("open_id", 32).uniqueIndex()
    override val primaryKey = PrimaryKey(userId)

    private val cache = ConcurrentHashMap<String, Int>()

    /**
     * 预热内存映射缓存
     */
    suspend fun warmUp() = suspendedTransactionAsync {
        selectAll().forEach { row ->
            cache[row[openId]] = row[userId]
        }
    }.await()

    /**
     * 获取或创建 OpenID 对应的整型用户 ID
     *
     * @param openId 用户 OpenID
     * @return 对应的整型用户 ID
     */
    suspend fun getOrCreate(openId: String): Int {
        cache[openId] ?.let { return it }
        val resolved = newSuspendedTransaction {
            val existing = selectAll().where {
                ScoreUserMapTable.openId eq openId
            }.map { it[userId] }.firstOrNull()
            existing ?: runCatching {
                insert {
                    it[ScoreUserMapTable.openId] = openId
                }[userId]
            }.getOrElse {
                selectAll().where {
                    ScoreUserMapTable.openId eq openId
                }.map { it[userId] }.first()
            }
        }
        cache[openId] = resolved
        return resolved
    }

    /**
     * 清空内存缓存
     */
    fun clearCache() = cache.clear()
}