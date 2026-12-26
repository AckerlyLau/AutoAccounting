package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class YiMuLedgerReaderTest : CoreTestBase() {
    private val time = parseTime("2024-02-29 12:00")!!
    private val local = BillInfoModel(time = time - 1000, type = BillType.Income, state = BillState.Synced,
        money = 55.0, shopName = "shop", shopItem = "item", ruleName = "rule", channel = "sms",
        rawAccountNameFrom = "raw", rawAccountNameTo = "raw2", tags = "old", extendData = "ext")
    private fun remote(id: String, money: Double = 11.5, time: Long = this.time) = args(
        "bill_id" to id, "time" to time, "amount" to money, "category" to "出行", "sub_category" to "地铁",
        "type" to "expense", "book" to "家庭", "account" to "现金", "to_account" to "备用",
        "remark" to "edited", "tags" to listOf("tag", "test"), "is_excluded" to true,
    )
    private suspend fun link(id: Long, remote: String = "one") = db.mcpWriteAuditDao().insert(
        McpWriteAuditModel(localBillId = id, remoteBillId = remote, writeLogId = "L$id", action = "add_bill"))
    private fun scenario(action: suspend FakeYiMuMcpServer.(YiMuLedgerReader) -> Unit) = runBlocking {
        FakeYiMuMcpServer().use { it.action(YiMuLedgerReader(it.config())) }
    }
    private val LedgerBillView.rows get() = groups.flatMap { it.bills }
    private suspend fun YiMuLedgerReader.feb(key: String = "") = listGrouped(year = 2024, month = 2, keyword = key)

    @Test fun bufferProjectionUsesLedgerFieldsWithoutTouchingStorage() = runBlocking<Unit> {
        val external = ExternalBillModel(id = 27, source = "yimu_mcp", remoteId = "receipt", type = "repayment",
            time = time, money = 30.25, fee = 1.5, bookName = "家庭", category = "金融", subCategory = "还款",
            account = "现金", toAccount = "信用卡", remark = "还款", isExcluded = true, tagsJson = """["日常","备用"]""")
        val shown = external.toDisplayBill()
        assertTrue(shown.id < 0)
        assertEquals(BillInfoModel(id = shown.id, type = BillType.ExpendRepayment, state = BillState.Synced,
            time = time, money = 30.25, fee = -1.5, bookName = "家庭", cateName = "金融 - 还款",
            accountNameFrom = "现金", accountNameTo = "信用卡", remark = "还款", flag = BillInfoModel.FLAG_NOT_COUNT,
            tags = "日常,备用"), shown)
        assertEquals(shown, external.toDisplayBill(local = null, tags = listOf("日常", "备用")))
        val legacy = external.copy(type = "income", category = "", tagsJson = "")
        assertEquals(shown.id, legacy.toDisplayBill().id)
        assertEquals("还款", legacy.toDisplayBill().cateName)
        assertTrue(legacy.toDisplayBill().tags.isEmpty())
        assertTrue(BillAPI.range().isEmpty())
        assertEquals(0, db.externalBillDao().count())
    }

    @Test fun remoteFieldsWinAndDeletedBillsDisappearWithoutCreatingLocalRows() = scenario { reader ->
        val id = BillAPI.put(local)
        link(id)
        val saved = BillAPI.get(id)
        BillAPI.put(local.copy(shopName = "unlinked"))
        respond = { name, _ -> if (name == "query_bills") args("bills" to listOf(remote("one"), remote("Aa"), remote("BB"))).toString() else null }
        val view = reader.feb()
        assertTrue(view.fromRemote && !view.degraded)
        assertEquals(3, view.rows.size)
        assertEquals(3, view.rows.map { it.id }.filter { it < 0 }.distinct().size)
        assertEquals("2024-02", last("query_bills").str("month"))
        assertTrue(last("query_bills").flag("include_excluded"))
        val row = view.rows.single { view.remoteLinks.getValue(it.id).localBillId == id }
        assertEquals(local.copy(id = row.id, time = time, type = BillType.Expend, money = 11.5,
            cateName = "出行 - 地铁", bookName = "家庭", accountNameFrom = "现金", accountNameTo = "备用",
            remark = "edited", tags = "tag,test", flag = BillInfoModel.FLAG_NOT_COUNT), row)
        assertEquals(id, view.remoteLinks.getValue(row.id).localBillId)
        assertTrue(view.remoteLinks.filterKeys { it != row.id }.values.all { it.localBillId == 0L && it.initialTags == listOf("tag", "test") })
        for (key in listOf("SHOP","item","地铁","EDITED","tag","现金","备用","家庭")) {
            assertTrue(key, reader.feb(key).rows.any { it.id == row.id })
        }
        assertTrue(reader.feb("old").rows.isEmpty())
        assertEquals(view.remoteLinks.keys, reader.feb().remoteLinks.keys)
        assertEquals(mapOf("income" to 18.0, "expense" to 15.0), reader.monthlyStats(2024, 2))
        assertEquals("2024-02-01", last("get_overview").str("start_date"))
        assertEquals("2024-02-29", last("get_overview").str("end_date"))
        respond = { name, _ ->
            if (name == "query_bills") """{"bills":[]}""" else """{"income":0,"expense":0}"""
        }
        assertTrue(reader.feb().rows.isEmpty())
        assertEquals(0.0, reader.monthlyStats(2024, 2).getValue("income"), 0.0)
        assertEquals(saved, BillAPI.get(id))
        assertEquals(2, BillAPI.range().size)
        assertEquals(0, db.externalBillDao().count())
    }

    @Test fun pendingQueueDoesNotOverlayRemoteAndLocalModeRetainsFilters() = scenario { reader ->
        val id = BillAPI.put(local.copy(state = BillState.Edited, bookName = "待同步"))
        link(id)
        val wait = BillAPI.put(local.copy(state = BillState.Wait2Edit))
        BillAPI.put(local.copy(groupId = wait, state = BillState.Wait2Edit))
        val moved = BillAPI.put(local.copy(state = BillState.Edited, time = time + 86_400_000L))
        link(moved, "two")
        val localReader = YiMuLedgerReader(config().copy(enabled = false))
        assertEquals(id, localReader.listGrouped(listOf("Edited"), 2024, 2, "待同步").rows.single().id)
        assertEquals(wait, localReader.listGrouped(listOf("Wait2Edit")).rows.single().id)
        assertTrue(reader.listGrouped(listOf("Edited")).rows.isEmpty())
        assertEquals(0, server.requestCount)
        respond = { _, _ -> args("bills" to listOf(remote("one"), remote("two"), remote("three"))).toString() }
        val view = reader.feb()
        assertEquals(3, view.rows.size)
        assertEquals(setOf(id, moved, 0L), view.remoteLinks.values.map { it.localBillId }.toSet())
        assertTrue(view.rows.all { it.id < 0 && it.state == BillState.Synced && it.money == 11.5 })
        assertEquals(3, reader.feb("edited").rows.size)
        assertEquals(3, reader.listGrouped(listOf("Synced"), 2024, 2).rows.size)
    }

    @Test fun allTimeIsBoundedAndRecentRequestsFiveWithoutUnfinishedQueue() = scenario { reader ->
        BillAPI.put(local.copy(state = BillState.Wait2Edit))
        val date = LocalDate.now()
        respond = { _, _ -> args("bills" to listOf(remote("new", time = System.currentTimeMillis()))).toString() }
        assertEquals(1, reader.listGrouped().rows.size)
        val query = last("query_bills")
        assertEquals(date.minusDays(89).toString(), query.str("start_date"))
        assertEquals(date.toString(), query.str("end_date"))
        assertEquals(1, reader.recent().rows.size)
        assertEquals(5, last("query_bills").get("limit").asInt)
    }

    @Test fun invalidOrMissingMoneyDegradesWhileRealZeroStaysRemote() = scenario { reader ->
        val id = BillAPI.put(local)
        for (bad in listOf(null, "wrong", "NaN", "Infinity", "1e400", "1e-400", "1f")) {
            val item = remote("invalid").apply {
                remove("amount")
                if (bad != null) addProperty("amount", bad)
            }
            nextToolResponse = args("bills" to listOf(item)).toString()
            val view = reader.feb()
            assertTrue(view.degraded)
            assertTrue(view.rows.isEmpty())
            assertNotNull(BillAPI.get(id))
            nextToolResponse = args("income" to bad, "expense" to 42).toString()
            assertEquals(mapOf("income" to 0.0, "expense" to 0.0), reader.monthlyStats(2024, 2))
        }
        nextToolResponse = args("bills" to listOf(remote("zero", 0.0))).toString()
        assertEquals(0.0, reader.feb().rows.single().money, 0.0)
    }

    @Test fun failedSecondPageAndBrokenOverviewFallBackToMirrorOnly() = scenario { reader ->
        BillAPI.put(local)
        db.externalBillDao().insert(remote("cache", 19.0).bill().copy(isExcluded = false))
        respond = { _, p ->
            if (p.str("offset") == "0") args("bills" to listOf(remote("partial")), "truncated" to true, "next_offset" to 1).toString()
            else """{"success":false}"""
        }
        val fallback = reader.feb()
        assertTrue(!fallback.fromRemote && fallback.degraded && fallback.remoteLinks.values.single().remoteId == "cache")
        assertEquals(19.0, fallback.rows.single().money, 0.0)
        assertNull(db.externalBillDao().find("yimu_mcp", "partial"))
        assertEquals(2, calls.size)
        nextToolResponse = """{"income":"invalid"}"""
        assertEquals(mapOf("income" to 0.0, "expense" to 19.0), reader.monthlyStats(2024, 2))
        redirect = true
        assertTrue(reader.recent().degraded)
        assertEquals(mapOf("income" to 0.0, "expense" to 19.0), reader.monthlyStats(2024, 2))
    }

    @Test fun linkedEditAndDeleteLeaveRecognitionHistoryIntact() = scenario { reader ->
        val id = BillAPI.put(local)
        val saved = BillAPI.get(id)
        link(id)
        respond = { name, _ -> if (name == "query_bills") args("bills" to listOf(remote("one"))).toString() else null }
        val view = reader.feb()
        val ref = view.remoteLinks.values.single()
        assertEquals(id, ref.localBillId)
        val edited = view.rows.single().copy(money = 24.0)
        assertTrue(YiMuMcpAPI.updateRemoteBill(config(), ref.remoteId, edited, ref.initialTags, ref.localBillId).success)
        assertEquals(24.0, db.externalBillDao().list().single().money, 0.0)
        assertEquals(saved, BillAPI.get(id))
        assertTrue(YiMuMcpAPI.deleteRemoteBill(config(), ref.remoteId, id).success)
        assertEquals(saved, BillAPI.get(id))
        assertEquals(0, db.externalBillDao().count())
        assertTrue(db.mcpWriteAuditDao().activeForBill(id).isEmpty())
        assertEquals(listOf("query_bills", "update_bill", "delete_bill"), calls.map { it.first })
    }

    @Test fun pureExpenseAndIncomeUseOnlyTheTargetAndTagDiff() = scenario { reader ->
        val current = remote("only")
        respond = { name, _ -> if (name == "query_bills") args("bills" to listOf(current)).toString() else null }
        val view = reader.feb()
        val bill = view.rows.single()
        val ref = view.remoteLinks.getValue(bill.id)
        assertEquals(0L, BillAPI.put(bill))
        val mistaken = YiMuAdapter { config() }.syncBill(bill, org.ezbook.server.ledger.LedgerSyncOptions()) {
            error("unexpected URI")
        }
        assertFalse(mistaken.success)
        YiMuMcpAPI.updateRemoteBill(config(), ref.remoteId, bill.copy(remark = "new", tags = "test,tag"), ref.initialTags)
        assertEquals("new", last("update_bill").str("remark"))
        assertFalse(last("update_bill").has("sub_category"))
        current.addProperty("remark", "new")
        val second = reader.feb().remoteLinks.getValue(bill.id)
        assertEquals("only", last("update_bill").str("id"))
        YiMuMcpAPI.updateRemoteBill(config(), ref.remoteId, bill.copy(type = BillType.Income,
            cateName = "工资", tags = "tag,bonus", money = 65.0), second.initialTags)
        assertEquals("income", last("update_bill").str("type"))
        assertEquals(listOf("bonus"), last("set_bill_tags").items("add").map { it.asString })
        assertEquals(listOf("test"), last("set_bill_tags").items("remove").map { it.asString })
        assertEquals(listOf("query_bills", "update_bill", "query_bills", "update_bill", "set_bill_tags"), calls.map { it.first })
        assertTrue(db.mcpWriteAuditDao().list().isEmpty())
        assertTrue(BillAPI.range().isEmpty())
        assertEquals(65.0, db.externalBillDao().find("yimu_mcp","only")!!.money, 0.0)
        assertTrue(YiMuMcpAPI.deleteRemoteBill(config(), "only").success)
        assertEquals("only", last("delete_bill").str("id"))
        assertEquals(0, db.externalBillDao().count())
    }

    @Test fun refusalKeepsMirrorAndExplicitAbsenceClearsOnlyTheTarget() = scenario { reader ->
        var target = "delete"
        var failure = "permission denied"
        respond = { name, _ -> if (name == "query_bills") args("bills" to listOf(remote(target))).toString()
            else args("success" to false, "message" to failure).toString() }
        val dao = db.externalBillDao()
        listOf("edit", "delete", "other").forEach { dao.insert(ExternalBillModel(source = "yimu_mcp", remoteId = it)) }
        val delete = reader.feb().remoteLinks.values.single()
        assertFalse(YiMuMcpAPI.deleteRemoteBill(config(), delete.remoteId).success)
        assertEquals(3, dao.count())
        target = "edit"
        failure = "原账单已删除"
        val edit = reader.feb().remoteLinks.values.single()
        val error = YiMuMcpAPI.updateRemoteBill(config(), "edit", local.copy(id = -50), edit.initialTags)
        assertTrue(error.remoteMissing)
        failure = "bill not found"
        assertTrue(YiMuMcpAPI.deleteRemoteBill(config(), delete.remoteId).success)
        assertEquals("other", dao.list().single().remoteId)
        assertTrue(BillAPI.range().isEmpty())
    }

    @Test fun feeIsNegativeForTransfersAndRepaymentsOnly() = scenario { reader ->
        val rows = listOf("transfer", "repayment", "expense").map { name ->
            remote(name).apply { addProperty("type", name); addProperty("fee", 1.25) }
        }
        respond = { _, _ -> args("bills" to rows).toString() }
        val view = reader.feb()
        assertEquals(3, view.rows.size)
        view.rows.forEach { bill ->
            val kind = view.remoteLinks.getValue(bill.id).remoteId
            assertEquals(if (kind == "expense") 1.25 else -1.25, bill.fee, 0.0)
        }
    }

    @Test fun deletingRemoteOnlyAfterEvictionClosesAllAndOnlyItsReceipts() = scenario { reader ->
        respond = { name, _ -> if (name == "query_bills") args("bills" to listOf(remote("gone"))).toString() else null }
        link(700, "gone")
        link(800, "survivor")
        db.mcpWriteAuditDao().insert(McpWriteAuditModel(action = "update_bill", remoteBillId = "gone", writeLogId = "Z"))
        assertTrue(YiMuMcpAPI.deleteRemoteBill(config(), reader.feb().remoteLinks.values.single().remoteId).success)
        assertEquals("survivor", db.mcpWriteAuditDao().list().single().remoteBillId)
        assertTrue(db.mcpWriteAuditDao().activeForBill(700).isEmpty())
    }
}
