package org.ezbook.server.ledger.yimu

import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpException.ToolFailure
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class YiMuLinkedBillTest : CoreTestBase() {
    private val bill = BillInfoModel(id = 53, type = BillType.Expend, time = 1700000000000,
        money = 15.0, cateName = "餐饮-早餐", tags = "甲,乙", accountNameFrom = "原账户", remark = "原备注")
    private val edited = bill.copy(cateName = "生活-用品", money = 34.5, bookName = "家庭", tags = "乙,丙,丙",
        time = bill.time + 60000, remark = "新备注", accountNameFrom = "新账户")

    private fun scenario(block: suspend FakeYiMuMcpServer.() -> Unit) = runBlocking {
        FakeYiMuMcpServer().use { it.block() }
    }

    private suspend fun FakeYiMuMcpServer.sync(
        row: BillInfoModel = bill, settings: YiMuMcpConfig = config(),
    ) = YiMuAdapter { settings }.syncBill(row, LedgerSyncOptions(featureAssetManage = true)) { error("unexpected URI") }

    // 不确定的写入必须先人工核销。每个独立反例均应真正抵达模拟服务。
    private suspend fun resolvePending() {
        db.mcpWriteAuditDao().unresolved().forEach { YiMuMcpAPI.dismiss(it) }
    }

    private suspend fun mirror() = db.externalBillDao().find("yimu_mcp", "R1")
    private suspend fun receipt() = YiMuMcpAPI.activeWrite(bill.id)

    @Test fun expenseAndIncomeUpdateInPlaceAndUseTagSetDifference() = scenario {
        assertTrue(sync().success)
        assertTrue(sync(edited).success)
        val patch = last("update_bill")
        assertEquals("R1", patch.str("id"))
        assertFalse(patch.has("tags"))
        assertEquals(34.5, patch.number("amount"), 0.0)
        assertEquals("生活", patch.str("category"))
        assertEquals("用品", patch.str("sub_category"))
        assertEquals("家庭", patch.str("book"))
        assertEquals("新账户", patch.str("account"))
        assertEquals("新备注", patch.str("remark"))
        assertEquals(minute(edited.time), patch.str("time"))
        val tags = last("set_bill_tags")
        assertEquals(listOf("R1"), tags.items("ids").map { it.asString })
        assertEquals(listOf("丙"), tags.items("add").map { it.asString })
        assertEquals(listOf("甲"), tags.items("remove").map { it.asString })
        assertTrue(tags.flag("create_tags"))
        assertEquals("R1", receipt()!!.remoteBillId)
        assertEquals(listOf("乙", "丙"), mirror()!!.tagNames())
        assertEquals("用品", mirror()!!.subCategory)
        assertEquals(34.5, mirror()!!.money, 0.0)
        assertTrue(sync(edited.copy(type = BillType.Income, cateName = "收入", tags = "丙,乙")).success)
        assertEquals("income", last("update_bill").str("type"))
        assertEquals("收入", last("update_bill").str("category"))
        assertEquals("", mirror()!!.subCategory)
        assertEquals(listOf("add_bill","update_bill","set_bill_tags","update_bill"), calls.map { it.first })
        assertEquals(4, db.mcpWriteAuditDao().byLocalBill(bill.id).size)
    }

    @Test fun notFoundClearsAllOldLinksAndDoesNotAddUntilNextSave() = scenario {
        sync()
        sync(edited)
        nextToolResponse = """{"data":{"success":false,"message":"原账单已删除"}}"""
        val result = sync(edited.copy(money = 35.0))
        assertFalse(result.success)
        assertTrue(result.remoteMissing)
        assertNull(receipt())
        assertNull(mirror())
        assertTrue(db.mcpWriteAuditDao().byLocalBill(bill.id).all { it.undone })
        assertEquals(1, calls.count { it.first == "add_bill" })
        assertTrue(sync(edited).success)
        assertEquals(2, calls.count { it.first == "add_bill" })
        val fresh = requireNotNull(receipt())
        YiMuMcpAPI.dismiss("L1")
        assertEquals(fresh, receipt())
    }

    @Test fun forbiddenOrUnrelatedErrorsNeverUnlinkOrStartUri() = scenario {
        sync()
        for (message in listOf("指定分类不存在", "account not found", "bill cannot be deleted", "已手动修改")) {
            nextToolResponse = """{"error":"$message","remark":"账单不存在"}"""
            assertFalse(sync(edited).success)
            assertEquals("R1", receipt()!!.remoteBillId)
        }
        assertFalse(sync(edited, config().copy(enabled = false)).success)
        assertFalse(sync(edited, config().copy(silentWrite = false)).success)
        assertFalse(sync(edited.copy(type = BillType.Transfer)).success)
        assertFalse(sync(edited.copy(type = BillType.IncomeRefund)).success)
        redirect = true
        assertFalse(sync(edited).success)
        assertEquals(5, calls.size)
        assertEquals("R1", receipt()!!.remoteBillId)
    }

    @Test fun detachmentDoesNotTurnTheRestOfAnOldBatchIntoNewAdds() = scenario {
        assertTrue(sync().success)
        YiMuMcpAPI.withSyncBatch {
            nextToolResponse = """{"error":"bill not found"}"""
            assertTrue(sync(edited).remoteMissing)
            assertFalse(sync(edited).success)
            assertFalse(sync(edited, config().copy(enabled = false)).success)
            assertEquals(listOf("add_bill", "update_bill"), calls.map { it.first })
        }
        assertTrue(sync(edited).success)
        assertEquals(2, calls.count { it.first == "add_bill" })
    }

    @Test fun pullStartedBeforeEditOrDeletionCannotOverwriteOrRestoreTheMirror() = scenario {
        assertTrue(sync().success)
        val client = YiMuMcpClient(config())
        val puller = YiMuBillPuller(client, now = { edited.time + 60000 })
        suspend fun overlap(change: suspend () -> Unit) = coroutineScope {
            val inFlight = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            respond = { tool, _ ->
                if (tool != "query_bills") null else {
                    inFlight.complete(Unit)
                    check(release.await(5, TimeUnit.SECONDS))
                    args("bills" to listOf(args("bill_id" to "R1", "type" to "expense",
                        "time" to bill.time, "amount" to bill.money, "tags" to listOf("甲","乙")))).toString()
                }
            }
            val query = async { puller.pullAndReview() }
            try {
                withTimeout(5000) { inFlight.await() }
                change()
            } finally {
                release.countDown()
            }
            assertTrue(query.await().newBills.isEmpty())
        }
        overlap { assertTrue(sync(edited).success) }
        assertEquals(edited.money, mirror()!!.money, 0.0)
        assertEquals(listOf("乙","丙"), mirror()!!.tagNames())
        overlap { YiMuMcpAPI.deleteRemoteBill(config(), bill.id) }
        assertNull(mirror())
    }

    @Test fun missingDependencyOrNegatedDeletionCanNeverReleaseABill() = scenario {
        sync()
        for (message in listOf("用户不存在", "Currency not found", "The bill has not been deleted",
            "关联预算不存在", "No such currency", "No such bill category", "bill was not deleted", "账单未删除",
            "账单不存在或没有权限", "无法确认原账单已删除", "bill not found or permission denied",
            "依赖账单不存在", "关联账单不存在", "不能认定原账单已删除", "The related bill was deleted",
            "It is unclear whether the bill was deleted", "bill not found in cache, database unavailable")) {
            val refusal = args("success" to false, "message" to message, "remark" to "bill not found").toString()
            nextToolResponse = refusal
            val result = sync(edited)
            assertFalse(result.success || result.remoteMissing)
            nextToolResponse = refusal
            val e = runCatching { YiMuMcpAPI.deleteRemoteBill(config(), bill.id) }.exceptionOrNull() as McpException
            assertEquals(ToolFailure.OTHER, e.toolFailure)
            assertEquals("R1", receipt()!!.remoteBillId)
            assertNotNull(mirror())
        }
    }

    @Test fun undoRestoresOnlyTheEditedStepAndNextSaveReappliesTags() = scenario {
        assertTrue(sync().success)
        val initial = mirror()!!
        assertTrue(sync(edited).success)
        YiMuMcpAPI.undo(config(), "L3")
        assertEquals(initial.tagsJson, mirror()!!.tagsJson)
        assertEquals(edited.money, mirror()!!.money, 0.0)
        assertTrue(sync(edited).success)
        assertEquals(2, calls.count { it.first == "set_bill_tags" })
        assertEquals("丙", last("set_bill_tags").items("add").single().asString)
        assertEquals("甲", last("set_bill_tags").items("remove").single().asString)
        assertEquals(1, calls.count { it.first == "update_bill" }) // 重试只有标签变化
        YiMuMcpAPI.undo(config(), listOf("L2", "L4"))
        val restored = mirror()!!
        assertEquals(initial.copy(syncedAt = restored.syncedAt, remark = "", account = "").withFingerprint(), restored)
    }

    @Test fun explicitNegativeReceiptsCannotMarkUpdatedOrDelete() = scenario {
        sync()
        nextToolResponse = """{"updated":false,"write_log_id":"deny"}"""
        assertFalse(sync(edited).success)
        nextToolResponse = """{"bill_id":"other","write_log_id":"wrong"}"""
        assertTrue(runCatching { YiMuMcpAPI.deleteRemoteBill(config(), bill.id) }.isFailure)
        resolvePending()
        nextToolResponse = """{"deleted":0,"write_log_id":"deny"}"""
        assertTrue(runCatching { YiMuMcpAPI.deleteRemoteBill(config(), bill.id) }.isFailure)
        assertEquals("L1", receipt()!!.writeLogId)
        assertEquals(bill.money, mirror()!!.money, 0.0)
    }

    @Test fun targetCheckPrecedesNotFoundEvenInsideNestedRpcAndToolErrors() = scenario {
        sync()
        val verify = YiMuWriteTarget.verifier(args("id" to "R1"))
        val wrong = args("bill_id" to "R2", "message" to "bill not found", "success" to false)
        for (failure in listOf(
            args("error" to args("code" to -32000, "message" to "原账单已删除", "data" to wrong)),
            args("result" to args("isError" to true, "structuredContent" to wrong)),
            args("result" to args("isError" to true, "content" to listOf(args("text" to wrong.toString())))),
        )) {
            failure.addProperty("jsonrpc", "2.0")
            failure.addProperty("id", 3)
            val error = runCatching { McpJsonRpc.result(failure, 3, verify) }.exceptionOrNull() as McpException
            assertEquals(ToolFailure.TARGET_MISMATCH, error.toolFailure)
        }
        for (data in listOf(wrong, args("bill_ids" to listOf("R2")), args("after" to wrong),
            args("success" to false, "message" to wrong.toString()),
            args("success" to false, "message" to "原账单已删除", "reason" to "permission denied"))) {
            data.addProperty("write_log_id", "unexpected")
            nextToolResponse = data.toString()
            val result = sync(edited)
            assertFalse(result.remoteMissing || result.success)
            resolvePending()
            nextToolResponse = data.toString()
            assertTrue(runCatching { YiMuMcpAPI.deleteRemoteBill(config(), bill.id) }.isFailure)
            resolvePending()
            assertEquals("L1", receipt()!!.writeLogId)
            assertEquals(bill.money, mirror()!!.money, 0.0)
        }
    }

    @Test fun everyReasonMustAgreeBeforeNotFoundCanReleaseTheLink() {
        val missing = "bill not found"
        val denied = "permission denied"
        fun classify(response: com.google.gson.JsonObject): ToolFailure {
            val error = runCatching { McpJsonRpc.toolData(response) }.exceptionOrNull() as McpException
            return error.toolFailure
        }
        for (messages in listOf(listOf(missing, denied), listOf(denied, missing))) {
            val parts = messages.map { args("text" to it) }
            val expected = if (messages.first() == missing) ToolFailure.NOT_FOUND else ToolFailure.OTHER
            assertEquals(expected, classify(args("isError" to true, "content" to parts)))
        }
        for (data in listOf(denied, args("message" to denied, "reason" to "access revoked"))) {
            assertEquals(ToolFailure.OTHER, classify(args("success" to false, "message" to missing, "data" to data)))
        }
        val plain = args("text" to missing)
        val conflict = args("text" to args("success" to false, "message" to denied).toString())
        val absent = args("success" to false, "message" to missing)
        assertEquals(ToolFailure.NOT_FOUND, classify(args("structuredContent" to absent, "content" to listOf(conflict))))
        assertEquals(ToolFailure.NOT_FOUND, classify(args("structuredContent" to absent, "content" to listOf(plain))))
    }

    @Test fun conflictingDetailNeverConfirmsEditOrDeletesALocalRecord() = scenario {
        assertTrue(sync().success)
        for (item in listOf(
            args("success" to false, "message" to "bill not found", "remote_bill_ids" to listOf("R2")),
            args("data" to listOf(args("success" to false))),
            args("bills" to listOf(args("bill_id" to "R1", "ok" to false))),
            args("results" to listOf(args("data" to args("updated" to false, "deleted" to 0)))),
        )) {
            item.addProperty("write_log_id", "bad")
            nextToolResponse = item.toString()
            val result = sync(edited)
            assertFalse(result.success || result.remoteMissing)
            resolvePending()
            nextToolResponse = item.toString()
            assertTrue(runCatching { YiMuMcpAPI.deleteRemoteBill(config(), bill.id) }.isFailure)
            resolvePending()
            assertEquals("L1", receipt()!!.writeLogId)
            assertEquals(bill.money, mirror()!!.money, 0.0)
            assertNull(db.mcpWriteAuditDao().find("bad"))
        }
    }

    @Test fun stringStatusCannotOverrideMissingOrAuthorizeDeletionOnConflict() = scenario {
        assertTrue(sync().success)
        val missing = args("success" to false, "message" to "bill not found")
        for (status in listOf("success", " OK ", "completed", "succeeded", "pending")) {
            for (item in listOf(
                args("status" to status, "data" to missing),
                args("status" to status, "success" to false, "message" to "bill not found"),
                args("success" to false, "message" to "原账单已删除", "data" to args("status" to status)),
            )) {
                nextToolResponse = item.toString()
                val result = sync(edited)
                assertFalse(result.success || result.remoteMissing)
                resolvePending()
                nextToolResponse = item.toString()
                assertTrue(runCatching { YiMuMcpAPI.deleteRemoteBill(config(), bill.id) }.isFailure)
                resolvePending()
                assertEquals("L1", receipt()!!.writeLogId)
                assertEquals(bill.money, mirror()!!.money, 0.0)
            }
        }
        val verify = YiMuWriteTarget.verifier(args("id" to "R1"))
        for (ambiguous in listOf(
            args("error" to args("code" to -32001, "message" to "bill not found",
                "data" to args("status" to "success"))),
            args("result" to args("structuredContent" to missing, "content" to listOf(
                args("text" to args("status" to "ok").toString())))),
        )) {
            ambiguous.addProperty("jsonrpc", "2.0")
            ambiguous.addProperty("id", 2)
            val error = runCatching { McpJsonRpc.result(ambiguous, 2, verify) }.exceptionOrNull() as McpException
            // 有 structuredContent 时不再让展示用 content 改变业务结论。
            if (ambiguous.has("result")) assertEquals(ToolFailure.NOT_FOUND, error.toolFailure)
            else {
                assertEquals(McpException.Kind.PROTOCOL, error.kind)
                assertTrue(error.uncertainWrite)
            }
        }
        nextToolResponse = args("status" to "success", "write_log_id" to "updated").toString()
        assertTrue(sync(edited.copy(tags = bill.tags)).success)
        nextToolResponse = args("status" to "failed", "message" to "原账单已删除").toString()
        assertTrue(sync(edited.copy(money = 36.0)).remoteMissing)
        assertNull(receipt())
    }

    @Test fun tagRefusalsInRowsAndTotalsPreserveFirstStepForRetry() = scenario {
        assertTrue(sync().success)
        for (item in listOf(
            args("data" to listOf(args("success" to false))),
            args("bills" to listOf(args("bill_id" to "R1", "ok" to false))),
            args("results" to listOf(args("data" to args("updated" to false)))),
            args("results" to listOf(args("updated_count" to 0))),
            args("results" to listOf(args("failed_count" to 1))),
        )) {
            item.addProperty("success", true)
            item.addProperty("write_log_id", "refused")
            respond = { tool, _ -> if (tool == "set_bill_tags") item.toString() else null }
            assertFalse(sync(edited).success)
            assertNull(db.mcpWriteAuditDao().find("refused"))
            assertEquals("update_bill", receipt()!!.action)
            assertEquals(edited.money, mirror()!!.money, 0.0)
            assertEquals(listOf("甲","乙"), mirror()!!.tagNames())
            resolvePending()
        }
        respond = null
        assertTrue(sync(edited).success)
        assertEquals(listOf("乙","丙"), mirror()!!.tagNames())
    }

    @Test fun rejectedOrForeignTagReceiptsKeepOldTagsUntilConfirmed() = scenario {
        sync()
        for (bad in listOf(args("updated" to false), args("bill_id" to "R2"),
            args("bill_ids" to listOf("R1","R2")), args("data" to args("ids" to listOf("R2"))),
            args("results" to listOf(args("bill_id" to "R1", "success" to false))),
            args("after" to args("tags" to listOf("甲","乙"))), args("updated_count" to 0))) {
            bad.addProperty("success", true)
            bad.addProperty("write_log_id", "wrong")
            respond = { tool, _ -> if (tool == "set_bill_tags") bad.toString() else null }
            assertFalse(sync(edited).success)
            assertNull(db.mcpWriteAuditDao().find("wrong"))
            assertEquals("update_bill", receipt()!!.action)
            assertEquals(edited.money, mirror()!!.money, 0.0)
            assertEquals(listOf("甲","乙"), mirror()!!.tagNames())
            resolvePending()
        }
        respond = null
        assertTrue(sync(edited).success)
        assertEquals(listOf("乙","丙"), mirror()!!.tagNames())
        assertEquals(8, calls.count { it.first == "set_bill_tags" })
    }

    @Test fun rejectedTagStepKeepsUpdatedAmountAndOldTagsForRetry() = scenario {
        sync()
        respond = { name, _ -> if (name == "set_bill_tags") """{"ok":false,"message":"not found"}""" else null }
        assertFalse(sync(edited).success)
        assertEquals(edited.money, mirror()!!.money, 0.0)
        assertEquals(listOf("甲","乙"), mirror()!!.tagNames())
        assertEquals("R1", receipt()!!.remoteBillId)
        respond = null
        assertTrue(sync(edited).success)
        assertEquals(listOf("乙","丙"), mirror()!!.tagNames())
        assertEquals(1, calls.count { it.first == "add_bill" })
    }

    @Test fun textEnvelopeCountCoversTheWholeBatchWhileEachResultCoversOneBill() = scenario {
        val client = YiMuMcpClient(config())
        val ids = listOf("R1", "R2")
        nextToolResponse = args("success" to true, "write_log_id" to "tags",
            "bill_ids" to ids, "updated_count" to 2, "failed_count" to 0,
            "results" to ids.map { args("bill_id" to it, "updated_count" to 1) }).toString()
        assertEquals(ids, client.setBillTags(ids, listOf("标签")).remoteIds)
    }

    @Test fun conflictingUndoDetailCannotRetireAValidReceipt() = scenario {
        assertTrue(sync().success)
        val client = YiMuMcpClient(config())
        for (bad in listOf(
            args("undone" to false),
            args("success" to false, "message" to "已手动修改"),
            args("undone_write_log_id" to "foreign"),
            args("remote_bill_ids" to listOf("foreign")),
        )) {
            nextToolResponse = args("success" to true, "results" to listOf(args("data" to bad))).toString()
            assertTrue(runCatching { client.undoWrite("L1") }.isFailure)
            assertEquals("L1", receipt()!!.writeLogId)
            assertNotNull(mirror())
            resolvePending()
        }
        client.undoWrite("L1")
        assertNull(receipt())
        assertNull(mirror())
    }

    @Test fun undoRefusalCanBeDismissedOfflineAndUnconfirmedAddStaysBlocked() = scenario {
        sync()
        rejectUndo = true
        val error = runCatching { YiMuMcpAPI.undo(config(), "L1") }.exceptionOrNull() as McpException
        assertEquals(ToolFailure.MODIFIED, error.toolFailure)
        assertNotNull(receipt())
        rejectUndo = false
        nextToolResponse = """{"undone":false,"message":"no such bill"}"""
        val missing = runCatching { YiMuMcpAPI.undo(config(), "L1") }.exceptionOrNull() as McpException
        assertEquals(ToolFailure.NOT_FOUND, missing.toolFailure)
        assertNotNull(receipt())
        YiMuMcpAPI.dismiss("L1")
        assertNull(receipt())
        nextToolResponse = """{"success":true,"write_log_id":"pending"}"""
        assertFalse(sync().success)
        assertTrue(YiMuMcpAPI.hasUnconfirmedAdd(bill.id))
        assertFalse(sync().success)
        assertFalse(sync(edited, config().copy(enabled = false)).success)
        assertEquals(4, calls.size)
        YiMuMcpAPI.dismiss("pending")
        assertFalse(YiMuMcpAPI.hasUnconfirmedAdd(bill.id))
        assertTrue(sync().success)
    }

    @Test fun dismissalIsScopedToOneRefundAndRollsBackBalanceOnlyOnce() = scenario {
        db.externalBillDao().insert(ExternalBillModel(source = "yimu_mcp", remoteId = "parent", refundedAmount = 32.0))
        val audit = db.mcpWriteAuditDao()
        for ((key, target) in listOf("tag" to "parent", "income" to "child", "other" to "untouched")) {
            audit.insert(McpWriteAuditModel(writeLogId = key, localBillId = if (key == "other") 54 else bill.id,
                remoteBillId = target, action = if (key == "tag") "set_bill_tags" else "add_bill"))
        }
        val match = db.refundMatchDao().insert(RefundMatchModel(localBillId = bill.id, status = "applied",
            refundAmount = 12.0, targetRemoteId = "parent", writeLogIdsJson = """["tag","income"]"""))
        assertNull(YiMuMcpAPI.deletableWrite(bill.id))
        assertFalse(sync(edited).success)
        YiMuMcpAPI.dismiss("income")
        YiMuMcpAPI.dismiss("tag")
        assertEquals("undone", db.refundMatchDao().byId(match)!!.status)
        assertEquals(20.0, db.externalBillDao().find("yimu_mcp","parent")!!.refundedAmount, 0.0)
        assertNull(receipt())
        assertNotNull(YiMuMcpAPI.activeWrite(54))
        assertTrue(calls.isEmpty())
    }

    @Test fun refusalClassifierUsesErrorTextOnlyAndDiscardsRawResponse() {
        for ((text, expected) in listOf("账单不存在","账单已删除","bill not found","no such bill",
            "无法修改：原账单已删除", "原账单已被手动删除", "the bill has been deleted", "找不到该账单")
            .map { it to ToolFailure.NOT_FOUND } + listOf("账单已编辑","modified","changed","edited").map { it to ToolFailure.MODIFIED } +
            listOf("permission denied","method not found","not found","找不到记录","deleted").map { it to ToolFailure.OTHER }) {
            val response = args("isError" to true, "content" to listOf(args("text" to text)), "remark" to "confidential-marker")
            val error = runCatching { McpJsonRpc.toolData(response) }.exceptionOrNull() as McpException
            assertEquals(McpException.Kind.TOOL, error.kind)
            assertEquals(expected, error.toolFailure)
            assertFalse(error.toString().contains("confidential-marker"))
            assertNull(error.cause)
        }
        val failure = JsonParser.parseString("""{"ok":false,"remark":"bill not found"}""").asJsonObject
        val error = runCatching { McpJsonRpc.toolData(failure) }.exceptionOrNull() as McpException
        assertEquals(ToolFailure.OTHER, error.toolFailure)
    }

    @Test fun exclusionCanBeSetClearedAndUndone() = scenario {
        assertTrue(sync().success)
        for (value in listOf(true, false)) {
            val row = bill.copy(flag = if (value) BillInfoModel.FLAG_NOT_COUNT else 0)
            assertTrue(sync(row).success)
            assertEquals(value, last("update_bill")["is_excluded"].asBoolean)
            assertEquals(value, mirror()!!.isExcluded)
        }
        YiMuMcpAPI.undo(config(), receipt()!!.writeLogId)
        assertTrue(mirror()!!.isExcluded)
    }

    @Test fun auditRetainsUndoWithoutFreeTextOrSensitiveAccountData() = scenario {
        respond = { name, _ -> if (name == "update_bill")
            """{"write_log_id":"L2","summary":"receipt-body","before":{"remark":"old-private"},"after":{"remark":"new-private"}}""" else null }
        assertTrue(sync().success)
        assertTrue(sync(edited.copy(tags = bill.tags)).success)
        val row = db.mcpWriteAuditDao().find("L2")!!
        val text = row.summary + row.beforeJson + row.afterJson
        for (piece in listOf("receipt-body", "old-private", "new-private", "原账户", "新账户", "原备注", "新备注")) {
            assertFalse(text.contains(piece))
        }
        assertNull(AuditSnapshot.open(row.beforeJson, "other", row.remoteBillId, true))
        assertFalse(AuditSnapshot.open(row.beforeJson, "L2", row.remoteBillId, true)!!.has("remark"))
        assertEquals("legacy", AuditSnapshot.open("""{"remark":"legacy"}""", "old", "old", true)!!.str("remark"))
        YiMuMcpAPI.undo(config(), "L2")
        assertEquals("", mirror()!!.remark)
    }
}
