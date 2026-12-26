package net.ankio.auto.http.api

import kotlinx.coroutines.runBlocking
import org.ezbook.server.testing.CoreTestBase
import org.ezbook.server.constant.*
import org.ezbook.server.tools.BillExportSignal
import org.ezbook.server.intent.BillInfoIntent
import org.ezbook.server.db.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Calendar

class BillOperationsTest : CoreTestBase() {
    private fun at(day: Int, hour: Int = 12) = Calendar.getInstance().apply {
        clear()
        set(2026, 9, day, hour, 0, 0)
    }.timeInMillis

    private suspend fun seed(): List<Long> {
        val parent = BillAPI.put(BillInfoModel(type = BillType.Expend, money = 23.456, time = at(15),
            shopName = "星巴克", cateName = "餐饮", accountNameFrom = "微信", state = BillState.Wait2Edit))
        return listOf(
            parent,
            BillAPI.put(BillInfoModel(type = BillType.Expend, money = 10.0, time = at(15, 18),
                shopName = "地铁", cateName = "交通", state = BillState.Edited)),
            BillAPI.put(BillInfoModel(type = BillType.Income, money = 1000.0, time = at(10),
                shopName = "公司", cateName = "工资", state = BillState.Synced)),
            BillAPI.put(BillInfoModel(type = BillType.Expend, money = 5.0, time = at(16),
                shopName = "便利店", state = BillState.Edited, groupId = parent)),
        )
    }

    @Test fun roundsAndUpdatesSameRow() = runBlocking<Unit> {
        val id = seed().first()
        val bill = BillAPI.get(id)!!
        assertEquals(23.46, bill.money, 0.0)
        assertEquals(id, BillAPI.put(bill.copy(remark = "和同事")))
        assertEquals("和同事", BillAPI.get(id)!!.remark)
        assertEquals(3, BillAPI.range(0, Long.MAX_VALUE).size) // 子账单不重复计入区间
    }

    @Test fun groupsByDayFiltersStatesKeywordsAndChildren() = runBlocking<Unit> {
        val ids = seed()
        val all = BillAPI.listGrouped(mutableListOf(), 2026, 10)
        assertEquals(listOf("2026-10-15", "2026-10-10"), all.map { it.date })
        assertEquals(listOf(ids[1], ids[0]), all[0].bills.map { it.id })
        assertEquals(1, BillAPI.listGrouped(mutableListOf("Edited")).size)
        assertEquals(2, BillAPI.listGrouped(mutableListOf(" Edited, , Synced ")).size)
        assertEquals(2, BillAPI.listGrouped(mutableListOf(" , ")).size)
        for (term in listOf("星巴克", "微信", "餐饮")) {
            assertEquals(ids[0], BillAPI.listGrouped(mutableListOf(), keyword = term).single().bills.single().id)
        }
        assertTrue(BillAPI.listGrouped(mutableListOf(), 2026, 11).isEmpty())
        assertEquals(ids[3], BillAPI.getBillByGroup(ids[0]).single().id)
        BillAPI.unGroup(ids[3])
        assertEquals(-1L, BillAPI.get(ids[3])!!.groupId)
        BillAPI.remove(ids[0])
        assertNull(BillAPI.get(ids[0]))
        BillAPI.clear()
        assertTrue(BillAPI.range(0, Long.MAX_VALUE).isEmpty())
    }

    @Test fun nextMonthMidnightIsGroupedExactlyOnceButRangeRemainsInclusive() = runBlocking<Unit> {
        val midnight = Calendar.getInstance().apply { clear(); set(2026, 10, 1, 0, 0, 0) }.timeInMillis
        for ((index, value) in listOf(1.0, 2.0, 4.0).withIndex()) {
            BillAPI.put(BillInfoModel(type = BillType.Expend, time = midnight + index - 1,
                money = value, state = BillState.Edited))
        }
        suspend fun amounts(month: Int) = BillAPI.listGrouped(mutableListOf(), 2026, month)
            .flatMap { it.bills }.map { it.money }
        assertEquals(listOf(1.0), amounts(10))
        assertEquals(listOf(4.0, 2.0), amounts(11))
        assertEquals(1.0, BillAPI.getMonthlyStats(2026, 10)!!.getValue("expense"), 0.0)
        assertEquals(6.0, BillAPI.getMonthlyStats(2026, 11)!!.getValue("expense"), 0.0)
        assertEquals(2.0, BillAPI.range(midnight, midnight).single().money, 0.0)
    }

    @Test fun syncStatusEditAndExport() = runBlocking<Unit> {
        val ids = seed()
        assertTrue(BillAPI.sync().any { it.id == ids[1] })
        BillAPI.status(ids[1], true)
        assertEquals(BillState.Synced, BillAPI.get(ids[1])!!.state)
        BillAPI.status(ids[1], false)
        assertEquals(BillState.Edited, BillAPI.get(ids[1])!!.state)
        assertEquals(ids[0], BillAPI.edit().single().id)
        assertTrue(BillAPI.exportList(BillState.Synced, 5, 1).isFailure)
        assertEquals(ids[2], BillAPI.exportList(BillState.Synced, 0, Long.MAX_VALUE).getOrThrow().single().id)
    }

    @Test fun monthlyStatsAndSummary() = runBlocking<Unit> {
        seed()
        val stats = BillAPI.getMonthlyStats(2026, 10)!!
        assertEquals(1000.0, stats.getValue("income"), 0.01)
        assertTrue(stats.getValue("expense") >= 33.45)
        val summary = BillAPI.summary(at(1), at(31), "本月").toString()
        assertTrue(summary, summary.contains("星巴克") || summary.contains("餐饮"))
    }

    @Test fun pendingBillsAreReplacedPerType() = runBlocking<Unit> {
        val key = "setting_hash_bill"
        fun item(remote: String) = BookBillModel().apply { remoteId = remote; remoteBookId = "b" }
        db.bookBillDao().put(arrayListOf(item("r1"), item("r2")), key)
        SettingAPI.set(key, "m")
        assertEquals(2, db.bookBillDao().list(key).size)
        assertEquals("m", SettingAPI.get(key, ""))
        db.bookBillDao().put(arrayListOf(item("r3")), key)
        SettingAPI.set(key, "n")
        assertEquals("r3", db.bookBillDao().list(key).single().remoteId)
        assertEquals("n", SettingAPI.get(key, ""))
    }
    @Test fun deletedRowsAreNotRecreatedAndInvalidAmountsNeverCommit() = runBlocking<Unit> {
        for (amount in listOf(0.0, -1.0, 0.004, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertEquals(0L, BillAPI.put(BillInfoModel(money = amount)))
        }
        val id = BillAPI.put(BillInfoModel(money = 0.005))
        val stale = BillAPI.get(id)!!
        assertEquals(0.01, stale.money, 0.0)
        assertTrue(BillAPI.removeConfirmed(id))
        assertFalse(BillAPI.removeConfirmed(id))
        assertEquals(0L, BillAPI.put(stale))
        assertNull(BillAPI.get(id))
    }

    @Test fun ungroupUsesIndependentLinkAndDaySnapshotIsHalfOpen() = runBlocking<Unit> {
        suspend fun put(time: Long, state: BillState, parent: Long = -1) =
            BillAPI.put(BillInfoModel(time = time, state = state, groupId = parent, money = 1.0))
        val parent = put(10, BillState.Synced)
        val child = put(10, BillState.Synced, parent)
        val edited = put(11, BillState.Edited)
        val confirmed = put(12, BillState.Synced, parent)
        put(12, BillState.Synced, parent)
        put(13, BillState.Wait2Edit)
        db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = confirmed, action = "add_bill",
            remoteBillId = "r"))
        BillAPI.unGroup(child)
        BillAPI.unGroup(confirmed)
        BillAPI.unGroup(edited)
        assertEquals(BillState.Wait2Edit, BillAPI.get(child)!!.state)
        assertEquals(BillState.Synced, BillAPI.get(confirmed)!!.state)
        assertEquals(listOf(edited), BillAPI.syncResult().getOrThrow().map { it.id })
        assertEquals(listOf(parent, child, edited, confirmed), BillAPI.exportDaySnapshot(10, 13).getOrThrow().map { it.id })
        assertTrue(BillAPI.exportDaySnapshot(13, 10).isFailure)
    }

    @Test fun sqlFailuresAreDistinguishableFromAnEmptyQueueOrSuccessfulDelete() = runBlocking<Unit> {
        val id = BillAPI.put(BillInfoModel(money = 1.0))
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER reject_remove BEFORE DELETE ON BillInfoModel BEGIN SELECT RAISE(ABORT,'synthetic'); END")
        assertFalse(BillAPI.removeConfirmed(id))
        assertTrue(runCatching { BillAPI.remove(id) }.isFailure)
        assertNotNull(BillAPI.get(id))
        sql.execSQL("ALTER TABLE BillInfoModel RENAME TO OfflineBillInfoModel")
        assertTrue(runCatching { BillAPI.sync() }.isFailure)
        assertTrue(BillAPI.syncResult().isFailure)
        assertTrue(BillAPI.exportDaySnapshot(0, 1).isFailure)
        assertFalse(BillAPI.removeConfirmed(id))
    }

    @Test fun schedulerFailureCannotTurnACommittedSaveIntoASecondInsert() = runBlocking<Unit> {
        BillExportSignal.register { error("private-export-trigger") }
        try {
            val id = BillAPI.put(BillInfoModel(money = 12.0, state = BillState.Edited))
            assertTrue(id > 0L)
            assertTrue(BillAPI.confirmSync(BillAPI.get(id)!!))
            assertEquals(id, BillAPI.range(0L, Long.MAX_VALUE).single().id)
            assertEquals(BillState.Synced, BillAPI.get(id)?.state)
            assertFalse(org.robolectric.shadows.ShadowLog.getLogsForTag("BillExportSignal")
                .any { it.msg.contains("private-export-trigger") })
        } finally {
            BillExportSignal.register(null)
        }
    }

    @Test fun uncommittedAndBufferAreOrderedParentsWithInclusiveCutoffAndOldFailures() = runBlocking<Unit> {
        suspend fun put(time: Long, state: BillState, group: Long = -1L) =
            BillAPI.put(BillInfoModel(time = time, state = state, groupId = group, money = 10.0))
        val older = put(1, BillState.Wait2Edit)
        val pending = put(2, BillState.Edited)
        val sameTime = put(2, BillState.Wait2Edit)
        put(7, BillState.Edited, pending)
        val failed = put(3, BillState.Synced)
        BillAPI.setSyncError(failed, "需重新连接")
        put(4, BillState.Synced)
        val edge = put(5, BillState.Synced)
        val recent = put(6, BillState.Synced)
        val queue = listOf(sameTime, pending, older)
        assertEquals(queue, BillAPI.uncommitted().map { it.id })
        assertEquals(listOf(recent, edge, failed) + queue, BillAPI.bufferBills(5).map { it.id })
        BillAPI.status(failed, true)
        assertEquals("", BillAPI.get(failed)!!.syncError)
        assertEquals(listOf(recent, edge) + queue, BillAPI.bufferBills(5).map { it.id })
    }

    @Test fun snapshotAndSyncPreserveSourcesAndClearErrorsOnlyOnSuccess() = runBlocking<Unit> {
        val draft = BillInfoModel(time = 10, money = 1.234, appDataId = 7, syncError = "连接失败")
        val id = BillAPI.put(draft)
        val child = BillAPI.put(draft.copy(groupId = id, appDataId = 8))
        assertEquals(BillAPI.snapshot(draft.copy(id = id)), BillAPI.get(id))
        val event = BillInfoIntent(BillAPI.get(child)!!, "test", BillAPI.get(id))
        val parsed = BillInfoIntent.parse(event.toIntent())!!
        assertEquals(event.billInfoModel, parsed.billInfoModel)
        assertEquals(event.parent, parsed.parent)
        assertTrue(BillAPI.queueForSync(BillAPI.get(id)!!))
        val sent = BillAPI.get(id)!!
        assertEquals("连接失败", sent.syncError)
        BillAPI.setSyncError(id, "请求超时")
        assertFalse(BillAPI.confirmSync(sent))
        assertTrue(BillAPI.confirmSync(BillAPI.get(id)!!))
        for ((key, source) in listOf(id to 7L, child to 8L)) {
            val saved = BillAPI.get(key)!!
            assertEquals("", saved.syncError)
            assertEquals(source, saved.appDataId)
            assertEquals(BillState.Synced, saved.state)
        }
    }
}
