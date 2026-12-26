package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.YiMuMcpAPI
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.LedgerChannel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.mcp.McpAttempt
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException

class WriteSafetyTest : CoreTestBase() {
    private val bill = BillInfoModel(id = 91, type = BillType.Expend, money = 12.0, time = 1700000000000L)
    private fun MockWebServer.config() = YiMuMcpConfig(url("/").toString(), "local", enabled = true)
    private fun MockWebServer.initAndFail(response: MockResponse, target: ExternalBillModel? = null) {
        enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":1,"result":{}}"""))
        enqueue(MockResponse().setResponseCode(202))
        if (target != null) enqueue(MockResponse().setBody(
            """{"jsonrpc":"2.0","id":2,"result":{"structuredContent":${target.queryResponse()}}}"""))
        enqueue(response)
        // 如果 transport 重放 POST，立即失败而不是等待超时。
        enqueue(MockResponse().setResponseCode(400))
    }

    @Test fun phaseOverridesMisleadingIoExceptionTypes() {
        val call = OkHttpClient().newCall(Request.Builder().url("http://localhost/").build())
        val attempt = McpAttempt()
        assertTrue(attempt.failure(ConnectException()).safeToFallback)
        attempt.requestBodyEnd(call, 64)
        val read = attempt.failure(SocketTimeoutException())
        assertEquals(McpException.IoFailure.READ_TIMEOUT, read.ioFailure)
        for (e in listOf(read, attempt.failure(IOException()), attempt.failure(ConnectException()))) {
            assertFalse(e.safeToFallback)
        }
    }

    @Test fun handshakeUnavailableMayFallbackWhenEnabled() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(503))
            val cfg = server.config()
            val result = YiMuAdapter { cfg }.syncBill(bill, LedgerSyncOptions()) { true }
            assertEquals(LedgerChannel.URI, result.channel)
            assertTrue(result.success)
            assertTrue(db.mcpWriteAuditDao().list().isEmpty())
        }
    }

    @Test fun ambiguousAddNeverReplaysOrLaunchesUriEvenOnNextSync() = runBlocking<Unit> {
        val failures = listOf(
            MockResponse().setResponseCode(408),
            MockResponse().setResponseCode(503).setHeader("Retry-After", "0"),
            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST),
            MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE),
        )
        for ((i, failure) in failures.withIndex()) MockWebServer().use { server ->
            server.config().seedBinding()
            server.initAndFail(failure)
            val cfg = server.config()
            val source = bill.copy(id = bill.id + i)
            repeat(2) {
                val result = YiMuAdapter { cfg }.syncBill(source, LedgerSyncOptions()) { error("unexpected URI") }
                assertTrue(result.needsReview && !result.success)
            }
            assertEquals(3, server.requestCount)
            assertTrue(YiMuMcpAPI.hasUnconfirmedAdd(source.id))
            val pending = db.mcpWriteAuditDao().activeForBill(source.id).single()
            assertTrue(McpAuditService.requiresManualReview(pending.writeLogId))
            assertTrue(runCatching { YiMuMcpAPI.undo(cfg, pending.writeLogId) }.isFailure)
            assertEquals(3, server.requestCount)
            YiMuMcpAPI.dismiss(pending.writeLogId)
            assertFalse(YiMuMcpAPI.hasUnconfirmedAdd(source.id))
        }
    }

    @Test fun uncertainFirstRefundStepDoesNotTurnIntoIncomeAndRequiresReview() = runBlocking<Unit> {
        val original = ExternalBillModel(source = "yimu_mcp", remoteId = "O", type = "expense",
            money = 30.0, time = bill.time - 1)
        db.externalBillDao().insert(original)
        val refund = bill.copy(type = BillType.IncomeRefund, extendData = original.remoteId)
        for (failure in listOf(MockResponse().setResponseCode(500), MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))) {
            MockWebServer().use { server ->
                server.config().seedBinding()
                server.initAndFail(failure, original)
                val cfg = server.config()
                repeat(2) {
                    val result = YiMuMcpAPI.executeRefund(refund, cfg) { error("unexpected URI") }
                    assertFalse(result.success)
                }
                assertEquals(4, server.requestCount)
                repeat(2) { server.takeRequest() }
                assertTrue(server.takeRequest().body.readUtf8().contains("query_bills"))
                assertTrue(server.takeRequest().body.readUtf8().contains("set_bill_tags"))
                val match = db.refundMatchDao().byLocalBill(bill.id).first()
                assertEquals("failed", match.status)
                assertTrue(db.refundMatchDao().hasUnfinishedRefund(original.remoteId))
                val row = db.mcpWriteAuditDao().activeForBill(bill.id).single()
                YiMuMcpAPI.dismiss(row.writeLogId)
                assertFalse(db.refundMatchDao().hasUnfinishedRefund(original.remoteId))
                assertEquals(0.0, db.externalBillDao().find(original.source, "O")!!.refundedAmount, 0.0)
            }
        }
    }
}
