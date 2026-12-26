package org.ezbook.server.refund

import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.yimu.FakeYiMuMcpServer

import org.ezbook.server.ledger.yimu.args
import org.ezbook.server.ledger.yimu.mergeRemote
import org.ezbook.server.ledger.yimu.str
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class RefundExecutorTest : CoreTestBase() {
    private val origin = ExternalBillModel(source = "yimu_mcp", remoteId = "O1", money = 60.0, time = 1700000000000,
        type = "expense", bookName = "家庭", remark = "午餐", tagsJson = """["已有"]""")
    private val refund = BillInfoModel(id = 11, money = 24.51, type = BillType.IncomeRefund, time = origin.time + 1000,
        accountNameFrom = "钱包", extendData = origin.remoteId)

    private suspend fun balance() = db.externalBillDao().find(origin.source, origin.remoteId)!!.refundedAmount

    @Test fun strategyBRecordsOnlyTheIncomeLinkAndDoesNotRepeatAppliedRefunds() = runBlocking<Unit> {
        db.externalBillDao().insert(origin.copy(refundedAmount = 1.0))
        FakeYiMuMcpServer().use { fake ->
            fake.refundOrigin = origin.copy(refundedAmount = 1.0)
            val config = fake.config()
            repeat(2) { assertTrue(YiMuMcpAPI.executeRefund(refund, config).success) }
            assertEquals(listOf("query_bills", "set_bill_tags", "add_bill"), fake.calls.map { it.first })
            assertEquals("部分退款", fake.last("set_bill_tags")["add"].asJsonArray[0].asString)
            assertTrue(fake.last("set_bill_tags")["create_tags"].asBoolean)
            val add = fake.last("add_bill")
            assertEquals("其他", add.str("category"))
            assertEquals("家庭", add.str("book"))
            assertEquals("钱包", add.str("account"))
            assertTrue(add.str("remark").contains("(#O1)"))
            assertEquals("退款", add["tags"].asJsonArray[0].asString)
            val match = db.refundMatchDao().byLocalBill(refund.id).single()
            assertEquals("applied", match.status)
            assertEquals("[]", match.writeLogIdsJson)
            assertEquals(25.51, balance(), 0.0001)
            val link = db.mcpWriteAuditDao().byLocalBill(refund.id).single()
            assertEquals("add_bill", link.action)
            assertTrue(link.remoteBillId.isNotEmpty() && link.writeLogId.isEmpty())
        }
    }

    @Test fun tagRejectionCanBeRetriedWithoutUnlinkingAnything() = runBlocking<Unit> {
        db.externalBillDao().insert(origin)
        FakeYiMuMcpServer().use { fake ->
            fake.refundOrigin = origin
            fake.nextToolResponse = """{"ok":false,"message":"拒绝"}"""
            val failed = YiMuMcpAPI.executeRefund(refund, fake.config())
            assertFalse(failed.success)
            assertTrue(failed.reason.isNotBlank())
            assertEquals("failed", db.refundMatchDao().byLocalBill(refund.id).single().status)
            assertEquals(0.0, balance(), 0.001)
            assertTrue(YiMuMcpAPI.executeRefund(refund, fake.config()).success)
            assertEquals(listOf("query_bills", "set_bill_tags", "query_bills", "set_bill_tags", "add_bill"),
                fake.calls.map { it.first })
            assertEquals("applied", db.refundMatchDao().byLocalBill(refund.id).single().status)
        }
    }

    @Test fun conflictingRefundIncomeTargetsCanRetryOnlyIncome() =
        conflictingRefundIncome(""""after":{"id":"B"}""")

    @Test fun pendingRefundIncomeNeverConfirmsTheRefund() =
        conflictingRefundIncome(""""status":"pending"""")

    @Test fun partiallyFailedRefundIncomeCannotBeMarkedAsApplied() =
        conflictingRefundIncome(""""failed_count":1""")

    private fun conflictingRefundIncome(fields: String) = runBlocking<Unit> {
        db.externalBillDao().insert(origin)
        FakeYiMuMcpServer().use { fake ->
            val config = fake.config()

            fake.refundOrigin = origin
            fake.respond = { tool, _ ->
                if (tool == "add_bill") """{"success":true,"write_log_id":"W","bill_id":"A",$fields}"""
                else null
            }
            suspend fun send() = YiMuMcpAPI.executeRefund(refund, config) { error("unexpected URI") }
            val result = send()
            assertFalse(result.success)
            assertTrue(result.reason.isNotBlank())
            assertTrue(db.mcpWriteAuditDao().list().isEmpty())
            assertEquals("confirmed", db.refundMatchDao().byLocalBill(refund.id).single().status)
            assertEquals(0.0, balance(), 0.001)
            fake.respond = null
            assertTrue(send().success)
            assertEquals(1, fake.calls.count { it.first == "set_bill_tags" })
            assertEquals(2, fake.calls.count { it.first == "add_bill" })
            assertEquals(24.51, balance(), 0.001)
        }
    }

    @Test fun stepTwoRejectionResumesWithIncomeEvenAfterOfflineAttempt() = runBlocking<Unit> {
        db.externalBillDao().insert(origin)
        FakeYiMuMcpServer().use { fake ->
            fake.refundOrigin = origin
            fake.failWrite = true
            val cfg = fake.config()
            assertFalse(YiMuMcpAPI.executeRefund(refund, cfg).success)
            assertFalse(YiMuMcpAPI.executeRefund(refund, cfg.copy(enabled = false)) { error("URI") }.success)
            assertEquals(0.0, balance(), 0.001)
            fake.failWrite = false
            fake.refundOrigin = origin.copy(tagsJson = """["已有","部分退款"]""")
            assertTrue(YiMuMcpAPI.executeRefund(refund, cfg.copy(refundStrategy = "strategy_a")).success)
            assertEquals(listOf("query_bills", "set_bill_tags", "add_bill", "query_bills", "add_bill"),
                fake.calls.map { it.first })
            assertEquals(24.51, balance(), 0.001)
        }
    }

    @Test fun strategyAPartialChangesOnlyAmountRemarkThenAddsTag() = runBlocking<Unit> {
        db.externalBillDao().insert(origin)
        FakeYiMuMcpServer().use { fake ->
            fake.refundOrigin = origin
            val config = fake.config().copy(refundStrategy = "strategy_a")
            assertTrue(YiMuMcpAPI.executeRefund(refund, config).success)
            assertEquals(listOf("query_bills", "update_bill", "set_bill_tags"), fake.calls.map { it.first })
            val patch = fake.last("update_bill")
            assertEquals(setOf("amount", "remark", "id"), patch.keySet())
            assertEquals("午餐 [部分退款¥24.51]", patch.str("remark"))
            assertEquals("35.49", patch.str("amount"))
            assertEquals(24.51, balance(), 0.001)
            val pulled = origin.copy(money = 35.49).mergeRemote(db.externalBillDao().find(origin.source, "O1"))
            assertEquals(60.0, pulled!!.money, 0.001)
            assertFalse(YiMuMcpAPI.executeRefund(refund.copy(id = 20, money = 36.0), config).success)
            assertEquals(3, fake.calls.size)
            assertEquals(1, fake.calls.count { it.first == "query_bills" })
        }
    }

    @Test fun strategyADeletesFullOrFallsBackToBOnRefusal() = runBlocking<Unit> {
        db.externalBillDao().insert(origin)
        db.categoryDao().insert(CategoryModel().apply { name = "已退"; type = BillType.Income })
        FakeYiMuMcpServer().use { fake ->
            fake.refundOrigin = origin
            val config = fake.config().copy(refundStrategy = "strategy_a", refundCategory = "已退")
            val full = refund.copy(money = 60.0)
            assertTrue(YiMuMcpAPI.executeRefund(full, config).success)
            assertEquals(listOf("query_bills", "delete_bill"), fake.calls.map { it.first })
            assertNull(db.externalBillDao().find(origin.source, origin.remoteId))
            val other = origin.copy(remoteId = "O2")
            db.externalBillDao().insert(other)
            fake.refundOrigin = other
            fake.nextToolResponse = """{"success":false,"error":"附件不可删除"}"""
            assertTrue(YiMuMcpAPI.executeRefund(full.copy(id = 12, extendData = other.remoteId), config).success)
            assertEquals(listOf("delete_bill", "set_bill_tags", "add_bill"), fake.calls.takeLast(3).map { it.first })
            assertEquals("已退款", fake.last("set_bill_tags")["add"].asJsonArray[0].asString)
            assertEquals("已退", fake.last("add_bill").str("category"))
            val recorded = db.refundMatchDao().byLocalBill(12).single()
            assertEquals(RefundExecutor.B, recorded.strategy)
            assertTrue(recorded.reason.contains("回退"))
        }
    }

    @Test fun switchingAfterRefundIncomeCannotEraseTheGrossExpense() = runBlocking<Unit> {
        db.externalBillDao().insert(origin)
        FakeYiMuMcpServer().use { fake ->
            fake.refundOrigin = origin
            val config = fake.config()
            assertTrue(YiMuMcpAPI.executeRefund(refund.copy(money = 20.0), config).success)
            fake.refundOrigin = origin.copy(tagsJson = """["已有","部分退款"]""")
            assertTrue(YiMuMcpAPI.executeRefund(refund.copy(id = 12, money = 40.0),
                config.copy(refundStrategy = "strategy_a")).success)
            assertFalse(fake.calls.any { it.first == "delete_bill" })
            assertEquals(60.0, fake.calls.filter { it.first == "add_bill" }.sumOf { it.second["amount"].asDouble }, 0.001)
            assertEquals(RefundExecutor.B, db.refundMatchDao().byLocalBill(12).single().strategy)
            assertEquals(60.0, balance(), 0.001)
        }
    }

    @Test fun oldQueryCannotCreditAnAdjustmentTwice() = runBlocking<Unit> {
        db.externalBillDao().insert(origin)
        FakeYiMuMcpServer().use { fake ->
            fake.refundOrigin = origin
            val config = fake.config().copy(refundStrategy = "strategy_a")
            val started = System.currentTimeMillis()
            assertTrue(YiMuMcpAPI.executeRefund(refund, config).success)
            val pipe = org.ezbook.server.ledger.yimu.YiMuReviewPipeline(
                org.ezbook.server.ledger.yimu.YiMuMcpClient(config)
            ) { org.ezbook.server.ledger.yimu.ReviewSuggestion() }
            pipe.process(origin, started)
            pipe.process(origin)
            assertEquals(60.0, db.externalBillDao().find(origin.source, "O1")!!.money, 0.001)
            val over = refund.copy(id = 12, money = 50.0)
            assertTrue(RefundCandidateFinder().find(over).isEmpty())
            assertFalse(YiMuMcpAPI.executeRefund(over, config).success)
        }
    }

    @Test fun failedTagAfterAmountChangeOnlyRetriesTheTag() = runBlocking<Unit> {
        db.externalBillDao().insert(origin)
        FakeYiMuMcpServer().use { fake ->
            fake.refundOrigin = origin
            val config = fake.config().copy(refundStrategy = "strategy_a")
            fake.respond = { tool, _ -> when (tool) {
                "set_bill_tags" -> """{"success":false,"message":"权限不足"}"""
                "query_bills" -> """{"bills":[{"id":"O1","type":"expense","amount":35.49,"time":${origin.time}}]}"""
                else -> null
            } }
            assertFalse(YiMuMcpAPI.executeRefund(refund, config).success)
            YiMuMcpAPI.refundCandidates(refund, config)
            assertEquals("confirmed", db.refundMatchDao().byLocalBill(refund.id).single().status)
            assertEquals(60.0, db.externalBillDao().find(origin.source, "O1")!!.money, 0.001)
            assertEquals(0.0, balance(), 0.001)
            fake.refundOrigin = origin.copy(money = 35.49, remark = fake.last("update_bill").str("remark"))
            fake.respond = null
            assertTrue(YiMuMcpAPI.executeRefund(refund, config).success)
            assertEquals(1, fake.calls.count { it.first == "update_bill" })
            assertEquals(2, fake.calls.count { it.first == "set_bill_tags" })
            assertEquals(24.51, balance(), 0.001)
        }
    }

    @Test fun offlineSelectionCannotBecomeIncomeButUnlinkedRefundCan() = runBlocking<Unit> {
        db.externalBillDao().insert(origin)
        FakeYiMuMcpServer().use { fake ->
            fake.refundOrigin = origin
            val config = fake.config()
            for (offline in listOf(config.copy(enabled = false), config.copy(token = "incorrect"))) {
                val candidates = YiMuMcpAPI.refundCandidates(refund, offline)
                assertEquals(origin.remoteId, candidates.single().remoteId)
                val result = YiMuMcpAPI.executeRefund(refund, offline) { error("unexpected URI") }
                assertFalse(result.success)
                assertTrue(result.reason.isNotBlank())
            }
            assertEquals(0.0, balance(), 0.001)
            assertTrue(YiMuMcpAPI.executeRefund(refund.copy(extendData = ""), config).success)
            assertEquals("income", fake.last("add_bill").str("type"))
        }
    }

    @Test fun refundReceiptCannotEchoOriginalDetailsIntoAnyStep() = runBlocking<Unit> {
        val note = "OriginalVendorQ72"
        db.externalBillDao().insert(origin.copy(remark = note))
        FakeYiMuMcpServer().use { fake ->
            fake.refundOrigin = origin.copy(remark = note)
            val cfg = fake.config()
            fake.respond = { name, _ ->
                if (name == "add_bill") args("success" to true, "bill_id" to note, "write_log_id" to note).toString()
                else null
            }
            val answer = YiMuMcpAPI.executeRefund(refund, cfg)
            assertFalse(answer.success)
            val failed = db.refundMatchDao().byLocalBill(refund.id).single()
            assertEquals("confirmed", failed.status)
            assertTrue(db.mcpWriteAuditDao().list().isEmpty())
            assertFalse(note in failed.toString() + answer)
        }
    }
}
