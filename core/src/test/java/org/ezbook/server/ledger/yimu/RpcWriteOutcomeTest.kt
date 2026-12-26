package org.ezbook.server.ledger.yimu

import com.google.gson.JsonParser
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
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

    @Test fun explicitRetryChecksWhetherTimedOutSubmissionReachedYiMu() = runBlocking<Unit> {
        db.billInfoDao().insert(bill)
        FakeYiMuMcpServer().use { server ->
            val attempts = server.replyOnce("add_bill", timeout)
            val remote = ExternalBillModel(source = "yimu_mcp", remoteId = "alreadyRecorded",
                type = "expense", money = bill.money, time = bill.time)
            server.respond = { name, _ ->
                when {
                    name != "query_bills" -> null
                    attempts.get() == 0 -> """{"bills":[]}"""
                    else -> remote.queryResponse()
                }
            }
            suspend fun submit() = YiMuAdapter { server.config() }.syncBill(bill, LedgerSyncOptions()) {
                error("unexpected URI")
            }
            val first = submit()
            assertFalse(first.success || first.duplicateSuspected)
            assertTrue(first.reason.isNotEmpty())
            db.openHelper.readableDatabase.query("SELECT count(*) FROM mcp_write_audit").use {
                assertTrue(it.moveToFirst())
                assertEquals(0, it.getInt(0))
            }
            assertTrue(submit().duplicateSuspected)
            assertEquals(1, attempts.get())
            assertEquals(2, server.calls.count { it.first == "query_bills" })
            assertEquals(remote.remoteId, db.externalBillDao().pending().single().remoteId)
            assertTrue(audit.activeForBill(bill.id).isEmpty())
        }
    }

    @Test fun businessFailuresAcceptAnImmediateCorrection() = runBlocking<Unit> {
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
                assertTrue(audit.list().isEmpty())
                assertEquals(1, calls.get())
                val retry = client.addBill(input.copy(category = "餐饮"), bill.id)
                assertTrue(retry.remoteId.isNotBlank())
                assertEquals(2, calls.get())
                assertEquals(retry.remoteId, audit.activeForBill(bill.id).single().remoteBillId)
                client.deleteBill(retry.remoteId)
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
                val sync = adapter.syncBill(source, LedgerSyncOptions(skipDuplicateCheck = true)) { error("unexpected URI") }
                assertTrue("case $i", sync.reason.isNotBlank() && !sync.success)
                assertEquals(1, seen.get())
                assertTrue(audit.list().isEmpty())
                assertEquals(0, db.externalBillDao().count())
                server.server.dispatcher = dispatcher
            }
        }
    }

    @Test fun expiredWritePermissionNeverLaunchesUriAfterSending() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val seen = server.replyOnce("add_bill", """{"code":401,"message":"权限已失效"}""")
            val result = YiMuAdapter { server.config() }.syncBill(bill, LedgerSyncOptions(skipDuplicateCheck = true)) {
                error("unexpected URI after write")
            }
            assertFalse(result.success)
            assertTrue(result.reason.isNotBlank())
            assertEquals(1, seen.get())
            assertTrue(audit.list().isEmpty())
        }
    }

    @Test fun explicitRefusalCanRetryAndAgreedReasonsKeepTheirMeaning() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val seen = server.replyOnce("add_bill", """{"code":-32000,"message":"操作被拒绝"}""")
            val adapter = YiMuAdapter { server.config() }
            suspend fun write() = adapter.syncBill(bill, LedgerSyncOptions(skipDuplicateCheck = true)) { error("unexpected URI") }
            assertFalse(write().success)
            assertTrue(audit.list().isEmpty())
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
        }
    }

    @Test fun partialBatchWithOpaqueRowDoesNotPromoteTheLogId() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val input = BillInput("expense", 22.0, bill.time, "水果")
            server.nextToolResponse = """{"success":true,"write_log_id":"partial",
                "results":[{"success":true,"bill_id":"A"},{"success":false,"message":"write timed out"}]}"""
            assertTrue(runCatching { client.addBills(listOf(input, input), bill.id) }.isFailure)
            assertEquals(1, server.calls.count { it.first == "add_bills" })
            assertTrue(audit.list().isEmpty())
            assertEquals(0, db.externalBillDao().count())
        }
    }

    @Test fun deletionWithUnknownOutcomeNeverFallsThroughToTagAndIncome() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val cfg = server.config().copy(refundStrategy = "strategy_a")

            val target = ExternalBillModel(source = "yimu_mcp", remoteId = "T", type = "expense",
                money = bill.money, time = bill.time - 5000)
            db.externalBillDao().insert(target)
            server.refundOrigin = target
            val seen = server.replyOnce("delete_bill",
                """{"isError":true,"content":[{"text":"write committed but processing timed out"}]}""", result = true)
            val refund = bill.copy(type = BillType.IncomeRefund, extendData = target.remoteId)
            val result = YiMuMcpAPI.executeRefund(refund, cfg) { error("unexpected URI") }
            assertFalse(result.success)
            assertEquals(listOf("query_bills"), server.calls.map { it.first })
            assertEquals(1, seen.get())
            assertTrue(audit.list().isEmpty())
            val match = db.refundMatchDao().byLocalBill(bill.id).single()
            assertEquals(ADJUST_ORIGIN, match.strategy)
            assertEquals("failed", match.status)
            assertTrue(YiMuMcpAPI.executeRefund(refund, cfg).success)
            assertEquals(2, seen.get())
        }
    }
}
