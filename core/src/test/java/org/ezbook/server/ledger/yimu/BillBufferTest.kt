package org.ezbook.server.ledger.yimu

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DataType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.DuplicateResolution.*
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class BillBufferTest : CoreTestBase() {
    private val time = parseTime("2026-06-02 00:03")!!
    private val local = BillInfoModel(type = BillType.Expend, time = time, money = 27.0,
        accountNameFrom = "尾号1234", bookName = "家庭", shopName = "商户", shopItem = "商品", tags = "新",
        cateName = "餐饮-午餐", state = BillState.Edited, syncError = "上次同步失败")
    private val remote = ExternalBillModel(source = "yimu_mcp", remoteId = "manual", time = time - 240_000,
        money = 27.0, type = "expense", account = "卡1234", bookName = "家庭", category = "其他", tagsJson = """["旧"]""")
    private val notices = mutableListOf<ExternalBillModel>()
    private val dao get() = db.externalBillDao()
    private val links get() = db.mcpWriteAuditDao()

    private fun scenario(test: suspend FakeYiMuMcpServer.() -> Unit) = runBlocking {
        FakeYiMuMcpServer().use { fake ->
            YiMuReviewPipeline.onPending = { notices.add(it) }
            fake.respond = { tool, _ -> if (tool == "query_bills") remote.queryResponse() else null }
            try { fake.test() } finally { YiMuReviewPipeline.onPending = null }
        }
    }

    private suspend fun save(bill: BillInfoModel = local) = BillAPI.get(BillAPI.put(bill.copy()))!!
    private suspend fun FakeYiMuMcpServer.submit(bill: BillInfoModel, cfg: YiMuMcpConfig = config()) =
        YiMuAdapter { cfg }.syncBill(bill, LedgerSyncOptions()) { error("unexpected URI") }

    private suspend fun FakeYiMuMcpServer.detect(bill: BillInfoModel): ExternalBillModel {
        val result = submit(bill)
        assertFalse(result.success)
        assertTrue(result.duplicateSuspected && result.reason.contains("账单缓冲区"))
        assertEquals(bill, BillAPI.get(bill.id))
        return YiMuMcpAPI.bufferReviews(Long.MAX_VALUE).single()
    }

    @Test fun doubleSubmitCreatesOneTraceAndKeepRemoteArchivesWithoutWriting() = scenario {
        val source = db.dataDao().insert(AppDataModel().apply { app = "original" })
        val bill = save(local.copy(appDataId = source))
        val row = detect(bill)
        assertEquals(row, detect(bill))
        assertEquals(listOf("query_bills"), calls.map { it.first })
        assertEquals("2026-06-01", last("query_bills").str("start_date"))
        assertEquals("2026-06-02", last("query_bills").str("end_date"))
        assertEquals(row.id, notices.single().id)
        val patch = JsonParser.parseString(row.suggestedPatchJson).asJsonObject
        assertEquals(bill.id, patch["localBillId"].asLong)
        assertEquals("pre_insert", patch.str("origin"))
        assertEquals("local", patch.str("recommended"))
        assertEquals(bill.shopName, patch.str("shopName"))
        val data = db.dataDao().byId(patch["appDataId"].asLong)!!
        assertEquals(DataType.DATA, data.type)
        assertEquals("com.wangc.bill", data.app)
        assertEquals("一木·疑似重复", data.rule)
        assertTrue(data.match)
        assertEquals(remote.remoteId, JsonParser.parseString(data.data).str("remoteId"))
        assertEquals(source, BillAPI.get(bill.id)!!.appDataId)
        assertTrue(YiMuMcpAPI.resolveDuplicate(config(), row.id, KEEP_REMOTE).success)
        assertEquals(bill.copy(state = BillState.Synced, syncError = ""), BillAPI.get(bill.id))
        assertEquals("ignored", dao.byId(row.id)!!.reviewState)
        assertEquals("", dao.byId(row.id)!!.suggestedPatchJson)
        assertEquals(remote.remoteId, links.activeForBill(bill.id).single().remoteBillId)
        assertFalse(YiMuMcpAPI.resolveDuplicate(config(), row.id, KEEP_BOTH).success)
        assertEquals(1, calls.size)
    }

    @Test fun keepBothRetriesRefusedSubmissionWithoutRecheckingOrPrematureArchive() = scenario {
        val bill = save()
        val row = detect(bill)
        failWrite = true
        val failure = YiMuMcpAPI.resolveDuplicate(config(), row.id, KEEP_BOTH)
        assertFalse(failure.success)
        assertTrue(failure.reason.isNotBlank())
        assertEquals(row, dao.byId(row.id))
        assertEquals(bill, BillAPI.get(bill.id))
        assertTrue(links.list().isEmpty())
        failWrite = false
        val result = YiMuMcpAPI.resolveDuplicate(config(), row.id, KEEP_BOTH)
        assertTrue(result.success)
        assertEquals(listOf("query_bills", "add_bill", "add_bill"), calls.map { it.first })
        assertNotEquals(remote.remoteId, result.remoteId)
        assertEquals(result.remoteId, links.activeForBill(bill.id).single().remoteBillId)
        assertEquals("ignored", dao.byId(row.id)!!.reviewState)
        assertEquals(BillState.Synced, BillAPI.get(bill.id)!!.state)
        assertEquals("", BillAPI.get(bill.id)!!.syncError)
        assertEquals(1, notices.size)
    }

    @Test fun updateDecisionResumesAfterTagFailureAndLinksOnlyOnSuccess() = scenario {
        val bill = save()
        val row = detect(bill)
        respond = { tool, _ -> if (tool == "set_bill_tags") """{"ok":false}""" else null }
        assertFalse(YiMuMcpAPI.resolveDuplicate(config(), row.id, UPDATE_REMOTE_WITH_LOCAL).success)
        assertEquals("duplicate_suspected", dao.byId(row.id)!!.reviewState)
        assertEquals(bill, BillAPI.get(bill.id))
        assertTrue(links.list().isEmpty())
        respond = null
        assertTrue(YiMuMcpAPI.resolveDuplicate(config(), row.id, UPDATE_REMOTE_WITH_LOCAL).success)
        assertEquals(listOf("query_bills", "update_bill", "set_bill_tags", "set_bill_tags"), calls.map { it.first })
        val stored = dao.byId(row.id)!!
        assertEquals("applied", stored.reviewState)
        assertEquals(listOf("新"), stored.tagNames())
        assertEquals("餐饮", stored.category)
        assertEquals("午餐", stored.subCategory)
        assertEquals("manual", links.activeForBill(bill.id).single().remoteBillId)
        assertEquals(BillState.Synced, BillAPI.get(bill.id)!!.state)
    }

    @Test fun cacheInterceptsEvenWhenMcpAuthenticationFails() = scenario {
        dao.insert(remote)
        val bill = save()
        val cfg = config().copy(token = "incorrect")
        val result = submit(bill, cfg)
        assertTrue(result.duplicateSuspected)
        assertTrue(calls.isEmpty())
        assertEquals("duplicate_suspected", notices.single().reviewState)
        val failed = YiMuMcpAPI.resolveDuplicate(cfg, notices.single().id, KEEP_BOTH) { error("unexpected URI") }
        assertFalse(failed.success)
        assertEquals(bill, BillAPI.get(bill.id))
        assertEquals(1, dao.pending().size)
    }

    @Test fun accountConflictAndDisabledGroupingDoNotBlockNewBills() = scenario {
        assertTrue(submit(save(local.copy(accountNameFrom = "卡9876"))).success)
        db.settingDao().set(Setting.AUTO_GROUP, "false")
        assertTrue(submit(save()).success)
        assertTrue(notices.isEmpty())
        assertEquals(listOf("query_bills", "add_bill", "add_bill"), calls.map { it.first })
    }

    @Test fun sentinelRespectsConfiguredWindowAndKeepsBothAlreadySubmittedRecords() = scenario {
        val synced = save(local.copy(state = BillState.Synced, syncError = ""))
        linkBill(synced.id, "own")
        db.settingDao().set(Setting.AUTO_GROUP_TIME_THRESHOLD, "220")
        val pipe = YiMuReviewPipeline(YiMuMcpClient(config())) { ReviewSuggestion() }
        assertEquals("none", pipe.process(remote.copy(remoteId = "far"))!!.reviewState)
        db.settingDao().set(Setting.AUTO_GROUP_TIME_THRESHOLD, "250")
        val puller = YiMuBillPuller(YiMuMcpClient(config()), pipe) { time }
        val review = puller.pullAndReview(1).newBills.single()
        assertEquals("duplicate_suspected", review.reviewState)
        assertEquals(0, puller.pullAndReview().newBills.size)
        assertEquals(1, notices.size)
        assertTrue(YiMuMcpAPI.resolveDuplicate(config(), review.id, KEEP_BOTH).success)
        assertEquals(listOf("query_bills", "query_bills"), calls.map { it.first })
        assertEquals(synced, BillAPI.get(synced.id))
        assertEquals("own", links.activeForBill(synced.id).single().remoteBillId)
    }

    @Test fun sentinelRetainingLinkedOriginalOnlyDeletesRedundantRemoteAfterVerification() = scenario {
        val synced = save(local.copy(state = BillState.Synced, syncError = ""))
        linkBill(synced.id, "own")
        val review = YiMuReviewPipeline(YiMuMcpClient(config())).process(remote)!!
        assertFalse(YiMuMcpAPI.resolveDuplicate(config(), review.id, UPDATE_REMOTE_WITH_LOCAL).success)
        assertEquals(1, dao.pending().size)
        refundOrigin = remote.copy(remoteId = "own")
        assertTrue(YiMuMcpAPI.resolveDuplicate(config(), review.id, UPDATE_REMOTE_WITH_LOCAL).success)
        assertEquals(listOf("query_bills", "query_bills", "delete_bill"), calls.map { it.first })
        assertEquals("manual", last("delete_bill").str("id"))
        assertNull(dao.byId(review.id))
        assertEquals("own", links.activeForBill(synced.id).single().remoteBillId)
        assertEquals(synced, BillAPI.get(synced.id))
    }

    @Test fun silentWindowRefreshKeepsOutstandingReviewsAndAllowsLaterSentinel() = scenario {
        val cfg = config().copy(silentWrite = false)
        val capabilities = YiMuAdapter { cfg }.capabilities
        assertTrue(capabilities.isBidirectionalMcp && capabilities.supportsDirectRemoteEdit)
        assertFalse(YiMuAdapter { cfg.copy(enabled = false) }.capabilities.isBidirectionalMcp)
        dao.insert(remote.copy(remoteId = "gone"))
        dao.insert(remote.copy(remoteId = "pending", reviewState = "pending"))
        val reader = YiMuLedgerReader(cfg)
        val view = reader.listGrouped(year = 2026, month = 6)
        assertTrue(view.fromRemote && !view.degraded)
        assertNull(dao.find(remote.source, "gone"))
        assertNotNull(dao.find(remote.source, "pending"))
        assertEquals("history", dao.find(remote.source, remote.remoteId)!!.origin)
        val pipe = YiMuReviewPipeline(YiMuMcpClient(cfg), "suggest") { ReviewSuggestion(category = "新分类") }
        val row = pipe.process(remote)!!
        assertEquals("pending", row.reviewState)
        reader.listGrouped(year = 2026, month = 6)
        assertNull(pipe.process(remote))
        val patch = JsonParser.parseString(row.suggestedPatchJson).asJsonObject
        assertEquals("一木·分类复核", db.dataDao().byId(patch["appDataId"].asLong)!!.rule)
        assertEquals(row.id, notices.single().id)
        assertEquals(row.suggestedPatchJson, dao.byId(row.id)!!.suggestedPatchJson)
        assertTrue(calls.all { it.first == "query_bills" })
    }

    @Test fun transferCannotBePatchedButCanBeKeptSeparatelyAfterConfirmation() = scenario {
        val transfer = remote.copy(type = "transfer", toAccount = "余额")
        respond = { name, _ -> if (name == "query_bills") transfer.queryResponse() else null }
        val bill = save(local.copy(type = BillType.Transfer, accountNameTo = "余额", state = BillState.Wait2Edit))
        val row = detect(bill)
        val unsupported = YiMuMcpAPI.resolveDuplicate(config(), row.id, UPDATE_REMOTE_WITH_LOCAL)
        assertFalse(unsupported.success)
        assertTrue("转账" in unsupported.reason)
        assertEquals(row, dao.byId(row.id))
        assertEquals(bill, BillAPI.get(bill.id))
        assertTrue(YiMuMcpAPI.resolveDuplicate(config(), row.id, KEEP_BOTH).success)
        assertEquals(listOf("query_bills", "add_transfer"), calls.map { it.first })
        assertEquals("余额", last("add_transfer").str("to_account"))
        assertEquals(BillState.Synced, BillAPI.get(bill.id)!!.state)
    }

    @Test fun ordinaryFailureDoesNotReserveTheBillAndRetryChecksForRemoteAgain() = scenario {
        respond = { tool, _ -> if (tool == "query_bills") """{"bills":[]}""" else null }
        val bill = save()
        failWrite = true
        val rejected = submit(bill)
        assertFalse(rejected.success || rejected.duplicateSuspected)
        assertTrue(rejected.reason.isNotBlank())
        assertTrue(links.list().isEmpty())
        failWrite = false
        assertTrue(submit(bill).success)
        assertEquals(listOf("query_bills", "add_bill", "query_bills", "add_bill"), calls.map { it.first })
        val link = links.activeForBill(bill.id).single()
        assertEquals("", link.summary + link.beforeJson + link.afterJson + link.writeLogId)
        assertTrue(link.remoteBillId.isNotBlank())
    }

    @Test fun categoryReviewBecomesOnePendingPairKeepingItsOriginalSource() = scenario {
        val pipe = YiMuReviewPipeline(YiMuMcpClient(config())) { ReviewSuggestion(category = "午餐") }
        val initial = pipe.process(remote)!!
        fun source(row: ExternalBillModel) = JsonParser.parseString(row.suggestedPatchJson).asJsonObject["appDataId"].asLong
        val bill = save()
        val pending = detect(bill)
        assertEquals(initial.id, pending.id)
        assertEquals(source(initial), source(pending))
        assertEquals("一木·疑似重复", db.dataDao().byId(source(pending))!!.rule)
        assertNull(pipe.process(remote))
        assertEquals(listOf("pending", "duplicate_suspected"), notices.map { it.reviewState })
    }

    @Test fun explicitKeepBothFromSentinelRequiresMcpConfirmationEvenWithoutAutomaticSubmission() = scenario {
        val bill = save()
        val cfg = config().copy(silentWrite = false)
        val row = YiMuReviewPipeline(YiMuMcpClient(cfg)).process(remote)!!
        val result = YiMuMcpAPI.resolveDuplicate(cfg, row.id, KEEP_BOTH) { error("unexpected URI") }
        assertTrue(result.success)
        assertEquals(listOf("add_bill"), calls.map { it.first })
        assertEquals(result.remoteId, links.activeForBill(bill.id).single().remoteBillId)
        assertEquals(BillState.Synced, BillAPI.get(bill.id)!!.state)
    }
}
