package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpHttpClient
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class LedgerSafetyTest : CoreTestBase() {
    private val now = System.currentTimeMillis()
    private val sample = BillInfoModel(id = 61, type = BillType.Expend, money = 100.0, time = now - 1000,
        state = BillState.Edited, cateName = "食品")
    private val audits get() = db.mcpWriteAuditDao()
    private val mirrors get() = db.externalBillDao()
    private suspend fun send(server: FakeYiMuMcpServer, bill: BillInfoModel = sample) =
        YiMuAdapter { server.config() }.syncBill(bill, LedgerSyncOptions(skipDuplicateCheck = true)) { error("unexpected URI") }

    @Test fun ambiguousNotFoundCannotUnlinkAndTwoExplicitReasonsCan() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val first = send(server)
            val changed = sample.copy(money = 30.0)
            server.nextToolResponse = """{"success":false,"message":"not found"}"""
            assertFalse(send(server, changed).remoteMissing)
            assertNotNull(mirrors.find("yimu_mcp", first.remoteId))
            server.nextToolResponse = """{"success":false,"message":"bill not found","error":"原账单已删除"}"""
            assertTrue(send(server, changed).remoteMissing)
            assertNull(mirrors.find("yimu_mcp", first.remoteId))
            assertEquals(1, server.calls.count { it.first == "add_bill" })
        }
    }

    @Test fun requestIdsAndShorterNumericReceiptIdsAreNotBodyEchoes() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            server.nextToolResponse = """{"write_log_id":"12345","bill_id":"2026"}"""
            val source = sample.copy(remark = "order-202612345", flag = BillInfoModel.FLAG_NOT_COUNT)
            assertTrue(send(server, source).success)
            assertTrue(server.last("add_bill").flag("is_excluded"))
            assertTrue(send(server, source.copy(remark = "2026")).success)
            assertEquals("2026", server.last("update_bill").str("id"))
        }
    }

    @Test fun unsupportedTransferBookIsNeverStoredAndExplicitBookWins() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            suspend fun transfer() = client.addTransfer("甲", "乙", 4.0, 0.0, now, "", bookName = "工作")
            val first = transfer()
            assertTrue(mirrors.find("yimu_mcp", first.remoteId)!!.bookName.isBlank())
            server.nextToolResponse = """{"write_log_id":"L2","bill_id":"R2","after":{"book":"家庭"}}"""
            assertEquals("家庭", mirrors.find("yimu_mcp", transfer().remoteId)!!.bookName)
        }
    }

    private fun MockWebServer.handshake(id: Int) {
        enqueue(MockResponse().setHeader("Mcp-Session-Id", "session-$id").setBody("""{"jsonrpc":"2.0","id":$id,"result":{}}"""))
        enqueue(MockResponse().setResponseCode(202))
    }

    @Test fun expiredReadReinitializesOnceAndExpiredWriteIsNotReplayed() = runBlocking<Unit> {
        MockWebServer().use { server ->
            val http = McpHttpClient(server.url("/").toString(), "fake")
            server.handshake(1)
            server.enqueue(MockResponse().setResponseCode(404))
            server.handshake(3)
            server.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":4,"result":{}}"""))
            http.ping()
            assertEquals(6, server.requestCount)
            server.enqueue(MockResponse().setResponseCode(404))
            val err = runCatching { YiMuMcpClient(http).deleteBill("D") }.exceptionOrNull() as McpException
            assertEquals(404, err.httpCode)
            assertEquals(7, server.requestCount)
            assertTrue(audits.list().isEmpty())
            server.handshake(6)
            server.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":7,"result":{}}"""))
            http.ping()
            assertEquals(10, server.requestCount)
        }
    }

}
