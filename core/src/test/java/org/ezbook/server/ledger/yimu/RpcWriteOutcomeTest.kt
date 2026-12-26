package org.ezbook.server.ledger.yimu

import com.google.gson.JsonParser
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class RpcWriteOutcomeTest : CoreTestBase() {
    private val bill = BillInfoModel(id = 41, type = BillType.Expend, state = BillState.Edited,
        time = System.currentTimeMillis(), money = 22.0, cateName = "水果")
    private val audit get() = db.mcpWriteAuditDao()
    private val timeout = """{"code":-32000,"message":"Server timeout waiting for write confirmation"}"""

    /** 只替换一次实际 POST 的响应。重试将得到正常成功凭证，因而能检测是否真的拦住重放。 */
    private fun FakeYiMuMcpServer.replyOnce(tool: String, error: String, result: Boolean = false): AtomicInteger {
        val original = server.dispatcher
        val seen = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val req = JsonParser.parseString(request.body.clone().readUtf8()).asJsonObject
                if (req.str("method") == "tools/call" && req["params"].str("name") == tool &&
                    seen.incrementAndGet() == 1) {
                    return MockResponse().setHeader("Content-Type", "application/json")
                        .setBody("""{"jsonrpc":"2.0","id":${req["id"]},"${if (result) "result" else "error"}":$error}""")
                }
                return original.dispatch(request)
            }
        }
        return seen
    }

    @Test fun businessFailuresReleaseIntentAndAcceptAnImmediateCorrection() = runBlocking<Unit> {
        val cases = listOf(
            """{"isError":true,"content":[{"text":"分类「外卖」不存在"}]}""",
            """{"structuredContent":{"success":false,"message":"金额必须大于0","remark":"timeout"},
                "content":[{"text":"internal error"}]}""",
            """{"structuredContent":{"data":{"ok":false,"error":"未开启允许AI记账"}}}""",
            """{"refused":true,"message":"拒绝操作"}""",
            """{"status":"rejected","reason":"请先设置默认账户"}""",
            """{"code":-32000,"message":"拒绝操作"}""",
        )
        FakeYiMuMcpServer().use { server ->
            val dispatcher = server.server.dispatcher
            val client = YiMuMcpClient(server.config())
            for (reply in cases) {
                val calls = server.replyOnce("add_bill", reply, result = !reply.contains("code"))
                val input = BillInput("expense", bill.money, bill.time, "外卖")
                val error = runCatching { client.addBill(input, bill.id) }.exceptionOrNull() as McpException
                assertEquals(McpException.Kind.TOOL, error.kind)
                assertEquals(McpException.ToolFailure.OTHER, error.toolFailure)
                assertTrue(audit.unresolved().isEmpty())
                assertEquals(1, calls.get())
                val retry = client.addBill(input.copy(category = "餐饮"), bill.id)
                assertTrue(retry.remoteId.isNotBlank())
                assertEquals(2, calls.get())
                client.undoWrite(retry.writeLogId)
                server.server.dispatcher = dispatcher
            }
        }
    }

    @Test fun invalidRpcAndUncertainToolErrorsNeverReplayOrOpenUri() = runBlocking<Unit> {
        val errors = listOf(
            """{"code":-32000}""", """{"code":-32000,"message":null}""",
            """{"code":-32000,"message":false}""", """{"code":-32000,"message":" "}""",
            timeout, """{"code":-32603,"message":"拒绝操作"}""",
            """{"code":-32000,"message":"拒绝","data":{"reason":"服务端超时"}}""",
            """{"code":-32000,"message":"denied","data":{"success":true}}""",
            """{"code":401,"message":"unauthorized","data":{"added":1}}""",
        )
        val results = listOf(
            """{"isError":true,"content":[{"text":"write confirmation timed out"}]}""",
            """{"structuredContent":{"success":false,"message":"internal error"}}""",
            """{"success":false,"status":"timeout"}""",
            """{"structuredContent":{"success":false,"errorText":"写入超时"}}""",
            """{"ok":false,"code":"INTERNAL_ERROR"}""",
            """{"success":false,"data":{"error_text":"internal server error"}}""",
            """{"isError":true,"data":{"write_log_id":"W70"}}""",
            """{"isError":true,"data":{"committed":true}}""",
            """{"status":"pending"}""", """{"pending":true}""", """{"failed_count":1}""",
            """{"success":true,"data":{"ok":false}}""", """{"message":"未知结果"}""",
            """{"success":null}""", """{"ok":"unknown"}""",
        )
        FakeYiMuMcpServer().use { server ->
            val config = server.config().copy(fallbackUri = true)
            val adapter = YiMuAdapter { config }
            val dispatcher = server.server.dispatcher
            for ((i, response) in (errors + results).withIndex()) {
                val seen = server.replyOnce("add_bill", response, result = i >= errors.size)
                val source = bill.copy(id = bill.id + i)
                repeat(2) {
                    val sync = adapter.syncBill(source, LedgerSyncOptions()) { error("unexpected URI") }
                    assertTrue("case $i", sync.needsReview && !sync.success)
                    assertEquals(1, seen.get())
                }
                val pending = audit.unresolved().single()
                assertEquals(source.id, pending.localBillId)
                assertTrue(pending.writeLogId.startsWith("local-review:"))
                assertTrue(pending.remoteBillId.isBlank())
                assertEquals(0, db.externalBillDao().count())
                assertNull(YiMuMcpAPI.deletableWrite(source.id))
                YiMuMcpAPI.dismiss(pending)
                server.server.dispatcher = dispatcher
            }
        }
    }

    @Test fun explicitRefusalReleasesTheGuardAndAgreedReasonsKeepTheirMeaning() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val seen = server.replyOnce("add_bill", """{"code":-32000,"message":"操作被拒绝"}""")
            val adapter = YiMuAdapter { server.config() }
            suspend fun write() = adapter.syncBill(bill, LedgerSyncOptions()) { error("unexpected URI") }
            assertFalse(write().success)
            assertTrue(audit.unresolved().isEmpty())
            assertTrue(write().success)
            assertEquals(2, seen.get())
        }
        val verify = YiMuWriteTarget.verifier(args("id" to "Q1"))
        for ((message, expected) in listOf(
            "bill not found" to McpException.ToolFailure.NOT_FOUND,
            "原账单已删除" to McpException.ToolFailure.NOT_FOUND,
            "账单已被手动修改" to McpException.ToolFailure.MODIFIED,
            "The bill has been edited" to McpException.ToolFailure.MODIFIED,
            "permission denied" to McpException.ToolFailure.OTHER,
            "duplicate bill" to McpException.ToolFailure.OTHER,
        )) {
            val data = args("bill_id" to "Q1", "status" to "failed", "reason" to message)
            val error = args("code" to -32000, "message" to message, "data" to data)
            val reply = args("jsonrpc" to "2.0", "id" to 2, "error" to error)
            val failure = runCatching { McpJsonRpc.result(reply, 2, verify) }.exceptionOrNull() as McpException
            assertEquals(expected, failure.toolFailure)
            assertFalse(failure.uncertainWrite)
        }
    }

    @Test fun unknownMutationAndUndoRetainTheOriginalAndItsUnresolvedIntent() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val cfg = server.config()
            val client = YiMuMcpClient(cfg)
            val first = client.addBill(BillInput("expense", 22.0, bill.time, "水果"), bill.id)
            val remote = first.remoteId
            for (tool in listOf("update_bill", "delete_bill", "set_bill_tags", "undo_write")) {
                val seen = server.replyOnce(tool, timeout)
                repeat(2) {
                    assertTrue(runCatching {
                        when (tool) {
                            "update_bill" -> client.updateBill(remote, BillPatch(amount = 31.0), bill.id)
                            "delete_bill" -> client.deleteBill(remote, bill.id)
                            "set_bill_tags" -> client.setBillTags(listOf(remote), add = listOf("new"), localBillId = bill.id)
                            else -> client.undoWrite(first.writeLogId)
                        }
                    }.isFailure)
                }
                assertEquals(1, seen.get())
                val pending = audit.unresolved().single()
                assertEquals(tool, pending.action)
                assertEquals(22.0, db.externalBillDao().find("yimu_mcp", remote)!!.money, 0.0)
                YiMuMcpAPI.dismiss(pending)
                assertFalse(audit.find(first.writeLogId)!!.undone)
            }
        }
    }

    @Test fun timedOutRefundDeletionNeverStartsStrategyBOrAnotherDelete() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val cfg = server.config().copy(refundStrategy = "strategy_a")
            cfg.seedBinding()
            val target = ExternalBillModel(source = "yimu_mcp", remoteId = "T", type = "expense",
                money = bill.money, time = bill.time - 5000)
            db.externalBillDao().insert(target)
            server.refundOrigin = target
            val seen = server.replyOnce("delete_bill", timeout)
            val refund = bill.copy(type = BillType.IncomeRefund, extendData = target.remoteId)
            assertTrue(YiMuMcpAPI.executeRefund(refund, cfg).needsReview)
            assertFalse(YiMuMcpAPI.executeRefund(refund, cfg).success)
            assertEquals(listOf("query_bills"), server.calls.map { it.first })
            assertEquals(1, seen.get())
            val match = db.refundMatchDao().byLocalBill(bill.id).single()
            assertEquals(ADJUST_ORIGIN, match.strategy)
            assertEquals(listOf(audit.unresolved().single().writeLogId), match.auditIds())
        }
    }

    @Test fun toolErrorWithReceiptNeverConfirmsAnEditUndoOrBatch() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val input = BillInput("expense", 22.0, bill.time, "水果")
            val first = client.addBill(input, bill.id)
            val remote = first.remoteId
            for (tool in listOf("update_bill", "set_bill_tags", "undo_write", "add_bills")) {
                val seen = server.replyOnce(tool,
                    """{"isError":true,"structuredContent":{"message":"permission denied","write_log_id":"W77"}}""",
                    result = true)
                repeat(2) {
                    assertTrue(runCatching {
                        when (tool) {
                            "update_bill" -> client.updateBill(remote, BillPatch(amount = 31.0), bill.id)
                            "set_bill_tags" -> client.setBillTags(listOf(remote), add = listOf("new"), localBillId = bill.id)
                            "undo_write" -> client.undoWrite(first.writeLogId)
                            else -> client.addBills(listOf(input, input), bill.id + 1)
                        }
                    }.isFailure)
                }
                assertEquals(1, seen.get())
                assertNull(audit.find("W77"))
                val pending = audit.unresolved().single()
                assertEquals(tool, pending.action)
                assertEquals(22.0, db.externalBillDao().find("yimu_mcp", remote)!!.money, 0.0)
                YiMuMcpAPI.dismiss(pending)
                assertFalse(audit.find(first.writeLogId)!!.undone)
            }
        }
    }

    @Test fun partialBatchWithOpaqueRowDoesNotPromoteTheLogId() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val input = BillInput("expense", 22.0, bill.time, "水果")
            server.nextToolResponse = """{"success":true,"write_log_id":"partial",
                "results":[{"success":true,"bill_id":"A"},{"success":false,"message":"write timed out"}]}"""
            repeat(2) { assertTrue(runCatching { client.addBills(listOf(input, input), bill.id) }.isFailure) }
            assertEquals(1, server.calls.count { it.first == "add_bills" })
            assertEquals("add_bills", audit.unresolved().single().action)
            assertNull(audit.find("partial"))
            assertEquals(0, db.externalBillDao().count())
        }
    }

    @Test fun deletionWithUnknownOutcomeNeverFallsThroughToTagAndIncome() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val cfg = server.config().copy(refundStrategy = "strategy_a")
            cfg.seedBinding()
            val target = ExternalBillModel(source = "yimu_mcp", remoteId = "T", type = "expense",
                money = bill.money, time = bill.time - 5000)
            db.externalBillDao().insert(target)
            server.refundOrigin = target
            val seen = server.replyOnce("delete_bill",
                """{"isError":true,"content":[{"text":"write committed but processing timed out"}]}""", result = true)
            val refund = bill.copy(type = BillType.IncomeRefund, extendData = target.remoteId)
            repeat(2) {
                val result = YiMuMcpAPI.executeRefund(refund, cfg) { error("unexpected URI") }
                assertTrue(result.needsReview && !result.success)
            }
            assertEquals(listOf("query_bills"), server.calls.map { it.first })
            assertEquals(1, seen.get())
            assertEquals("delete_bill", audit.unresolved().single().action)
            val match = db.refundMatchDao().byLocalBill(bill.id).single()
            assertEquals(ADJUST_ORIGIN, match.strategy)
            assertEquals(listOf(audit.unresolved().single().writeLogId), match.auditIds())
        }
    }

    @Test fun sameTargetDeletionRetainsTheOriginalButOnlyConflictingReceiptNeedsReview() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val config = server.config()
            YiMuMcpAPI.confirmBinding(config)
            val source = bill.copy(id = 0, state = BillState.Synced)
            val id = BillAPI.put(source)
            val client = YiMuMcpClient(config)
            val original = client.addBill(BillInput("expense", bill.money, bill.time, bill.cateName), id)
            val target = original.remoteId
            val previous = BillAPI.get(id)
            val mirror = db.externalBillDao().find("yimu_mcp", target)
            assertNotNull(mirror)
            suspend fun delete() = YiMuMcpAPI.deleteRemoteBill(config, id, original.writeLogId)
            for (withReceipt in listOf(false, true)) {
                val extra = if (withReceipt) """"write_log_id":"D42",""" else ""
                server.nextToolResponse = """{$extra"bill_id":"$target","refused":true,"message":"拒绝删除"}"""
                val failure = runCatching { delete() }.exceptionOrNull() as McpException
                assertEquals(withReceipt, failure.uncertainWrite)
                assertEquals(previous, BillAPI.get(id))
                assertEquals(mirror, db.externalBillDao().find("yimu_mcp", target))
                assertFalse(audit.forWrite(original.writeLogId).single().undone)
                assertNull(audit.find("D42"))
                if (withReceipt) {
                    assertEquals("delete_bill", audit.unresolved().single().action)
                    assertTrue(runCatching { delete() }.isFailure)
                } else {
                    assertTrue(audit.unresolved().isEmpty())
                    assertEquals(target, YiMuMcpAPI.deletableWrite(id)!!.remoteBillId)
                }
            }
            assertEquals(listOf("add_bill", "delete_bill", "delete_bill"), server.calls.map { it.first })
        }
    }

    @Test fun refundIncomeVetoDoesNotCommitOrReplayEitherStep() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val config = server.config().copy(refundStrategy = "strategy_b_tag_income", fallbackUri = true)
            config.seedBinding()
            val origin = ExternalBillModel(source = "yimu_mcp", remoteId = "Q1", type = "expense",
                money = 55.0, time = bill.time - 5000)
            db.externalBillDao().insert(origin)
            server.refundOrigin = origin
            server.respond = { tool, _ ->
                if (tool == "add_bill") """{"success":false,"bill_id":"B","write_log_id":"WI"}""" else null
            }
            val refund = bill.copy(type = BillType.IncomeRefund, extendData = origin.remoteId)
            repeat(2) {
                val result = YiMuMcpAPI.executeRefund(refund, config) { error("unexpected URI") }
                assertFalse(result.success)
            }
            val pending = audit.unresolved().single()
            val match = db.refundMatchDao().byLocalBill(refund.id).single()
            assertEquals("failed", match.status)
            assertEquals(listOf("L1", pending.writeLogId), match.auditIds())
            assertNull(audit.find("WI"))
            assertNull(db.externalBillDao().find("yimu_mcp", "B"))
            assertEquals(0.0, db.externalBillDao().find("yimu_mcp", "Q1")!!.refundedAmount, 0.0)
            assertEquals(listOf("query_bills", "set_bill_tags", "add_bill"), server.calls.map { it.first })
        }
    }

    @Test fun transportSuccessAloneCannotConfirmUndo() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val first = client.addBill(BillInput("expense", bill.money, bill.time, bill.cateName), bill.id)
            val seen = server.replyOnce("undo_write",
                """{"success":true,"structuredContent":{"isError":false,"error":0}}""", result = true)
            repeat(2) { assertTrue(runCatching { client.undoWrite(first.writeLogId) }.isFailure) }
            assertEquals(1, seen.get())
            assertFalse(audit.forWrite(first.writeLogId).single().undone)
            assertEquals("undo_write", audit.unresolved().single().action)
            assertNotNull(db.externalBillDao().find("yimu_mcp", first.remoteId))
        }
    }
}
