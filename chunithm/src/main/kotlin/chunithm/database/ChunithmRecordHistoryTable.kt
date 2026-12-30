package xyz.xszq.bot.chunithm.database

import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.batchInsert
import org.jetbrains.exposed.sql.selectAll
import xyz.xszq.bot.chunithm.music.ChainStatus
import xyz.xszq.bot.chunithm.music.ComboStatus
import xyz.xszq.bot.chunithm.music.Record
import xyz.xszq.bot.database.newSuspendedTransaction
import xyz.xszq.bot.database.suspendedTransactionAsync
import java.util.concurrent.ConcurrentHashMap

/**
 * 中二节奏谱面成绩变更历史表
 *
 * 按用户与查分器相互独立保存，仅在成绩或状态变化时追加记录
 * `flags` 按位打包三个状态字段，默认值为 0
 * bit 0..1 为 ComboStatus，0 None 默认，1 FC，2 AJ，3 AJC
 * bit 2..3 为 ChainStatus，0 None 默认，1 Gold，2 Platinum
 * bit 4..5 为通关状态，0 未通关或未知默认，1 clear，2 hard，3 absolute
 * bit 6..7 预留为 0
 */
object ChunithmRecordHistoryTable: Table("ChunithmRecordHistory") {
    const val COMBO_MASK = 0x03
    const val CHAIN_SHIFT = 2
    const val CHAIN_MASK = 0x03
    const val CLEAR_SHIFT = 4
    const val CLEAR_MASK = 0x03

    val userId = integer("user_id")
    val prober = byte("prober")
    val musicId = integer("music_id")
    val diff = byte("diff")
    val achievement = integer("achievement")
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
                flags = row[flags]
            )
        }
    }.await()

    /**
     * 将 Combo、Chain 与通关状态打包为单字节 flags
     *
     * @param combo Combo 状态 默认 ComboStatus.None 对应 0
     * @param chain Chain 状态 默认 ChainStatus.None 对应 0
     * @param clear 通关状态名称 默认空串对应 0
     * @return 打包后的 flags 字节
     */
    fun packFlags(
        combo: ComboStatus = ComboStatus.None,
        chain: ChainStatus = ChainStatus.None,
        clear: String = ""
    ): Byte {
        val clearId = when (clear.lowercase()) {
            "clear" -> 1
            "hard" -> 2
            "absolute", "abs" -> 3
            else -> 0
        }
        val packed = (combo.ordinal and COMBO_MASK) or
            ((chain.ordinal and CHAIN_MASK) shl CHAIN_SHIFT) or
            ((clearId and CLEAR_MASK) shl CLEAR_SHIFT)
        return packed.toByte()
    }

    /**
     * 从 flags 字节解析 Combo 状态
     *
     * @param flags 打包后的 flags 字节
     * @return Combo 状态
     */
    fun unpackCombo(flags: Byte): ComboStatus =
        ComboStatus.entries.getOrNull(flags.toInt() and COMBO_MASK)
            ?: ComboStatus.None

    /**
     * 从 flags 字节解析 Chain 状态
     *
     * @param flags 打包后的 flags 字节
     * @return Chain 状态
     */
    fun unpackChain(flags: Byte): ChainStatus =
        ChainStatus.entries.getOrNull((flags.toInt() ushr CHAIN_SHIFT) and CHAIN_MASK)
            ?: ChainStatus.None

    /**
     * 从 flags 字节解析通关状态名称
     *
     * @param flags 打包后的 flags 字节
     * @return 通关状态名称
     */
    fun unpackClear(flags: Byte): String = when ((flags.toInt() ushr CLEAR_SHIFT) and CLEAR_MASK) {
        1 -> "clear"
        2 -> "hard"
        3 -> "absolute"
        else -> ""
    }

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
                diff = record.chart.difficulty.ordinal.toByte()
            )
            val state = RecordState(
                achievement = record.achievement,
                flags = packFlags(record.comboStatus, record.chainStatus, record.clear)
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
                this[ChunithmRecordHistoryTable.prober] = key.prober
                this[musicId] = key.musicId
                this[diff] = key.diff
                this[achievement] = state.achievement
                this[flags] = state.flags
                this[ChunithmRecordHistoryTable.ts] = ts
            }
        }
        return changed.size
    }

    /**
     * 清空内存缓存
     */
    fun clearCache() = latestCache.clear()
}