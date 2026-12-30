package xyz.xszq.bot.maimai.database

import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import xyz.xszq.bot.database.newSuspendedTransaction
import xyz.xszq.bot.maimai.MaimaiDatabaseTest
import xyz.xszq.bot.maimai.music.*
import kotlin.test.Test
import kotlin.test.assertEquals

class MaimaiRecordHistoryTableTest: MaimaiDatabaseTest() {
    @Test
    fun shouldPackAndUnpackFlags() {
        val defaultFlags = MaimaiRecordHistoryTable.packFlags()
        assertEquals(0.toByte(), defaultFlags)
        assertEquals(ComboStatus.None, MaimaiRecordHistoryTable.unpackCombo(defaultFlags))
        assertEquals(SyncStatus.None, MaimaiRecordHistoryTable.unpackSync(defaultFlags))

        val packed = MaimaiRecordHistoryTable.packFlags(
            combo = ComboStatus.AllPerfectPlus,
            sync = SyncStatus.FullSyncDeluxePlus
        )
        assertEquals(ComboStatus.AllPerfectPlus, MaimaiRecordHistoryTable.unpackCombo(packed))
        assertEquals(SyncStatus.FullSyncDeluxePlus, MaimaiRecordHistoryTable.unpackSync(packed))
    }

    @Test
    fun shouldRecordDeltasAndIsolateProbers() = runTest {
        ScoreUserMapTable.clearCache()
        PlayerSnapshotHistoryTable.clearCache()
        MaimaiRecordHistoryTable.clearCache()
        transaction(database) {
            SchemaUtils.create(
                ScoreUserMapTable,
                PlayerSnapshotHistoryTable,
                QueryEventHistoryTable,
                MaimaiRecordHistoryTable
            )
        }

        val uid1 = ScoreUserMapTable.getOrCreate("openid-1")
        val uid1Cached = ScoreUserMapTable.getOrCreate("openid-1")
        assertEquals(uid1, uid1Cached)

        val changed1 = PlayerSnapshotHistoryTable.recordIfChanged(
            openId = "openid-1",
            game = PlayerSnapshotHistoryTable.GAME_MAIMAI,
            prober = PlayerSnapshotHistoryTable.PROBER_DIVING_FISH,
            rating = 15000,
            nickname = "Alice",
            avatar = 101,
            plate = 202,
            ts = 100
        )
        val changedDup = PlayerSnapshotHistoryTable.recordIfChanged(
            openId = "openid-1",
            game = PlayerSnapshotHistoryTable.GAME_MAIMAI,
            prober = PlayerSnapshotHistoryTable.PROBER_DIVING_FISH,
            rating = 15000,
            nickname = "Alice",
            avatar = 101,
            plate = 202,
            ts = 200
        )
        val changedLxns = PlayerSnapshotHistoryTable.recordIfChanged(
            openId = "openid-1",
            game = PlayerSnapshotHistoryTable.GAME_MAIMAI,
            prober = PlayerSnapshotHistoryTable.PROBER_LXNS,
            rating = 15000,
            nickname = "Alice",
            avatar = 101,
            plate = 202,
            ts = 200
        )
        assertEquals(true, changed1)
        assertEquals(false, changedDup)
        assertEquals(true, changedLxns)

        PlayerSnapshotHistoryTable.clearCache()
        PlayerSnapshotHistoryTable.warmUp(PlayerSnapshotHistoryTable.GAME_MAIMAI)
        val changedAfterWarmUp = PlayerSnapshotHistoryTable.recordIfChanged(
            openId = "openid-1",
            game = PlayerSnapshotHistoryTable.GAME_MAIMAI,
            prober = PlayerSnapshotHistoryTable.PROBER_DIVING_FISH,
            rating = 15000,
            nickname = "Alice",
            avatar = 101,
            plate = 202,
            ts = 250
        )
        val changedCollectible = PlayerSnapshotHistoryTable.recordIfChanged(
            openId = "openid-1",
            game = PlayerSnapshotHistoryTable.GAME_MAIMAI,
            prober = PlayerSnapshotHistoryTable.PROBER_DIVING_FISH,
            rating = 15000,
            nickname = "Alice",
            avatar = 102,
            plate = 202,
            ts = 260
        )
        assertEquals(false, changedAfterWarmUp)
        assertEquals(true, changedCollectible)

        QueryEventHistoryTable.record(
            openId = "openid-1",
            game = PlayerSnapshotHistoryTable.GAME_MAIMAI,
            prober = PlayerSnapshotHistoryTable.PROBER_DIVING_FISH,
            queryType = QueryEventHistoryTable.TYPE_RATING,
            ts = 300
        )
        val eventCount = newSuspendedTransaction {
            QueryEventHistoryTable.selectAll().where {
                QueryEventHistoryTable.userId eq uid1
            }.count()
        }
        assertEquals(1L, eventCount)
    }
}