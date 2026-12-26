package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.ankio.auto.http.api.YiMuMcpAPI
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.LogLevel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.LogModel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.UriLauncher
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpHttpClient
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.shadows.ShadowLog
import java.io.FilterInputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import javax.net.SocketFactory

class YiMuMcpDiagnosticsTest : CoreTestBase() {
    private val token = "test-key-\"quotes\\slashes"
    private val merchant = "private-merchant"
    private val remark = "sensitive-remark"
    private val account = "private-account"
    private val payload = "Authorization: Bearer $token $merchant $remark $account"
    private val bill = BillInfoModel(id = 42, type = BillType.Expend, money = 17.0, time = 1700000000000,
        shopName = merchant, remark = remark, accountNameFrom = account, cateName = "餐饮")

    private suspend fun logsUntil(ready: (List<LogModel>) -> Boolean): List<LogModel> = withTimeout(5000) {
        var logs = db.logDao().loadPage(200, 0)
        while (!ready(logs)) {
            delay(10)
            logs = db.logDao().loadPage(200, 0)
        }
        val text = logs.joinToString { it.message } + ShadowLog.getLogs().joinToString { it.msg }
        for (secret in listOf(token, McpJsonRpc.gson.toJson(token), "test-key-", "Authorization", "Bearer ",
            FakeYiMuMcpServer.SECRET, merchant, remark, account, "hidden-path", "unsafe-response")) {
            assertFalse("unsafe field in logs", text.contains(secret, ignoreCase = true))
        }
        logs
    }

    /** 真实 OkHttp 连接事件和读写路径，失败点由套接字控制，不访问外网也不等待系统超时。 */
    private class TestSockets(val fail: IOException, val onRead: Boolean = false) : SocketFactory() {
        override fun createSocket(): Socket = object : Socket() {
            override fun connect(endpoint: SocketAddress, timeout: Int) {
                if (!onRead) throw fail
                super.connect(endpoint, timeout)
            }

            override fun getInputStream() = object : FilterInputStream(super.getInputStream()) {
                override fun read(bytes: ByteArray, off: Int, len: Int): Int = throw fail
            }
        }
        override fun createSocket(host: String, port: Int): Socket = error("unexpected DNS")
        override fun createSocket(host: InetAddress, port: Int): Socket = error("unexpected DNS")
        override fun createSocket(host: String, port: Int, local: InetAddress, bind: Int): Socket = error("unexpected bind")
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, bind: Int): Socket = error("unexpected bind")
    }

    @Test fun socketFailuresAreDistinguishedByPhaseWithoutLoggingExceptionText() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(payload))
            val failures = mapOf(
                "connect_timeout" to TestSockets(SocketTimeoutException(payload)),
                "connection_refused" to TestSockets(ConnectException(payload)),
                "timeout" to TestSockets(InterruptedIOException(payload)),
                "io_error" to TestSockets(IOException(payload)),
                "read_timeout" to TestSockets(SocketTimeoutException(payload), onRead = true),
            )
            for ((reason, sockets) in failures) {
                val client = McpHttpClient(server.url("/hidden-path").toString(), token, sockets)
                val error = runCatching { client.ping() }.exceptionOrNull() as McpException
                assertEquals(reason, error.reason)
                assertNull(error.cause)
            }
            val logs = logsUntil { logs -> logs.count { "method=initialize" in it.message } >= failures.size }
            for (reason in failures.keys) assertTrue(logs.any {
                it.level == LogLevel.WARN && "reason=$reason" in it.message && "ms=" in it.message
            })
        }
    }

    @Test fun httpErrorsProtocolErrorsAndFallbackNeverLogTheResponseOrCredentials() = runBlocking<Unit> {
        MockWebServer().use { server ->
            val cfg = YiMuMcpConfig(server.url("/hidden-path").toString(), token, enabled = true)
            for (code in listOf(500, 401, 200)) {
                server.enqueue(MockResponse().setResponseCode(code).setBody("unsafe-response $payload"))
                assertTrue(runCatching { YiMuMcpAPI.probe(cfg) }.exceptionOrNull() is McpException)
            }
            server.enqueue(MockResponse().setResponseCode(401).setBody(payload))
            assertTrue(YiMuAdapter { cfg }.syncBill(bill, LedgerSyncOptions(), UriLauncher { true }).success)
            val text = logsUntil { entries ->
                entries.count { it.level == LogLevel.WARN && "method=initialize" in it.message } == 4 &&
                    entries.count { "YiMuMcpAPI.call failed" in it.message } == 3 &&
                    entries.any { "fallback=URI" in it.message }
            }
                .joinToString("\n") { it.message }
            for (code in listOf(401, 500)) {
                assertTrue(text.contains("reason=http_$code"))
                assertTrue(text.contains("httpCode=$code"))
            }
            assertTrue("reason=protocol_invalid" in text)
            assertTrue("YiMuMcpAPI.call failed kind=AUTH" in text)
            assertTrue("localBillId=42 fallback=URI" in text)
        }
    }

    @Test fun successfulProbeCatalogPullAndWriteOnlyLogCountsAndReceiptIdentifiers() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            fake.config().seedBinding()
            val config = fake.config()
            YiMuMcpAPI.probe(config)
            YiMuMcpAPI.syncCatalog(config)
            fake.respond = { name, _ -> if (name == "query_bills") """{"data":[],"truncated":false}""" else null }
            YiMuMcpAPI.pullAndReview(config, 7)
            val adapter = YiMuAdapter { config }
            assertTrue(adapter.syncBill(bill, LedgerSyncOptions(), UriLauncher { false }).success)
            fake.nextToolResponse = args("write_log_id" to "https://example.invalid/hidden-path?remark=$remark",
                "bill_id" to "Authorization-$merchant", "summary" to payload).toString()
            val unsafe = adapter.syncBill(bill.copy(id = 43), LedgerSyncOptions(), UriLauncher { false })
            assertTrue(!unsafe.success && unsafe.needsReview)
            val logs = logsUntil { rows ->
                rows.any { "localBillId=43" in it.message } && rows.count { "method=" in it.message } >= 11 &&
                    rows.count { "YiMu " in it.message } >= 5
            }
            val text = logs.joinToString("\n") { it.message }
            for (method in listOf("initialize", "ping", "tools/list", "tools/call")) {
                assertTrue(logs.any { it.level == LogLevel.INFO && "method=$method" in it.message &&
                    "ms=" in it.message && "ok" in it.message })
            }
            assertFalse("notifications/initialized" in text)
            assertTrue("tool=add_bill" in text)
            assertTrue("tools=25 catalog=true query=true write=true refund=true" in text)
            assertTrue("syncCatalog books=2 categories=6 accounts=4 tags=2 ms=" in text)
            assertTrue("windowDays=7" in text && "fetched=0 new=0 pending=0" in text)
            assertTrue("localBillId=42 remoteId=R1 writeLogId=L1" in text)
            assertTrue("localBillId=43 remoteId=*** writeLogId=***" in text)
        }
    }

    @Test fun auditCannotExposeAnyPartOfQuotedTokenInBearerText() = runBlocking<Unit> {
        MockWebServer().use { server ->
            val cfg = YiMuMcpConfig(server.url("/mcp").toString(), token, enabled = true)
            server.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":1,"result":{}}"""))
            server.enqueue(MockResponse().setResponseCode(202))
            val audit = args("summary" to "Authorization: Bearer $token", "write_log_id" to "W1",
                "bill_id" to "B1", "before" to args("reason" to "Bearer $token"),
                "after" to args("detail" to "response $token", "nested" to args("token" to token).toString()))
            server.enqueue(MockResponse().setBody(args("jsonrpc" to "2.0", "id" to 2,
                "result" to args("structuredContent" to audit)).toString()))
            assertTrue(YiMuAdapter { cfg }.syncBill(bill, LedgerSyncOptions(), UriLauncher { false }).success)
            val record = requireNotNull(db.mcpWriteAuditDao().find("W1"))
            val stored = record.summary + record.beforeJson + record.afterJson
            for (part in listOf("test-key-", "quotes", "slashes", "Bearer", "Authorization")) {
                assertFalse(stored.contains(part))
            }
            assertTrue(stored.contains("\"version\":2"))
            logsUntil { rows -> rows.any { "tool=add_bill" in it.message } }
        }
    }

    @Test fun auditRedactsGsonAndPercentEscapedCredentialsBeforeStorage() {
        val gson = com.google.gson.Gson()
        for (secret in listOf(token + "==", "privateKey123==")) {
            val client = McpHttpClient(token = secret)
            val nested = gson.toJson(mapOf("token" to secret))
            val encoded = java.net.URLEncoder.encode(secret, "UTF-8")
            for (text in listOf(nested, gson.toJson(nested), gson.toJson(secret), encoded)) {
                assertEquals("***", client.redact(text))
                val before = args("detail" to text)
                assertEquals("""{"detail":"***"}""", client.auditJson(before))
            }
            assertEquals("W42", client.redact("W42"))
        }
    }

    @Test fun receiptDiagnosticsRejectNormalizedMerchantRemarkAndAccountEchoes() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            fake.config().seedBinding()
            val adapter = YiMuAdapter { fake.config() }
            val source = bill.copy(shopName = "  $merchant ", remark = " \t$remark  ", accountNameTo = "  $account  ")
            fake.nextToolResponse = args("bill_id" to merchant.uppercase(), "write_log_id" to remark.uppercase()).toString()
            val first = adapter.syncBill(source, LedgerSyncOptions(), UriLauncher { false })
            assertTrue(!first.success && first.needsReview)
            fake.nextToolResponse = args("bill_id" to "Remote_193", "write_log_id" to "id-$account").toString()
            val second = adapter.syncBill(source.copy(id = 43), LedgerSyncOptions(), UriLauncher { false })
            assertTrue(!second.success && second.needsReview)
            val text = logsUntil { rows -> rows.count { "YiMu syncBill MCP review" in it.message } == 2 }
                .joinToString("\n") { it.message }
            assertTrue("localBillId=42 remoteId=*** writeLogId=***" in text)
            assertTrue("localBillId=43 remoteId=Remote_193 writeLogId=***" in text)
            val audits = db.mcpWriteAuditDao().list()
            assertEquals(2, audits.size)
            assertTrue(audits.all { it.remoteBillId.isBlank() })
            for (field in listOf(merchant, remark, account)) {
                assertFalse(audits.toString().contains(field, ignoreCase = true))
            }
        }
    }

    @Test fun refusedDeleteFallbackAndUndoFailuresReportOnlyStrategyAndStepCounts() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            fake.config().seedBinding()
            val config = fake.config().copy(refundStrategy = "strategy_a")
            val original = ExternalBillModel(source = "yimu_mcp", remoteId = "O1", type = "expense",
                time = bill.time - 1000, money = bill.money, remark = remark, account = account)
            db.externalBillDao().insert(original)
            fake.refundOrigin = original
            fake.respond = { name, _ -> if (name == "delete_bill") args("success" to false,
                "error" to "不允许删除该账单", "remark" to payload).toString() else null }
            assertTrue(YiMuMcpAPI.executeRefund(bill.copy(type = BillType.IncomeRefund, extendData = "O1"), config).success)
            val match = YiMuMcpAPI.refundMatches().single()
            fake.rejectUndo = true
            assertTrue(runCatching { YiMuMcpAPI.undoRefundMatch(config, match.id) }.isFailure)
            fake.rejectUndo = false
            YiMuMcpAPI.undoRefundMatch(config, match.id)
            val logs = logsUntil { rows -> rows.count { "YiMu refund action=" in it.message } == 3 &&
                rows.any { "tool=delete_bill" in it.message } }
            assertTrue(logs.any { "action=write localBillId=42 strategy=B fallbackToB=true steps=2 ok" in it.message })
            assertTrue(logs.any { "action=undo" in it.message && "failed kind=TOOL" in it.message })
            assertTrue(logs.any { "action=undo" in it.message && "steps=2 ok" in it.message })
            assertTrue(logs.single { "tool=delete_bill" in it.message }.level == LogLevel.WARN)
        }
    }

    @Test fun explicitBusinessErrorStaysPrivateAndReleasesIntent() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            fake.respond = { tool, _ -> if (tool == "add_bill") args(
                "isError" to true, "message" to "已手动修改拒绝撤销 Bearer ${FakeYiMuMcpServer.SECRET}",
                "remark" to payload, "account" to account, "shopName" to merchant,
            ).toString() else null }
            val adapter = YiMuAdapter { fake.config() }
            val results = List(2) { adapter.syncBill(bill, LedgerSyncOptions()) { error("unexpected URI") } }
            assertTrue(results.all { !it.success && !it.needsReview })
            assertEquals(2, fake.calls.count { it.first == "add_bill" })
            val metadata = db.mcpWriteAuditDao().unresolved()
            assertTrue(metadata.isEmpty())
            val error = runCatching { McpJsonRpc.toolFailure(args("isError" to true,
                "message" to "已手动修改拒绝撤销 Bearer ${FakeYiMuMcpServer.SECRET} $payload"), writing = true)
            }.exceptionOrNull() as McpException
            assertEquals(McpException.Kind.TOOL, error.kind)
            assertEquals(McpException.ToolFailure.OTHER, error.toolFailure)
            val text = "$results $metadata $error"
            for (field in listOf(FakeYiMuMcpServer.SECRET, merchant, account, remark, "Bearer ", "Authorization", token)) {
                assertFalse("unsafe error metadata", text.contains(field, ignoreCase = true))
            }
            logsUntil { rows -> rows.any { "tool=add_bill" in it.message && it.level == LogLevel.WARN } }
        }
    }

    @Test fun encodedReceiptFieldsRetainLiteralEscapesUntilCredentialChecks() {
        val gson = com.google.gson.Gson()
        for (secret in listOf("test%20=quoted", "test+\"x\\z==", "test-mcp&key+")) {
            val client = McpHttpClient(token = secret)
            fun encode(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
            for (value in listOf(secret, gson.toJson(secret), encode(secret), encode(encode(secret)))) {
                assertEquals("***", client.redact(value))
                assertEquals("""{"detail":"***"}""", client.auditJson(args("detail" to value)))
            }
            val safe = "进度 80% + W-42"
            assertEquals(safe, client.redact(safe))
        }
    }
}
