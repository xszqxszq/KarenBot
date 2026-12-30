package xyz.xszq.bot.chunithm.database

import xyz.xszq.bot.chunithm.music.ChainStatus
import xyz.xszq.bot.chunithm.music.ComboStatus
import kotlin.test.Test
import kotlin.test.assertEquals

class ChunithmRecordHistoryTableTest {
    @Test
    fun shouldPackAndUnpackFlags() {
        val defaultFlags = ChunithmRecordHistoryTable.packFlags()
        assertEquals(0.toByte(), defaultFlags)
        assertEquals(ComboStatus.None, ChunithmRecordHistoryTable.unpackCombo(defaultFlags))
        assertEquals(ChainStatus.None, ChunithmRecordHistoryTable.unpackChain(defaultFlags))
        assertEquals("", ChunithmRecordHistoryTable.unpackClear(defaultFlags))

        val packed = ChunithmRecordHistoryTable.packFlags(
            combo = ComboStatus.AllJusticeCritical,
            chain = ChainStatus.Platinum,
            clear = "absolute"
        )
        assertEquals(ComboStatus.AllJusticeCritical, ChunithmRecordHistoryTable.unpackCombo(packed))
        assertEquals(ChainStatus.Platinum, ChunithmRecordHistoryTable.unpackChain(packed))
        assertEquals("absolute", ChunithmRecordHistoryTable.unpackClear(packed))
    }
}