package org.ezbook.server.refund

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.yimu.FakeYiMuMcpServer
import org.ezbook.server.ledger.yimu.seedBinding
import org.ezbook.server.ledger.yimu.YiMuMcpClient
import org.ezbook.server.ledger.yimu.parseTime
import org.ezbook.server.ledger.yimu.str
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class RefundCandidateFinderTest : CoreTestBase() {
    private val time = parseTime("2026-06-01 12:00")!!
    private val refund = BillInfoModel(type = BillType.IncomeRefund, time = time, money = 25.0, accountNameFrom = "钱包")
    private val original = ExternalBillModel(source = "yimu_mcp", remoteId = "secret-origin",
        time = time - 500, money = 25.0, type = "expense")

    @Test fun extendsOnlyWhenNoValidExpenseInThirtyDays() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            server.respond = { _, args ->
                if (args.str("start_date") == "2026-05-02") """{"bills":[]}"""
                else """{"bills":[{"bill_id":"march","type":"expense","amount":26,"time":"2026-03-19 12:30"}]}"""
            }
            assertEquals("march", RefundCandidateFinder(YiMuMcpClient(server.config())).find(refund).single().remoteId)
            assertEquals(listOf("2026-05-02", "2026-03-03"), server.calls.map { it.second.str("start_date") })
            assertTrue(server.calls.all { it.second.str("type") == "expense" && it.second.str("end_date") == "2026-06-01" })
        }
    }

    @Test fun authoritativeWindowNeverReintroducesDeletedBillsEvenIfExpansionFails() = runBlocking<Unit> {
        db.externalBillDao().insert(original)
        db.externalBillDao().insert(original.copy(remoteId = "older", time = time - 45 * 86_400_000L))
        FakeYiMuMcpServer().use { fake ->
            fake.config().seedBinding()
            val finder = RefundCandidateFinder(YiMuMcpClient(fake.config()))
            fake.respond = { _, _ -> """{"bills":[]}""" }
            assertTrue(finder.find(refund).isEmpty())
            fake.respond = { _, params ->
                if (params.str("start_date") == "2026-05-02") """{"bills":[]}""" else """{"success":false}"""
            }
            assertEquals(listOf("older"), finder.find(refund).map { it.remoteId })
        }
    }

    @Test fun expansionFailureHonorsCoveredCalendarDayAndIdsMovedIntoFirstWindow() = runBlocking<Unit> {
        val day = 86_400_000L
        val start = time - 30 * day
        val dao = db.externalBillDao()
        dao.insert(original.copy(remoteId = "missing", time = start - 1))
        dao.insert(original.copy(remoteId = "moved", time = time - 45 * day))
        dao.insert(original.copy(remoteId = "older", time = time - 60 * day))
        FakeYiMuMcpServer().use { fake ->
            fake.config().seedBinding()
            fake.respond = { _, params ->
                if (params.str("start_date") == "2026-05-02") """
                    {"bills":[
                        {"bill_id":"moved","type":"expense","amount":25,"refunded_amount":25,"time":"2026-05-30"},
                        {"bill_id":"firstDay","type":"expense","amount":25,"time":"2026-05-02 10:00"}
                    ]}
                """ else """{"success":false}"""
            }
            val found = RefundCandidateFinder(YiMuMcpClient(fake.config())).find(refund)
            assertEquals(setOf("firstDay", "older"), found.map { it.remoteId }.toSet())
        }
    }

    @Test fun offlineMirrorFiltersBalanceTimeAndExclusionsBeforeRanking() = runBlocking<Unit> {
        val rows = listOf(original, original.copy(remoteId = "late", time = time + 1),
            original.copy(remoteId = "excluded", isExcluded = true), original.copy(remoteId = "over", refundedAmount = 0.01),
            original.copy(remoteId = "income", type = "income"), original.copy(remoteId = "older", time = time - 91 * 86400000L),
            original.copy(remoteId = "file", source = "yimu_file", money = 40.0, account = "钱包"))
        rows.forEach { db.externalBillDao().insert(it) }
        FakeYiMuMcpServer().use { fake ->
            fake.config().copy(token = "wrong").seedBinding()
            val finder = RefundCandidateFinder(YiMuMcpClient(fake.config().copy(token = "wrong")))
            assertEquals(listOf("secret-origin"), finder.find(refund).map { it.remoteId })
        }
    }

    @Test fun topTwelveAndNoSecretOrPersistentIdsInPrompt() = runBlocking<Unit> {
        db.settingDao().set(Setting.FEATURE_AI_AVAILABLE, "true")
        org.ezbook.server.runtime.CoreRuntime.setApiKeyProvider { "private-key" }
        val config = org.ezbook.server.ledger.yimu.YiMuMcpConfig(token = "mcp-secret")
        repeat(20) {
            db.externalBillDao().insert(original.copy(remoteId = "remote-$it", remark = "商户 6222123456789999 (#remote-$it)",
                account = "卡 1234-5678-9101-1213", time = time - it))
        }
        val rows = RefundCandidateFinder().find(refund)
        assertEquals(12, rows.size)
        var sent = ""
        val decision = RefundMatchTool { _, payload ->
            sent = payload
            """{"candidateIndex":1,"confidence":0.89,"matchType":"full","reason":"同一商户"}"""
        }.match(refund.copy(shopName = "Bearer secret-text", remark = "private-key mcp-secret"), rows, config)
        assertEquals(RefundTier.HIGH, decision.tier)
        assertEquals(1, JsonParser.parseString(sent).asJsonObject["candidates"].asJsonArray[0].asJsonObject["index"].asInt)
        listOf("remote-", "622212", "1234-", "private-key", "mcp-secret", "secret-text", "remoteId").forEach {
            assertFalse(it, it in sent)
        }
        assertEquals("suggested", db.refundMatchDao().byId(decision.matchId)?.status)
        val offline = RefundMatchTool { _, _ -> error("offline") }.match(refund, rows, config)
        assertEquals(RefundTier.LOW, offline.tier)
        assertEquals(rows, offline.candidates)
    }

    @Test fun importedFileCannotResurrectFullyRefundedExpenseInEitherWindow() = runBlocking<Unit> {
        val dao = db.externalBillDao()
        dao.insert(original.copy(refundedAmount = original.money))
        dao.insert(original.copy(source = "yimu_file"))
        dao.insert(original.copy(source = "yimu_file", remoteId = "virtual",
            time = time - 45 * 86_400_000L))
        assertTrue(RefundCandidateFinder().find(refund).isEmpty())
    }
}
