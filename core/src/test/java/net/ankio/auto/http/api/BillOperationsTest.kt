package net.ankio.auto.http.api

import kotlinx.coroutines.runBlocking
import org.ezbook.server.testing.CoreTestBase
import org.ezbook.server.constant.*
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
        BookBillAPI.put(arrayListOf(item("r1"), item("r2")), "m", key)
        assertEquals(2, BookBillAPI.list(key).size)
        assertEquals("m", SettingAPI.get(key, ""))
        BookBillAPI.put(arrayListOf(item("r3")), "n", key)
        assertEquals("r3", BookBillAPI.list(key).single().remoteId)
        assertEquals("n", SettingAPI.get(key, ""))
    }
}
