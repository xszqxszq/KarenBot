package xyz.xszq.bot.maimai.database

import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.batchInsert
import org.jetbrains.exposed.sql.selectAll
import xyz.xszq.bot.database.newSuspendedTransaction
import xyz.xszq.bot.database.suspendedTransactionAsync
import xyz.xszq.bot.maimai.music.ComboStatus
import xyz.xszq.bot.maimai.music.Record
import xyz.xszq.bot.maimai.music.SyncStatus
import java.util.concurrent.ConcurrentHashMap

/**
 * 舞萌谱面成绩变更历史表
 *
 * 按用户与查分器相互独立保存，仅在成绩或状态变化时追加记录
 * `flags` 按位打包两个状态字段，默认值为 0
 * bit 0..2 为 ComboStatus，0 None 默认，1 FC，2 FC+，3 AP，4 AP+
 * bit 3..5 为 SyncStatus，0 None 默认，1 FS，2 FS+，3 FSD，4 FSD+，5 Sync
 * bit 6..7 预留为 0
 */
object MaimaiRecordHistoryTable: Table("MaimaiRecordHistory") {
    const val COMBO_MASK = 0x07
    const val SYNC_SHIFT = 3
    const val SYNC_MASK = 0x07

    val userId = integer("user_id")
    val prober = byte("prober")
    val musicId = integer("music_id")
    val diff = byte("diff")
    val achievement = integer("achievement")
    val deluxeScore = integer("dx_score")
    val flags = byte("flags")
    val ts = integer("ts")

    private data class RecordKey(
        val userId: Int,
        val prober: Byte,
        val musicId: Int,
        val diff: Byte
    )

    private data class RecordState(
        val achievement: Int,
        val deluxeScore: Int,
        val flags: Byte
    )

    private val latestCache = ConcurrentHashMap<RecordKey, RecordState>()

    /**
     * 预热内存最新成绩缓存
     */
    suspend fun warmUp() = suspendedTransactionAsync {
        selectAll().orderBy(ts to SortOrder.ASC).forEach { row ->
            val key = RecordKey(
                userId = row[userId],
                prober = row[prober],
                musicId = row[musicId],
                diff = row[diff]
            )
            latestCache[key] = RecordState(
                achievement = row[achievement],
                deluxeScore = row[deluxeScore],
                flags = row[flags]
            )
        }
    }.await()

    /**
     * 将 Combo 与 Sync 状态打包为单字节 flags
     *
     * @param combo Combo 状态 默认 ComboStatus.None 对应 0
     * @param sync Sync 状态 默认 SyncStatus.None 对应 0
     * @return 打包后的 flags 字节
     */
    fun packFlags(
        combo: ComboStatus = ComboStatus.None,
        sync: SyncStatus = SyncStatus.None
    ): Byte = ((combo.id and COMBO_MASK) or ((sync.id and SYNC_MASK) shl SYNC_SHIFT)).toByte()

    /**
     * 从 flags 字节解析 Combo 状态
     *
     * @param flags 打包后的 flags 字节
     * @return Combo 状态
     */
    fun unpackCombo(flags: Byte): ComboStatus =
        ComboStatus.entries.firstOrNull { it.id == (flags.toInt() and COMBO_MASK) }
            ?: ComboStatus.None

    /**
     * 从 flags 字节解析 Sync 状态
     *
     * @param flags 打包后的 flags 字节
     * @return Sync 状态
     */
    fun unpackSync(flags: Byte): SyncStatus =
        SyncStatus.entries.firstOrNull {
            it.id == ((flags.toInt() ushr SYNC_SHIFT) and SYNC_MASK)
        } ?: SyncStatus.None

    /**
     * 将查分器 ID 字符串转换为存储用编号
     *
     * @param proberId 查分器 ID
     * @return 1 为水鱼 2 为落雪 0 为未知默认
     */
    fun proberCode(proberId: String): Byte = when (proberId) {
        "diving-fish" -> PlayerSnapshotHistoryTable.PROBER_DIVING_FISH
        "lxns" -> PlayerSnapshotHistoryTable.PROBER_LXNS
        else -> 0
    }

    /**
     * 批量对比内存缓存并写入发生变化的成绩
     *
     * @param openId 用户 OpenID
     * @param prober 查分器编号 1 为水鱼 2 为落雪
     * @param records 查询到的成绩列表
     * @param ts 记录时间戳（秒）
     * @return 实际写入数据库的条数
     */
    suspend fun recordChanges(
        openId: String,
        prober: Byte,
        records: List<Record>,
        ts: Int = (System.currentTimeMillis() / 1000L).toInt()
    ): Int {
        if (records.isEmpty())
            return 0
        val uid = ScoreUserMapTable.getOrCreate(openId)
        val changed = mutableListOf<Pair<RecordKey, RecordState>>()
        records.forEach { record ->
            val key = RecordKey(
                userId = uid,
                prober = prober,
                musicId = record.music.id,
                diff = record.chart.difficulty.value.toByte()
            )
            val state = RecordState(
                achievement = record.achievement,
                deluxeScore = record.deluxeScore,
                flags = packFlags(record.comboStatus, record.syncStatus)
            )
            if (latestCache[key] != state) {
                latestCache[key] = state
                changed.add(key to state)
            }
        }
        if (changed.isEmpty())
            return 0
        newSuspendedTransaction {
            batchInsert(changed, shouldReturnGeneratedValues = false) { (key, state) ->
                this[userId] = key.userId
                this[MaimaiRecordHistoryTable.prober] = key.prober
                this[musicId] = key.musicId
                this[diff] = key.diff
                this[achievement] = state.achievement
                this[deluxeScore] = state.deluxeScore
                this[flags] = state.flags
                this[MaimaiRecordHistoryTable.ts] = ts
            }
        }
        return changed.size
    }

    /**
     * 清空内存缓存
     */
    fun clearCache() = latestCache.clear()
}