package org.ezbook.server.analysis

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.BillAPI
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.testing.CoreTestBase
import org.ezbook.server.db.model.baseAmountOrNull
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class FinancialProjectionTest : CoreTestBase() {
    private val now = LocalDate.of(2026, 9, 12).atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val usd = """{"code":"USD","baseCurrency":"CNY","rate":7.0}"""
    private val missing = """{"code":"USD","baseCurrency":"CNY","rate":0.0}"""

    @Test fun localProjectionUsesRateAndDoesNotInventParity() = runBlocking<Unit> {
        val foreign = BillInfoModel(type = BillType.Expend, time = now, money = 10.0, currency = usd, cateName = "交通")
        for (currency in listOf(missing, "USD", "{}", """{"code":"USD"}""", "broken")) {
            assertNull(foreign.copy(currency = currency).baseAmountOrNull())
        }
        assertEquals(70.0, foreign.baseAmountOrNull()!!, 0.0)
        assertEquals(70.0, foreign.baseAmountOrNull("CNY")!!, 0.0)
        assertNull(foreign.baseAmountOrNull("EUR"))
        assertNull(foreign.copy(currency = "CNY").baseAmountOrNull("EUR"))
        assertEquals(10.0, foreign.copy(currency = "EUR").baseAmountOrNull("EUR")!!, 0.0)
        val dao = db.billInfoDao()
        dao.insert(foreign)
        dao.insert(foreign.copy(money = 10.0, currency = "CNY"))
        dao.insert(foreign.copy(type = BillType.Income))
        dao.insert(foreign.copy(currency = missing))
        dao.insert(foreign.copy(currency = missing, flag = 1))
        dao.insert(foreign.copy(groupId = 77))
        val totals = BillAPI.getMonthlyStats(2026, 9)!!
        assertEquals(mapOf("income" to 70.0, "expense" to 80.0, "missingRateCount" to 1.0), totals)
        val summary = SummaryService.getPeriodData(now, now)
        assertEquals(80.0, summary.expense, 0.0)
        assertEquals(70.0, summary.income, 0.0)
        assertEquals(1, summary.missingRateCount)
        assertEquals(3, summary.bills.size)
        assertEquals(10.0, dao.getBillsByTimeRange(now, now).first().money, 0.0)
        val page = StatisticsService.buildSummaryForWebView(now, now, "本日")
        assertEquals(1, (page["basicStats"] as Map<*, *>)["missingRateCount"])
        assertEquals(listOf(80.0), (page["trend"] as Map<*, *>)["expenses"])
    }

    @Test fun refundsUseNetTotalsAndGrossSharesIncludingCategoriesMergedByName() = runBlocking<Unit> {
        val base = BillInfoModel(type = BillType.Expend, time = now, money = 30.0, cateName = "日常 - 出行")
        val dao = db.billInfoDao()
        dao.insert(base)
        dao.insert(base.copy(cateName = "旅游 - 出行", money = 10.0, currency = usd))
        dao.insert(base.copy(type = BillType.IncomeRefund, money = 80.0))
        val page = StatisticsService.buildSummaryForWebView(now, now, "今日")
        assertEquals(20.0, (page["basicStats"] as Map<*, *>)["totalExpense"])
        val category = (page["expenseByCategory"] as List<*>).single() as Map<*, *>
        assertEquals("出行", category["category"])
        assertEquals(2, category["count"])
        assertEquals(100.0, category["percentage"])
        val weekend = (page["insights"] as Map<*, *>)["weekend"] as Map<*, *>
        assertEquals(100.0, weekend["ratio"])
        val summary = JsonParser.parseString(SummaryService.generateSummary(now, now, "今日")).asJsonObject
        assertEquals(20.0, summary["basicStats"].asJsonObject["totalExpense"].asDouble, 0.0)
        assertEquals(100.0, summary["expenseByCategory"].asJsonArray.single().asJsonObject["percentage"].asDouble, 0.0)
    }

    @Test fun onlyMissingRatesAreReportedAndInvertedIntervalsAreRejected() = runBlocking<Unit> {
        db.billInfoDao().insert(BillInfoModel(type = BillType.Expend, time = now, money = 10.0, currency = missing))
        val summary = JsonParser.parseString(SummaryService.generateSummary(now, now, "今日")).asJsonObject
        assertEquals(1, summary["basicStats"].asJsonObject["missingRateCount"].asInt)
        assertTrue(runCatching { SummaryPeriod(2, 1) }.isFailure)
        assertTrue(runCatching { SummaryService.getPeriodData(2, 1) }.isFailure)
        assertNull(BillAPI.summary(2, 1, "错误区间"))
    }

    @Test fun minimumIntegerHashIsAValidWordCloudKey() = runBlocking<Unit> {
        val name = "polygenelubricants"
        assertEquals(Int.MIN_VALUE, name.hashCode())
        db.billInfoDao().insert(BillInfoModel(type = BillType.Expend, time = now, money = 30.0, cateName = name))
        val page = StatisticsService.buildSummaryForWebView(now, now, "test")
        assertTrue(page["wordCloud"].toString().contains(name))
    }
}
