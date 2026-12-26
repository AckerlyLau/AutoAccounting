package org.ezbook.server.ledger.yimu

import android.net.Uri
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.LedgerChannel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpHttpClient
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.shadows.ShadowLog
import java.time.LocalDate
import java.time.YearMonth

class YiMuMcpTest : CoreTestBase() {
    private val time = parseTime("2026-03-04 05:06:59")!!
    private val bill = BillInput("expense", 15.6, time, "餐饮", "早餐", "钱包", "家庭", "包子", listOf("早餐"))
    private val local = BillInfoModel(id = 5, type = BillType.Expend, time = time, money = 15.6, fee = 0.5,
        accountNameFrom = "钱包", accountNameTo = "信用卡", cateName = "餐饮-早餐", bookName = "家庭", tags = "早餐,",
        remark = "包子")
    private val options = LedgerSyncOptions()

    private fun scenario(block: suspend FakeYiMuMcpServer.() -> Unit) = runBlocking {
        FakeYiMuMcpServer().use { it.block() }
    }

    @Test fun handshakeSseAndCapabilityProbeUseTheSessionAndPersist() = scenario {
        val cfg = config()
        val adapter = YiMuAdapter { cfg }
        assertFalse(adapter.capabilities.supportsSilentWrite)
        val caps = YiMuMcpAPI.confirmBinding(cfg)
        assertTrue(caps.supportsSilentWrite && caps.supportsBillQuery && caps.supportsCatalogSync && caps.supportsRefundUpdate)
        assertEquals(caps, adapter.capabilities)
        assertEquals(listOf("initialize", "notifications/initialized", "ping", "tools/list"), methods.toList())
        val cache = db.ledgerSyncStateDao().get()!!
        assertTrue(JsonParser.parseString(cache.capabilitiesJson).asJsonObject["supportsSilentWrite"].asBoolean)
        availableTools = listOf("query_bills")
        val readOnly = YiMuMcpAPI.confirmBinding(cfg)
        assertTrue(readOnly.supportsBillQuery && !readOnly.supportsSilentWrite)
        assertFalse(adapter.capabilities.supportsCatalogSync)
    }

    @Test fun rejectsLanAndMalformedEndpointsBeforeSendingAndDoesNotFollowRedirects() = scenario {
        val secret = FakeYiMuMcpServer.SECRET
        listOf("https://example.com/mcp", "http://10.0.0.4/mcp", "http://192.168.1.2/mcp",
            "file:///mcp", "ftp://localhost/mcp", "http://localhost@127.0.0.1/mcp", "http://127.0.0.2",
            "http://127.1", "http://localhost.evil", "http://127.0.0.1/mcp?token=$secret",
            "http://$secret@localhost").forEach { url ->
            val failure = runCatching { McpHttpClient(url, secret).ping() }.exceptionOrNull()
            assertTrue(failure is SecurityException)
            assertFalse(failure.toString().contains(secret))
        }
        McpHttpClient.validateEndpoint("http://[::1]:8067/mcp")
        McpHttpClient.validateEndpoint("https://192.168.2.1", false)
        assertEquals(0, server.requestCount)
        redirect = true
        assertTrue(runCatching { YiMuMcpClient(config()).ping() }.exceptionOrNull() is McpException)
        assertEquals(1, server.requestCount)
    }

    @Test fun authorizationAndBusinessErrorsAndAuditNeverEchoBearer() = scenario {
        val secret = FakeYiMuMcpServer.SECRET
        val error = runCatching { YiMuMcpAPI.probe(config().copy(token = secret + "bad")) }.exceptionOrNull() as McpException
        assertEquals(401, error.code)
        assertFalse(error.stackTraceToString().contains(secret))
        assertFalse(db.ledgerSyncStateDao().get().toString().contains(secret))
        val client = YiMuMcpClient(config())
        val result = client.addBill(bill, 2)
        assertFalse(result.toString().contains(secret))
        val audit = db.mcpWriteAuditDao().byLocalBill(2).single()
        assertFalse(audit.toString().contains(secret))
        assertTrue(audit.beforeJson.contains("\"version\":2"))
        assertFalse(config().toString().contains(secret))
        rejectUndo = true
        val denial = runCatching { McpAuditService(client).undo(result.writeLogId) }.exceptionOrNull() as McpException
        assertTrue(denial.message!!.contains("手动修改"))
        assertFalse(denial.stackTraceToString().contains(secret))
        assertFalse(McpAuditService.list().single().undone)
        assertFalse(ShadowLog.getLogs().any { it.msg.contains(secret) })
    }

    @Test fun jsonPaginationUsesServerOffsetAndRejectsNonProgress() = scenario {
        wrapSse = false
        val client = YiMuMcpClient(config())
        val rows = client.queryAllBills(BillQuery(startDate = LocalDate.of(2026, 1, 2),
            endDate = LocalDate.of(2026, 2, 3), includeExcluded = true, account = "零钱"))
        assertEquals(listOf(0, 500, 1000), calls.map { it.second["offset"].asInt })
        assertEquals(1021, rows.size)
        assertEquals("1020", rows.last().remoteId)
        assertEquals(15.6, rows.first().money, 0.0)
        assertTrue(rows.first().isExcluded)
        assertEquals("2026-01-02", last("query_bills").str("start_date"))
        assertEquals("2026-02-03", last("query_bills").str("end_date"))
        assertTrue(runCatching { BillQuery(limit = 501) }.isFailure)
        stallPage = true
        assertTrue(runCatching { client.queryAllBills(BillQuery(limit = 2)) }.exceptionOrNull() is McpException)
    }

    @Test fun catalogIsCompleteAndFailureDoesNotEraseThePreviousSnapshot() = scenario {
        val result = YiMuMcpAPI.syncCatalog(config())
        assertEquals(CatalogResult("家庭", 2, 6, 4, 2), result)
        assertEquals("家庭", db.settingDao().query(Setting.DEFAULT_BOOK_NAME)!!.value)
        assertEquals(setOf("10", "9"), db.bookNameDao().load().map { it.remoteId }.toSet())
        val categories = db.categoryDao().all().filter { it.remoteBookId == "10" }
        val root = categories.single { it.name == "餐饮" }
        assertFalse(root.isChild())
        val child = categories.single { it.name == "早餐" }
        assertTrue(child.isChild())
        assertEquals(root.remoteId, child.remoteParentId)
        assertEquals(BillType.Income, categories.single { it.name == "工资" }.type)
        assertFalse(last("list_accounts")["include_investments"].asBoolean)
        val card = db.assetsDao().query("信用卡")!!
        assertEquals(AssetsType.CREDIT, card.type)
        assertEquals(7, JsonParser.parseString(card.extras).asJsonObject["bill_day"].asInt)
        assertEquals(AssetsType.BORROWER, db.assetsDao().query("小张")!!.type)
        assertEquals(AssetsType.CREDITOR, db.assetsDao().query("小赵")!!.type)
        assertEquals("交通", db.tagDao().queryByName("地铁")!!.group)
        val synced = db.ledgerSyncStateDao().get()!!.lastCatalogSyncTime
        assertTrue(synced > 0)
        db.settingDao().set(Setting.DEFAULT_BOOK_NAME, "副账本")
        brokenCatalog = true
        assertTrue(runCatching { YiMuMcpAPI.syncCatalog(config()) }.isFailure)
        assertEquals(synced, db.ledgerSyncStateDao().get()!!.lastCatalogSyncTime)
        assertEquals(2, db.tagDao().count())
        brokenCatalog = false
        assertEquals("副账本", YiMuMcpAPI.syncCatalog(config()).defaultBook)
    }

    @Test fun addTransferAndRefundAreSilentAndMirroredWithAudit() = scenario {
        val adapter = YiMuAdapter { config() }
        var nextId = 5L
        suspend fun write(type: BillType) = adapter.syncBill(local.copy(id = nextId++, type = type), options) { error("URI") }
        val result = write(BillType.Expend)
        assertEquals(LedgerChannel.MCP, result.channel)
        assertEquals("R1", result.remoteId)
        assertEquals("L1", result.writeLogId)
        assertEquals("self_written", db.externalBillDao().find("yimu_mcp", "R1")!!.origin)
        val expense = last("add_bill")
        assertEquals("餐饮", expense.str("category"))
        assertEquals("早餐", expense.str("sub_category"))
        assertEquals("2026-03-04 05:06", expense.str("time"))
        assertTrue(expense.flag("create_tags"))
        assertTrue(write(BillType.Income).success)
        assertFalse(last("add_bill").has("sub_category"))
        assertTrue(write(BillType.Transfer).success && write(BillType.ExpendRepayment).success)
        val transfer = last("add_transfer")
        assertEquals(setOf("from_account", "to_account", "amount", "fee", "time", "remark"), transfer.keySet())
        assertEquals("2026-03-04 05:06", transfer.str("time"))
        assertEquals(0.0, transfer.number("fee"), 0.0)
        assertTrue(write(BillType.IncomeRefund).success)
        val refund = last("add_bill")
        assertEquals("income", refund.str("type"))
        assertTrue(refund.str("remark").contains("退款"))
        assertEquals("退款", refund.str("category"))
        assertTrue(refund.items("tags").any { it.asString == "退款" })
        assertEquals(5, db.externalBillDao().count())
        for (id in 5L..9L) assertEquals(1, db.mcpWriteAuditDao().byLocalBill(id).size)
    }

    @Test fun noServiceAtEndpointFallsBackOrLeavesPending() = runBlocking {
        val closed = java.net.ServerSocket(0).use { it.localPort }
        var cfg = YiMuMcpConfig("http://127.0.0.1:$closed/mcp", "privateToken", enabled = true)
        val adapter = YiMuAdapter { cfg }
        assertEquals(LedgerChannel.URI, adapter.syncBill(local, options) { true }.channel)
        cfg = cfg.copy(fallbackUri = false)
        assertFalse(adapter.syncBill(local, options) { error("unexpected") }.success)
    }

    @Test fun unauthorizedFallbackNeverDropsRefundAndBusinessRejectionNeverDuplicates() = scenario {
        var cfg = config().copy(token = "incorrect")
        val adapter = YiMuAdapter { cfg }
        val refund = local.copy(type = BillType.IncomeRefund)
        var uri: Uri? = null
        val result = adapter.syncBill(refund, options) { uri = it; true }
        assertTrue(result.success && result.channel == LedgerChannel.URI)
        assertEquals("收入", uri!!.getQueryParameter("parentCategory"))
        assertEquals("退款", uri.getQueryParameter("childCategory"))
        assertTrue(uri.getQueryParameter("tags")!!.contains("退款"))
        assertTrue(YiMuSelfWrites.contains(fingerprint("家庭", "income", 15.6, time / 60_000, "钱包", "", "退款 包子")))
        cfg = cfg.copy(fallbackUri = false)
        assertFalse(adapter.syncBill(refund, options) { error("unexpected") }.success)
        cfg = config()
        failWrite = true
        assertFalse(adapter.syncBill(local, options) { error("unexpected") }.success)
        assertEquals(0, db.mcpWriteAuditDao().list().size)
        cfg = config().copy(enabled = false)
        assertTrue(adapter.syncBill(refund, options) { true }.success)
    }

    @Test fun nestedFailuresNeverCommitOrUndoEvenIfOuterEnvelopeSaysSuccess() = scenario {
        val cfg = config()
        val adapter = YiMuAdapter { cfg }
        nextToolResponse = """{"success":true,"data":{"success":false,"error":"拒绝写入","write_log_id":"e1","bill_id":"bad"}}"""
        assertFalse(adapter.syncBill(local, options) { error("unexpected") }.success)
        assertEquals(0, db.externalBillDao().count())
        val pending = db.mcpWriteAuditDao().unresolved().single()
        assertTrue(pending.remoteBillId.isBlank())
        YiMuMcpAPI.dismiss(pending)
        nextToolResponse = """{"success":true,"data":{"write_log_id":"ok1","bill_id":"bill1"}}"""
        val written = adapter.syncBill(local, options) { error("unexpected") }
        assertTrue(written.success)
        nextToolResponse = """{"data":{"success":false,"message":"账单已手动修改，拒绝撤销","write_log_id":"ok1"}}"""
        val error = runCatching { YiMuMcpAPI.undo(cfg, written.writeLogId) }.exceptionOrNull()
        assertTrue(error is McpException && error.message!!.contains("手动修改"))
        assertFalse(db.mcpWriteAuditDao().forWrite("ok1").single().undone)
        assertEquals(1, db.externalBillDao().count())
    }

    @Test fun incompleteAddRetainsUndoHandleButDoesNotReportSyncedOrRetry() = scenario {
        val cfg = config()
        val adapter = YiMuAdapter { cfg }
        nextToolResponse = """{"success":true,"write_log_id":"orphan"}"""
        repeat(2) {
            assertFalse(adapter.syncBill(local, options) { error("unexpected fallback") }.success)
        }
        assertEquals(1, calls.size)
        assertEquals("orphan", McpAuditService.list().single().writeLogId)
        assertEquals(0, db.externalBillDao().count())
        YiMuMcpAPI.undo(cfg, "orphan")
        assertTrue(adapter.syncBill(local, options) { error("unexpected fallback") }.success)
    }

    @Test fun outstandingReceiptGuardsBothChannelsUntilUndo() = scenario {
        val cfg = config()
        var live = cfg
        val adapter = YiMuAdapter { live }
        nextToolResponse = """{"success":true,"write_log_id":"check"}"""
        val refund = local.copy(type = BillType.IncomeRefund)
        var uriCount = 0
        suspend fun save() = adapter.syncBill(refund, options) { uriCount++; true }
        assertFalse(save().success)
        live = cfg.copy(enabled = false)
        assertFalse(save().success)
        live = cfg.copy(silentWrite = false)
        assertFalse(save().success)
        assertEquals(1, calls.size)
        assertEquals(0, uriCount)
        YiMuMcpAPI.undo(cfg, "check")
        assertTrue(save().success)
        assertEquals(1, uriCount)
    }

    @Test fun explicitUndoDenialsAndAmbiguousAnswersCannotRemoveMirrors() = scenario {
        val c = YiMuMcpClient(config())
        val written = c.addBill(bill, local.id)
        val id = written.writeLogId
        for (denial in listOf(
            """{"write_log_id":"$id","undone":0,"message":"账单已修改"}""",
            """{"write_log_id":"$id","success":true,"data":{"undone":"0"}}""",
            """{"undone":"false","data":{"undone":true}}""",
            """{"write_log_id":"$id"}""",
            """{"ok":1,"undone_write_log_id":"other"}""",
        )) {
            nextToolResponse = denial
            assertTrue(runCatching { c.undoWrite(id) }.isFailure)
            assertFalse(db.mcpWriteAuditDao().forWrite(id).single().undone)
            assertEquals(1, db.externalBillDao().count())
            db.mcpWriteAuditDao().unresolved().forEach { YiMuMcpAPI.dismiss(it) }
        }
        nextToolResponse = """{"undone":1}"""
        c.undoWrite(id)
        assertTrue(db.mcpWriteAuditDao().forWrite(id).single().undone)
        assertEquals(0, db.externalBillDao().count())
    }

    @Test fun batchFailureWithLogKeepsUnresolvedIntentInsteadOfAuthorizingUndo() = scenario {
        val c = YiMuMcpClient(config())
        val batch = listOf(bill, bill.copy(amount = 36.8))
        nextToolResponse = """{"success":true,"write_log_id":"partial","bill_ids":["a","b"],"results":[
            {"bill_id":"a","success":true},{"bill_id":"b","data":{"ok":0,"error":"拒绝"}}
        ]}"""
        assertTrue(runCatching { c.addBills(batch, 17) }.exceptionOrNull() is McpException)
        assertEquals(0, db.externalBillDao().count())
        val audit = McpAuditService.list().single()
        assertTrue(audit.remoteBillId.isBlank() && !audit.undone)
        assertTrue(db.mcpWriteAuditDao().hasUnconfirmedAdd(17))
        assertTrue(audit.writeLogId.startsWith("local-review:"))
        assertTrue(runCatching { c.undoWrite("partial") }.isFailure)
        assertTrue(runCatching { c.addBills(batch, 17) }.isFailure)
        assertEquals(listOf("add_bills"), calls.map { it.first })
        YiMuMcpAPI.dismiss(audit)
        nextToolResponse = """{"write_log_id":"fresh","results":[{"bill_id":"a","success":true},{"bill_id":"b","ok":true}]}"""
        assertEquals(listOf("a", "b"), c.addBills(batch, 17).remoteIds)
        assertEquals(2, db.externalBillDao().count())
    }

    @Test fun invalidBatchIdsNeverCreatePartialMirrors() = scenario {
        val client = YiMuMcpClient(config())
        for (ids in listOf(listOf("1"), listOf("1", "1"), listOf("", "2"))) {
            nextToolResponse = args("write_log_id" to "batch", "bill_ids" to ids).toString()
            val error = runCatching { client.addBills(listOf(bill, bill)) }.exceptionOrNull()
            assertTrue(error is McpException && error.kind == McpException.Kind.AUDIT)
            assertEquals(0, db.externalBillDao().count())
        }
    }

    @Test fun tagOnlyAndPatchLimitFieldsAndReverseUndoPreservesAudit() = scenario {
        val client = YiMuMcpClient(config())
        assertTrue(runCatching { BillPatch(type = "income") }.isFailure)
        assertTrue(runCatching { client.updateBill("1", BillPatch()) }.isFailure)
        assertTrue(runCatching { client.setBillTags(List(101) { "$it" }, listOf("A")) }.isFailure)
        assertTrue(runCatching { client.addBills(List(51) { bill }) }.isFailure)
        assertTrue(runCatching { client.listWriteLog(51) }.isFailure)
        val a = client.updateBill("1", BillPatch(remark = "新备注"))
        assertEquals(setOf("id", "remark"), last("update_bill").keySet())
        val b = client.setBillTags(listOf("1"), listOf("退款"))
        assertTrue(last("set_bill_tags").flag("create_tags"))
        assertEquals(listOf("L2", "L1"), YiMuMcpAPI.audits().map { it.writeLogId })
        YiMuMcpAPI.undo(config(), listOf(a.writeLogId, b.writeLogId))
        assertEquals(listOf("L2", "L1"), calls.filter { it.first == "undo_write" }.map { it.second.str("id") })
        assertTrue(YiMuMcpAPI.audits().all { it.undone })
        client.undoWrite("L1")
        assertEquals(2, calls.count { it.first == "undo_write" })
        val batch = client.addBills(listOf(bill, bill.copy(amount = 19.8)))
        assertEquals(2, db.externalBillDao().count())
        client.undoWrite(batch.writeLogId)
        assertEquals(0, db.externalBillDao().count())
        assertEquals("L1", client.listWriteLog().single().id)
        client.deleteBill("1")
        assertEquals("delete_bill", McpAuditService.list().first().action)
    }

    @Test fun processWideMutexAlsoSerializesMultipleClients() = scenario {
        delayWrite = true
        kotlinx.coroutines.coroutineScope {
            List(4) { async(Dispatchers.IO) { YiMuMcpClient(config()).addBill(bill) } }.awaitAll()
        }
        assertEquals(1, maxConcurrent.get())
        assertEquals(4, db.mcpWriteAuditDao().list().size)
    }

    @Test fun remainingDetailAndStatToolsHaveTypedResults() = scenario {
        val c = YiMuMcpClient(config())
        val p = Period(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 31))
        assertEquals("1", c.queryAccountFlow("卡", p).single().id)
        assertEquals(18.0, c.listDebts().single().amount, 0.0)
        assertEquals("1", c.listReimbursements().single().billId)
        assertEquals("A", c.listInvestments().single().name)
        assertEquals(18.0, c.queryInvestmentRecords("卡", p).single().amount, 0.0)
        assertEquals(3.0, c.getOverview(p).balance, 0.0)
        assertEquals(18.0, c.getCategoryStats(p).single().amount, 0.0)
        assertEquals("A", c.getTagStats(p).single().name)
        assertEquals("A", c.getTimeStats(p).single().name)
        assertEquals(200.0, c.getBudget(YearMonth.of(2026, 1)).total, 0.0)
        assertEquals(5.0, c.comparePeriods(p, p).current.expense, 0.0)
        assertEquals("A", c.getUpcoming().single().name)
    }

    @Test fun negativeFeeIsSentAsPositiveAndDiscountIsNotAFee() = scenario {
        val adapter = YiMuAdapter { config() }
        for ((index, fee) in listOf(-1.75, 2.50, 0.0).withIndex()) {
            assertTrue(adapter.syncBill(local.copy(id = 50L + index, fee = fee, type = BillType.Transfer), options) { false }.success)
            val payload = last("add_transfer")
            assertEquals(if (fee < 0) -fee else 0.0, payload.number("fee"), 0.0)
            assertFalse(payload.has("book"))
        }
    }

    @Test fun connectionReusesSessionAndColdCapabilitiesRespectTheLiveFlags() = scenario {
        val base = config()
        val readOnly = base.copy(refundCategory = "changed", reviewMode = "off", silentWrite = false, fallbackUri = false)
        YiMuMcpAPI.confirmBinding(base)
        val client = YiMuConnection.client(base)
        assertSame(client, YiMuConnection.client(readOnly))
        YiMuConnection.client(readOnly).ping()
        assertEquals(1, methods.count { it == "initialize" })
        assertNotSame(client, YiMuConnection.client(base.copy(token = "other")))
        assertFalse(YiMuConnection.capabilities(base.copy(token = "other")).supportsCatalogSync)
        val fresh = YiMuConnection.client(readOnly, reconnect = true)
        assertNull(fresh.capabilities)
        val restored = YiMuConnection.capabilities(readOnly)
        assertTrue(restored.supportsCatalogSync && restored.supportsBillQuery)
        assertFalse(restored.supportsSilentWrite)
        assertTrue(YiMuConnection.capabilities(base).supportsSilentWrite)
        assertFalse(YiMuConnection.capabilities(base.copy(enabled = false)).supportsCatalogSync)
        assertFalse(db.ledgerSyncStateDao().get()!!.capabilitiesJson.contains(base.token))
        db.ledgerSyncStateDao().saveCapabilities("""{"supportsCatalogSync":true}""", 1)
        // 早期无连接指纹的能力不能沿用到已确认的连接。
        assertFalse(YiMuConnection.capabilities(base).supportsCatalogSync)
        db.ledgerSyncStateDao().saveCapabilities("invalid", 2)
        assertFalse(YiMuConnection.capabilities(base).supportsCatalogSync)
    }

    @Test fun taintedBatchAndTransferIdsKeepOnlySafeReviewHandles() = scenario {
        val c = YiMuMcpClient(config())
        val note = "PrivateMemoQ90"
        val account = "AccountQ80"
        val batch = listOf(bill, bill.copy(remark = note))
        nextToolResponse = """{"write_log_id":"ok-1","bill_ids":["b1","$note"]}"""
        val failure = runCatching { c.addBills(batch, 20) }.exceptionOrNull()
        assertTrue(failure is McpException && failure.kind == McpException.Kind.AUDIT)
        assertTrue(db.mcpWriteAuditDao().hasUnconfirmedAdd(20))
        assertFalse(note in McpAuditService.list().toString())
        assertEquals(0, db.externalBillDao().count())
        c.undoWrite("ok-1")
        assertFalse(db.mcpWriteAuditDao().hasUnconfirmedAdd(20))

        nextToolResponse = """{"write_log_id":"prefix_$account","bill_id":"F2"}"""
        val result = YiMuAdapter { config() }.syncBill(
            local.copy(id = 21, type = BillType.Transfer, accountNameTo = account), options,
        ) { error("unexpected fallback") }
        assertTrue(!result.success && result.needsReview)
        val review = db.mcpWriteAuditDao().byLocalBill(21).single()
        assertFalse(account in review.toString() + result)
        assertTrue(McpAuditService.requiresManualReview(review.writeLogId))
        assertTrue(db.mcpWriteAuditDao().hasUnconfirmedAdd(21))
        assertTrue(runCatching { c.undoWrite(review.writeLogId) }.isFailure)
        McpAuditService.dismiss(review.writeLogId)
        assertFalse(db.mcpWriteAuditDao().hasUnconfirmedAdd(21))
        assertEquals(3, calls.size)
    }

    @Test fun acceptedAddsWithUnusableLogIdsCannotReplayAcrossChannels() = scenario {
        var cfg = config()
        val adapter = YiMuAdapter { cfg }
        val malformed = listOf(null, " ", true, listOf("X"), mapOf("id" to "ignored"), "null")
        for ((i, field) in malformed.withIndex()) {
            val model = local.copy(id = 400L + i, type = if (i % 2 == 0) BillType.Expend else BillType.Transfer)
            cfg = config()
            nextToolResponse = args("success" to true, "bill_id" to "approved-$i", "write_log_id" to field).toString()
            suspend fun save() = adapter.syncBill(model, options) { error("unsafe URI retry") }
            val original = save()
            assertTrue(!original.success && original.needsReview)
            val row = db.mcpWriteAuditDao().byLocalBill(model.id).single()
            assertTrue(McpAuditService.requiresManualReview(row.writeLogId))
            assertTrue(db.mcpWriteAuditDao().hasUnconfirmedAdd(model.id))
            assertFalse(save().success)
            cfg = cfg.copy(enabled = false)
            assertFalse(save().success)
            assertEquals(i + 1, calls.size)
            McpAuditService.dismiss(row.writeLogId)
            assertFalse(db.mcpWriteAuditDao().hasUnconfirmedAdd(model.id))
        }
        assertEquals(0, db.externalBillDao().count())
    }
}
