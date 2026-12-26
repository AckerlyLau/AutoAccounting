package org.ezbook.server.refund

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.LedgerChannel
import org.ezbook.server.ledger.yimu.FakeYiMuMcpServer
import org.ezbook.server.ledger.yimu.seedBinding
import org.ezbook.server.ledger.yimu.RemoteBillRef
import org.ezbook.server.ledger.yimu.args
import org.ezbook.server.ledger.yimu.bill
import org.ezbook.server.ledger.yimu.McpAuditService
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

    @Test fun strategyBStoresBothReceiptsAndUndoReversesOnce() = runBlocking<Unit> {
        db.externalBillDao().insert(origin.copy(refundedAmount = 1.0))
        FakeYiMuMcpServer().use { fake ->
            fake.config().seedBinding()
            fake.refundOrigin = origin.copy(refundedAmount = 1.0)
            val config = fake.config()
            val results = List(2) { async { YiMuMcpAPI.executeRefund(refund, config) } }.awaitAll()
            assertTrue(results.all { it.success })
            assertEquals(listOf("query_bills", "set_bill_tags", "add_bill"), fake.calls.map { it.first })
            assertEquals("部分退款", fake.last("set_bill_tags")["add"].asJsonArray[0].asString)
            assertTrue(fake.last("set_bill_tags")["create_tags"].asBoolean)
            val add = fake.last("add_bill")
            assertEquals("其他", add.str("category"))
            assertEquals("家庭", add.str("book"))
            assertEquals("钱包", add.str("account"))
            assertTrue(add.str("remark").contains("(#O1)"))
            assertEquals("退款", add["tags"].asJsonArray[0].asString)
            val match = YiMuMcpAPI.refundMatches().single()
            assertEquals("applied", match.status)
            assertEquals(listOf("L1", "L2"), match.writeIds())
            assertEquals(25.51, balance(), 0.0001)
            assertEquals(2, db.mcpWriteAuditDao().byLocalBill(refund.id).size)
            fake.rejectUndo = true
            assertTrue(runCatching { YiMuMcpAPI.undoRefundMatch(config, match.id) }.isFailure)
            assertEquals(25.51, balance(), 0.0001)
            fake.rejectUndo = false
            repeat(2) { YiMuMcpAPI.undoRefundMatch(config, match.id) }
            assertEquals(listOf("L2", "L1"), fake.calls.takeLast(2).map { it.second.str("id") })
            assertEquals(1.0, balance(), 0.0001)
            assertEquals("undone", YiMuMcpAPI.refundMatches().single().status)
            assertTrue(db.mcpWriteAuditDao().list().all { it.undone })
        }
    }

    @Test fun unsavedSuggestionFollowsSavedBillAndPartialUndoRetriesOnlyRemainingStep() = runBlocking<Unit> {
        db.externalBillDao().insert(origin)
        val dao = db.refundMatchDao()
        val id = dao.insert(org.ezbook.server.db.model.RefundMatchModel(status = "suggested", targetRemoteId = "O1",
            refundAmount = refund.money, reason = "同一订单", confidence = 0.96))
        YiMuMcpAPI.attachRefundSuggestion(id, refund)
        FakeYiMuMcpServer().use { fake ->
            fake.config().seedBinding()
            fake.refundOrigin = origin
            val config = fake.config()
            assertTrue(YiMuMcpAPI.executeRefund(refund, config).success)
            assertTrue(dao.byLocalBill(refund.id).single().reason.endsWith("|同一订单"))
            assertEquals("同一订单", YiMuMcpAPI.refundMatches().single().reason)
            fake.respond = { tool, params ->
                if (tool == "undo_write" && params.str("id") == "L1") """{"undone":false,"message":"拒绝撤销"}""" else null
            }
            assertTrue(runCatching { YiMuMcpAPI.undoRefundMatch(config, id) }.isFailure)
            assertEquals("applied", dao.byId(id)?.status)
            assertEquals(refund.money, balance(), 0.001)
            fake.respond = null
            YiMuMcpAPI.undoRefundMatch(config, id)
            assertEquals(listOf("L2", "L1", "L1"), fake.calls.filter { it.first == "undo_write" }.map { it.second.str("id") })
            assertEquals(0.0, balance(), 0.001)
        }
    }

    @Test fun conflictingRefundIncomeTargetsKeepTagAuditAndStopBeforeAnotherAdd() =
        conflictingRefundIncome(""""after":{"id":"B"}""")

    @Test fun conflictingIncomeSummaryCannotApplyOrUndoARefund() =
        conflictingRefundIncome(""""after_summary":{"bill_id":"B"}""")

    @Test fun conflictingIncomeSuccessRowCannotApplyOrUndoARefund() =
        conflictingRefundIncome(""""successes":[{"remote_id":"B"}]""")

    private fun conflictingRefundIncome(fields: String) = runBlocking<Unit> {
        db.externalBillDao().insert(origin)
        FakeYiMuMcpServer().use { fake ->
            val config = fake.config()
            config.seedBinding()
            fake.refundOrigin = origin
            fake.respond = { tool, _ ->
                if (tool == "add_bill") """{"success":true,"write_log_id":"W","bill_id":"A",$fields}"""
                else null
            }
            suspend fun send() = YiMuMcpAPI.executeRefund(refund, config) { error("unexpected URI") }
            val result = send()
            assertTrue(!result.success && result.needsReview)
            val pending = db.mcpWriteAuditDao().unresolved().single()
            assertTrue(pending.remoteBillId.isBlank() && pending.action == "add_bill")
            assertEquals(refund.id, pending.localBillId)
            val failed = db.refundMatchDao().byStatus("failed").single()
            assertEquals(listOf("L1", pending.writeLogId), failed.writeIds())
            assertTrue(runCatching { YiMuMcpAPI.undoRefundMatch(config, failed.id) }.isFailure)
            assertFalse(send().success)
            assertEquals(listOf("query_bills", "set_bill_tags", "add_bill"), fake.calls.map { it.first })
            assertEquals(failed, db.refundMatchDao().byId(failed.id))
            assertTrue(db.mcpWriteAuditDao().forWrite("W").isEmpty())
            assertEquals(1, db.externalBillDao().count())
            assertEquals(0.0, balance(), 0.0)
        }
    }

    @Test fun stepTwoFailureKeepsTagReceiptAndBlocksRetryEvenAfterSwitchingToUri() = runBlocking<Unit> {
        db.externalBillDao().insert(origin)
        FakeYiMuMcpServer().use { fake ->
            fake.config().seedBinding()
            fake.refundOrigin = origin
            fake.failWrite = true
            val config = fake.config()
            assertFalse(YiMuMcpAPI.executeRefund(refund, config) { error("must not launch") }.success)
            val failed = db.refundMatchDao().byStatus("failed").single()
            assertEquals(listOf("L1"), failed.writeIds())
            assertEquals("L1", db.mcpWriteAuditDao().list().single().writeLogId)
            assertFalse(YiMuMcpAPI.executeRefund(refund, config.copy(enabled = false)) { error("unsafe retry") }.success)
            assertEquals(0.0, balance(), 0.0)
            YiMuMcpAPI.undoRefundMatch(config, failed.id)
            assertTrue(db.mcpWriteAuditDao().list().single().undone)
            assertEquals(0.0, balance(), 0.0)
        }
    }

    @Test fun strategyAPartialChangesOnlyAmountRemarkThenAddsTag() = runBlocking<Unit> {
        db.externalBillDao().insert(origin)
        FakeYiMuMcpServer().use { fake ->
            fake.config().seedBinding()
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
            assertEquals(60.0, pulled.money, 0.001)
            assertFalse(YiMuMcpAPI.executeRefund(refund.copy(id = 20, money = 36.0), config).success)
            assertEquals(3, fake.calls.size)
            assertEquals(1, fake.calls.count { it.first == "query_bills" })
        }
    }

    @Test fun strategyADeletesFullOrFallsBackToBOnRefusal() = runBlocking<Unit> {
        db.externalBillDao().insert(origin)
        db.categoryDao().insert(CategoryModel().apply { name = "已退"; type = BillType.Income })
        FakeYiMuMcpServer().use { fake ->
            fake.config().seedBinding()
            fake.refundOrigin = origin
            val config = fake.config().copy(refundStrategy = "strategy_a", refundCategory = "已退")
            val full = refund.copy(money = 60.0)
            assertTrue(YiMuMcpAPI.executeRefund(full, config).success)
            assertEquals(listOf("query_bills", "delete_bill"), fake.calls.map { it.first })
            assertEquals(60.0, balance(), 0.0)
            YiMuMcpAPI.undoRefundMatch(config, YiMuMcpAPI.refundMatches().single().id)
            fake.nextToolResponse = """{"success":false,"error":"附件不可删除"}"""
            assertTrue(YiMuMcpAPI.executeRefund(full, config).success)
            assertEquals(listOf("delete_bill", "set_bill_tags", "add_bill"), fake.calls.takeLast(3).map { it.first })
            assertEquals("已退款", fake.last("set_bill_tags")["add"].asJsonArray[0].asString)
            assertEquals("已退", fake.last("add_bill").str("category"))
            val recorded = db.refundMatchDao().byStatus("applied").single()
            assertEquals(RefundExecutor.B, recorded.strategy)
            assertTrue(recorded.reason.contains("回退"))
        }
    }

    @Test fun switchingAfterRefundIncomeCannotEraseTheGrossExpense() = runBlocking<Unit> {
        db.externalBillDao().insert(origin)
        FakeYiMuMcpServer().use { fake ->
            fake.config().seedBinding()
            fake.refundOrigin = origin
            val config = fake.config()
            assertTrue(YiMuMcpAPI.executeRefund(refund.copy(money = 20.0), config).success)
            assertTrue(YiMuMcpAPI.executeRefund(refund.copy(id = 12, money = 40.0),
                config.copy(refundStrategy = "strategy_a")).success)
            assertFalse(fake.calls.any { it.first == "delete_bill" })
            assertEquals(60.0, fake.calls.filter { it.first == "add_bill" }.sumOf { it.second["amount"].asDouble }, 0.001)
            assertEquals(RefundExecutor.B, db.refundMatchDao().byLocalBill(12).single().strategy)
            assertEquals(60.0, balance(), 0.001)
        }
    }

    @Test fun oldQueryCannotCreditAnAdjustmentTwiceOrUndoItsReversal() = runBlocking<Unit> {
        db.externalBillDao().insert(origin)
        FakeYiMuMcpServer().use { fake ->
            fake.config().seedBinding()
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
            val beforeUndo = System.currentTimeMillis()
            YiMuMcpAPI.undoRefundMatch(config, db.refundMatchDao().byStatus("applied").single().id)
            pipe.process(origin.copy(money = 35.49), beforeUndo)
            assertEquals(60.0, db.externalBillDao().find(origin.source, "O1")!!.money, 0.001)
        }
    }

    @Test fun failedAdjustmentKeepsGrossAcrossReadbackAndUndo() = runBlocking<Unit> {
        db.externalBillDao().insert(origin)
        FakeYiMuMcpServer().use { fake ->
            fake.config().seedBinding()
            fake.refundOrigin = origin
            val config = fake.config().copy(refundStrategy = "strategy_a")
            fake.respond = { tool, _ -> when (tool) {
                "set_bill_tags" -> """{"success":false,"message":"权限不足"}"""
                "query_bills" -> """{"bills":[{"id":"O1","type":"expense","amount":35.49,"time":${origin.time}}]}"""
                else -> null
            } }
            assertFalse(YiMuMcpAPI.executeRefund(refund, config).success)
            YiMuMcpAPI.refundCandidates(refund, config)
            YiMuMcpAPI.undoRefundMatch(config, db.refundMatchDao().byStatus("failed").single().id)
            assertEquals(60.0, db.externalBillDao().find(origin.source, "O1")!!.money, 0.001)
            assertEquals(0.0, balance(), 0.001)
        }
    }

    @Test fun disconnectedOrNoOriginalStillRecordsIncome() = runBlocking<Unit> {
        db.externalBillDao().insert(origin)
        FakeYiMuMcpServer().use { fake ->
            fake.config().seedBinding()
            fake.refundOrigin = origin
            val config = fake.config()
            var launched = 0
            for (offline in listOf(config.copy(enabled = false), config.copy(token = "incorrect"))) {
                val result = YiMuMcpAPI.executeRefund(refund, offline) {
                    assertEquals("退款", it.getQueryParameter("childCategory"))
                    launched++
                    true
                }
                if (offline.enabled) assertFalse(result.success) // 身份已经改变，不能拿旧退款切换通道
                else assertTrue(result.success && result.channel == LedgerChannel.URI)
            }
            assertEquals(1, launched)
            assertTrue(YiMuMcpAPI.executeRefund(refund.copy(extendData = ""), config).success)
            assertEquals("income", fake.last("add_bill").str("type"))
        }
    }

    @Test fun strategyBIncomeWithoutLocalContextCannotEscapeTheActiveRefundGroup() = runBlocking<Unit> {
        db.externalBillDao().insert(origin)
        FakeYiMuMcpServer().use { fake ->
            fake.config().seedBinding()
            fake.refundOrigin = origin
            val cfg = fake.config()
            assertTrue(YiMuMcpAPI.executeRefund(refund, cfg).success)
            val row = db.mcpWriteAuditDao().byLocalBill(refund.id).single { it.action == "add_bill" }
            assertNotEquals(origin.remoteId, row.remoteBillId)
            val edit = refund.copy(id = -1L, type = BillType.Income)
            val remote = args("bill_id" to row.remoteBillId, "amount" to refund.money, "type" to "income", "time" to refund.time)
            val ref = RemoteBillRef(row.remoteBillId, emptyList(), true, remoteSnapshot = remote.bill(),
                binding = cfg.bindingLabel(), mirrorAtRead = db.externalBillDao().find("yimu_mcp", row.remoteBillId))
            fake.respond = { name, _ -> if (name == "query_bills") args("bills" to listOf(remote)).toString() else null }
            assertTrue(runCatching { YiMuMcpAPI.updateRemoteOnlyBill(cfg, row.remoteBillId, edit, emptyList(), ref) }.isFailure)
            assertTrue(runCatching { YiMuMcpAPI.deleteRemoteOnlyBill(cfg, row.remoteBillId, ref) }.isFailure)
            assertEquals(3, fake.calls.size)
            assertEquals(1, fake.calls.count { it.first == "query_bills" })
            assertEquals(refund.money, balance(), 0.0)
            YiMuMcpAPI.dismiss(row.writeLogId)
            YiMuMcpAPI.deleteRemoteOnlyBill(cfg, row.remoteBillId, ref)
            assertEquals("delete_bill", fake.calls.last().first)
        }
    }

    @Test fun missingIncomeLogFreezesBothStepsUntilManualReview() = runBlocking<Unit> {
        db.externalBillDao().insert(origin)
        FakeYiMuMcpServer().use { fake ->
            fake.config().seedBinding()
            fake.refundOrigin = origin
            val cfg = fake.config()
            fake.respond = { name, _ ->
                if (name == "add_bill") """{"success":true,"bill_id":"R2"}""" else null
            }
            val answer = YiMuMcpAPI.executeRefund(refund, cfg)
            assertTrue(!answer.success && answer.needsReview)
            val failed = YiMuMcpAPI.refundMatches().single()
            val review = failed.writeIds().single { McpAuditService.requiresManualReview(it) }
            assertEquals("failed", failed.status)
            assertEquals(2, failed.writeIds().size)
            assertTrue(runCatching { YiMuMcpAPI.undoRefundMatch(cfg, failed.id) }.isFailure)
            assertFalse(YiMuMcpAPI.executeRefund(refund, cfg).success)
            assertEquals(listOf("query_bills", "set_bill_tags", "add_bill"), fake.calls.map { it.first })
            McpAuditService.dismiss(review)
            assertEquals("undone", YiMuMcpAPI.refundMatches().single().status)
            assertEquals(0.0, balance(), 0.0)
        }
    }

    @Test fun refundReceiptCannotEchoOriginalDetailsIntoAnyStep() = runBlocking<Unit> {
        val note = "OriginalVendorQ72"
        db.externalBillDao().insert(origin.copy(remark = note))
        FakeYiMuMcpServer().use { fake ->
            fake.config().seedBinding()
            fake.refundOrigin = origin.copy(remark = note)
            val cfg = fake.config()
            for ((i, key) in listOf("write_log_id", "bill_id", "write_log_id").withIndex()) {
                val step = if (i == 2) "set_bill_tags" else "add_bill"
                fake.respond = { name, _ ->
                    if (name != step) null else org.ezbook.server.ledger.yimu.args(
                        "success" to true, "bill_id" to if (i == 2) origin.remoteId else "R2", "write_log_id" to "new-$i"
                    ).apply { addProperty(key, note) }.toString()
                }
                val answer = YiMuMcpAPI.executeRefund(refund.copy(id = 200L + i), cfg)
                assertFalse(answer.success)
                val failed = db.refundMatchDao().byLocalBill(200L + i).single()
                assertEquals("failed", failed.status)
                assertFalse(note in failed.writeLogIdsJson + answer + YiMuMcpAPI.audits())
                McpAuditService.dismiss(failed.writeIds().last())
            }
        }
    }
}
