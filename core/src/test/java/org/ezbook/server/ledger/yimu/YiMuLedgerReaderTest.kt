package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.ledger.mcp.McpException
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
        McpWriteAuditModel(summary = LedgerBinding.current() + "|", localBillId = id, remoteBillId = remote, writeLogId = "L$id", action = "add_bill"))
    private fun scenario(action: suspend FakeYiMuMcpServer.(YiMuLedgerReader) -> Unit) = runBlocking {
        FakeYiMuMcpServer().use { it.config().seedBinding(); it.action(YiMuLedgerReader(it.config())) }
    }
    private val LedgerBillView.rows get() = groups.flatMap { it.bills }
    private suspend fun YiMuLedgerReader.feb(key: String = "") = listGrouped(year = 2024, month = 2, keyword = key)

    @Test fun remoteFieldsWinAndDeletedBillsDisappearWithoutCreatingLocalRows() = scenario { reader ->
        val id = BillAPI.put(local)
        link(id)
        val saved = BillAPI.get(id)
        BillAPI.put(local.copy(shopName = "unlinked"))
        respond = { name, _ -> if (name == "query_bills") args("bills" to listOf(remote("one"), remote("Aa"), remote("BB"))).toString() else null }
        val view = reader.feb()
        assertTrue(view.fromRemote && !view.degraded)
        assertEquals(3, view.rows.size)
        assertEquals(2, view.rows.map { it.id }.filter { it < 0 }.distinct().size)
        assertEquals("2024-02", last("query_bills").str("month"))
        assertTrue(last("query_bills").flag("include_excluded"))
        val row = view.rows.single { it.id == id }
        assertEquals(local.copy(id = id, time = time, type = BillType.Expend, money = 11.5,
            cateName = "出行 - 地铁", bookName = "家庭", accountNameFrom = "现金", accountNameTo = "备用",
            remark = "edited", tags = "tag,test", flag = BillInfoModel.FLAG_NOT_COUNT), row)
        assertFalse(view.remoteLinks.getValue(id).remoteOnly)
        assertTrue(view.remoteLinks.filterKeys { it < 0 }.values.all { it.remoteOnly && it.initialTags == listOf("tag", "test") })
        for (key in listOf("SHOP","item","地铁","EDITED","tag","现金","备用","家庭")) {
            assertTrue(key, reader.feb(key).rows.any { it.id == id })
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

    @Test fun queueWinsEvenWhenEditedOutOfWindowAndPendingFiltersAreOffline() = scenario { reader ->
        val id = BillAPI.put(local.copy(state = BillState.Edited, bookName = "待同步"))
        link(id)
        val wait = BillAPI.put(local.copy(state = BillState.Wait2Edit))
        BillAPI.put(local.copy(groupId = wait, state = BillState.Wait2Edit))
        val moved = BillAPI.put(local.copy(state = BillState.Edited, time = time + 86_400_000L))
        link(moved, "two")
        assertEquals(id, reader.listGrouped(listOf("Edited"), 2024, 2, "待同步").rows.single().id)
        assertEquals(wait, reader.listGrouped(listOf("Wait2Edit")).rows.single().id)
        assertEquals(0, server.requestCount)
        respond = { _, _ -> args("bills" to listOf(remote("one"), remote("two"), remote("three"))).toString() }
        val view = reader.feb()
        assertEquals(3, view.rows.size)
        assertEquals(setOf(id, wait), view.rows.filter { it.id > 0 }.map { it.id }.toSet())
        assertEquals("three", view.remoteLinks.values.single().remoteId)
        assertEquals(55.0, view.rows.single { it.id == id }.money, 0.0)
        assertEquals(1, reader.feb("edited").rows.size)
        assertEquals(3, reader.listGrouped(listOf("Synced"), 2024, 2).rows.size)
    }

    @Test fun allTimeIsBoundedAndRecentRequestsFiveWithUnfinishedQueue() = scenario { reader ->
        BillAPI.put(local.copy(state = BillState.Wait2Edit))
        val date = LocalDate.now()
        respond = { _, _ -> args("bills" to listOf(remote("new", time = System.currentTimeMillis()))).toString() }
        assertEquals(2, reader.listGrouped().rows.size)
        val query = last("query_bills")
        assertEquals(date.minusDays(89).toString(), query.str("start_date"))
        assertEquals(date.toString(), query.str("end_date"))
        assertEquals(2, reader.recent().rows.size)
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
            assertEquals(id, view.rows.single().id)
            nextToolResponse = args("income" to bad, "expense" to 42).toString()
            assertEquals(BillAPI.getMonthlyStats(2024, 2), reader.monthlyStats(2024, 2))
        }
        nextToolResponse = args("bills" to listOf(remote("zero", 0.0))).toString()
        assertEquals(0.0, reader.feb().rows.single().money, 0.0)
    }

    @Test fun failedSecondPageAndBrokenOverviewFallBackToLocal() = scenario { reader ->
        val id = BillAPI.put(local)
        respond = { _, p ->
            if (p.str("offset") == "0") args("bills" to listOf(remote("partial")), "truncated" to true, "next_offset" to 1).toString()
            else """{"success":false}"""
        }
        val fallback = reader.feb()
        assertTrue(!fallback.fromRemote && fallback.degraded && fallback.remoteLinks.isEmpty())
        assertEquals(id, fallback.rows.single().id)
        assertEquals(2, calls.size)
        nextToolResponse = """{"income":"invalid"}"""
        assertEquals(BillAPI.getMonthlyStats(2024, 2), reader.monthlyStats(2024, 2))
        redirect = true
        assertTrue(reader.recent().degraded)
        assertEquals(BillAPI.getMonthlyStats(2024, 2), reader.monthlyStats(2024, 2))
    }

    @Test fun linkedProjectionRejectsStaleLocalEditAndCannotResurrectEvictedRows() = scenario { reader ->
        val id = BillAPI.put(local)
        link(id)
        respond = { _, _ -> args("bills" to listOf(remote("one"))).toString() }
        val view = reader.feb()
        val ref = view.remoteLinks.getValue(id)
        val bill = view.rows.single().copy(state = BillState.Edited)
        assertEquals(id, YiMuMcpAPI.saveLinkedEdit(bill, ref))
        assertEquals(bill, BillAPI.get(id))
        assertEquals(0L, YiMuMcpAPI.saveLinkedEdit(bill.copy(money = 99.0), ref))
        BillAPI.remove(id)
        assertEquals(0L, YiMuMcpAPI.saveLinkedEdit(bill, ref))
        assertNull(BillAPI.get(id))
    }

    @Test fun pureExpenseAndIncomeUseOnlyTheTargetAndTagDiff() = scenario { reader ->
        val current = remote("only")
        respond = { name, _ -> if (name == "query_bills") args("bills" to listOf(current)).toString() else null }
        val view = reader.feb()
        val bill = view.rows.single()
        val ref = view.remoteLinks.getValue(bill.id)
        assertEquals(0L, BillAPI.put(bill))
        YiMuMcpAPI.updateRemoteOnlyBill(config(), ref.remoteId, bill.copy(remark = "new", tags = "test,tag"), ref.initialTags, ref)
        assertEquals("new", last("update_bill").str("remark"))
        assertFalse(last("update_bill").has("sub_category"))
        current.addProperty("remark", "new")
        val second = reader.feb().remoteLinks.getValue(bill.id)
        assertEquals("only", last("update_bill").str("id"))
        YiMuMcpAPI.updateRemoteOnlyBill(config(), ref.remoteId, bill.copy(type = BillType.Income,
            cateName = "工资", tags = "tag,bonus", money = 65.0), second.initialTags, second)
        assertEquals("income", last("update_bill").str("type"))
        assertEquals(listOf("bonus"), last("set_bill_tags").items("add").map { it.asString })
        assertEquals(listOf("test"), last("set_bill_tags").items("remove").map { it.asString })
        assertEquals(listOf("query_bills", "query_bills", "update_bill", "query_bills", "query_bills", "update_bill", "set_bill_tags"), calls.map { it.first })
        assertEquals(3, YiMuMcpAPI.audits().size)
        assertTrue(YiMuMcpAPI.audits().all { it.localBillId == 0L && it.remoteBillId == "only" })
        assertTrue(BillAPI.range().isEmpty())
        assertEquals(65.0, db.externalBillDao().find("yimu_mcp","only")!!.money, 0.0)
        current.addProperty("amount", 65.0)
        current.addProperty("type", "income")
        current.addProperty("category", "工资")
        current.addProperty("sub_category", "")
        current.add("tags", args("tags" to listOf("tag","bonus"))["tags"])
        current.addProperty("remark", bill.remark)
        YiMuMcpAPI.deleteRemoteOnlyBill(config(), "only", reader.feb().remoteLinks.getValue(bill.id))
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
        assertTrue(runCatching { YiMuMcpAPI.deleteRemoteOnlyBill(config(), "delete", delete) }.isFailure)
        assertEquals(3, dao.count())
        target = "edit"
        failure = "原账单已删除"
        val edit = reader.feb().remoteLinks.values.single()
        val error = runCatching { YiMuMcpAPI.updateRemoteOnlyBill(config(), "edit", local.copy(id = -50), edit.initialTags, edit) }
        assertEquals(McpException.ToolFailure.NOT_FOUND, (error.exceptionOrNull() as McpException).toolFailure)
        target = "delete"
        failure = "bill not found"
        YiMuMcpAPI.deleteRemoteOnlyBill(config(), "delete", delete)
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
        db.mcpWriteAuditDao().insert(McpWriteAuditModel(summary = config().bindingLabel() + "|", action = "update_bill", remoteBillId = "gone", writeLogId = "Z"))
        YiMuMcpAPI.deleteRemoteOnlyBill(config(), "gone", reader.feb().remoteLinks.values.single())
        val rows = db.mcpWriteAuditDao().list()
        assertTrue(rows.filter { it.remoteBillId == "gone" }.all { it.undone })
        assertNotNull(YiMuMcpAPI.activeWrite(800))
        assertNull(YiMuMcpAPI.activeWrite(700))
    }
}
