package org.ezbook.server.ledger.yimu

import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryMapModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class YiMuReviewPipelineTest : CoreTestBase() {
    private val time = parseTime("2026-06-02 00:03")!!
    private val remote = ExternalBillModel(source = "yimu_mcp", remoteId = "E", type = "expense",
        time = time, money = 18.0, category = "餐饮", account = "钱包", tagsJson = """["旧"]""")
    private val local = BillInfoModel(type = BillType.Expend, time = time, money = 18.0, accountNameFrom = "钱包")

    @Test fun threeIndependentSelfWriteGuardsIncludingMinuteRounding() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val pipe = YiMuReviewPipeline(YiMuMcpClient(fake.config())) { error("self write") }
            db.externalBillDao().insert(remote.copy(origin = "self_written"))
            db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = 88, action = "add_bill", remoteBillId = "audit", writeLogId = "log"))
            YiMuSelfWrites.remember(local.copy(time = time + 32_000), null)
            for (id in listOf("E", "audit", "uri")) {
                assertNull(pipe.process(remote.copy(remoteId = id)))
                assertEquals("self_written", db.externalBillDao().find(remote.source, id)?.origin)
            }
            assertEquals(0, fake.calls.size)
        }
    }

    @Test fun collisionNeverDeletesAutomaticallyAndRefusalKeepsReview() = runBlocking<Unit> {
        db.billInfoDao().insert(local.copy(id = 43, time = time + 180_000, remark = "短信", rawAccountNameFrom = "卡1234"))
        FakeYiMuMcpServer().use { fake ->
            val pipe = YiMuReviewPipeline(YiMuMcpClient(fake.config()), "auto_apply") { ReviewSuggestion() }
            val row = pipe.process(remote)!!
            assertEquals("duplicate_suspected", row.reviewState)
            assertTrue(row.suggestedPatchJson.contains("43"))
            assertTrue(fake.calls.isEmpty())
            assertEquals("none", pipe.process(remote.copy(remoteId = "wrong", account = "另一张卡5678"))?.reviewState)
            fake.nextToolResponse = """{"success":false,"message":"拒绝修改"}"""
            val choice = org.ezbook.server.ledger.DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL
            assertFalse(YiMuMcpAPI.resolveDuplicate(fake.config(), row.id, choice).success)
            assertEquals(row.id, YiMuMcpAPI.pendingReviews().single().id)
            assertTrue(YiMuMcpAPI.resolveDuplicate(fake.config(), row.id, choice).success)
            assertEquals("applied", db.externalBillDao().byId(row.id)?.reviewState)
            assertEquals("E", db.mcpWriteAuditDao().list().single().remoteBillId)
        }
    }

    @Test fun diffOnlyApprovalPreservesExistingTagsAndIgnoreSurvivesRepull() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val client = YiMuMcpClient(fake.config())
            val pipe = YiMuReviewPipeline(client) {
                ReviewSuggestion("交通", account = "钱包", tags = listOf("旧", "新"))
            }
            val row = pipe.process(remote)!!
            assertEquals("pending", row.reviewState)
            val patch = com.google.gson.JsonParser.parseString(row.suggestedPatchJson).asJsonObject
            val source = patch.remove("appDataId").asLong
            assertTrue(source > 0L)
            assertEquals("""{"category":"交通","tags":["新"]}""", patch.toString())
            YiMuMcpAPI.applyReview(fake.config(), row.id)
            assertEquals(setOf("category", "id"), fake.last("update_bill").keySet())
            assertEquals("""["新"]""", fake.last("set_bill_tags")["add"].toString())
            assertEquals("""["旧","新"]""", db.externalBillDao().byId(row.id)?.tagsJson)
            assertTrue(db.mcpWriteAuditDao().list().isEmpty())
            assertEquals(args("appDataId" to source).toString(), db.externalBillDao().byId(row.id)!!.suggestedPatchJson)
            val second = pipe.process(remote.copy(remoteId = "E2"))!!
            YiMuMcpAPI.ignoreReview(second.id)
            assertNull(pipe.process(remote.copy(remoteId = "E2")))
            val ignored = db.externalBillDao().byId(second.id)!!
            assertEquals("ignored", ignored.reviewState)
            assertTrue(com.google.gson.JsonParser.parseString(ignored.suggestedPatchJson).asJsonObject["appDataId"].asLong > 0)
        }
    }

    @Test fun popupNoDifferenceLowConfidenceAndAutomaticWrites() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val client = YiMuMcpClient(fake.config())
            val notices = mutableListOf<Pair<String, Int>>()
            YiMuReviewPipeline.onPending = { notices += it.remoteId to fake.calls.size }
            try {
                val popup = YiMuReviewPipeline(client, "popup") { ReviewSuggestion(category = it.category, tags = listOf("旧")) }
                assertEquals("none", popup.process(remote)?.reviewState)
                assertTrue(notices.isEmpty())
                val notify = YiMuReviewPipeline(client, "popup") { ReviewSuggestion(book = "家庭") }
                assertEquals("pending", notify.process(remote.copy(remoteId = "popup"))?.reviewState)
                assertEquals(listOf("popup" to 0), notices)
                val auto = YiMuReviewPipeline(client, "auto_apply") {
                    ReviewSuggestion(tags = listOf("新"), confidence = if (it.remoteId == "low") 0.8 else 1.0)
                }
                assertEquals("pending", auto.process(remote.copy(remoteId = "low"))?.reviewState)
                assertEquals("applied", auto.process(remote.copy(remoteId = "high"))?.reviewState)
                assertEquals("set_bill_tags", fake.calls.single().first)
                assertEquals(listOf("popup" to 0, "low" to 0), notices)
                fake.nextToolResponse = """{"success":false}"""
                assertEquals("pending", auto.process(remote.copy(remoteId = "failed"))?.reviewState)
                assertEquals(listOf("popup" to 0, "low" to 0, "failed" to 2), notices)
            } finally { YiMuReviewPipeline.onPending = null }
        }
    }

    @Test fun partialAutoApplyNotifiesOnlyTheRemainingTagChange() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            fake.respond = { tool, _ -> if (tool == "set_bill_tags") """{"success":false}""" else null }
            val pipe = YiMuReviewPipeline(YiMuMcpClient(fake.config()), "auto_apply") {
                ReviewSuggestion(category = "早餐", tags = listOf("新"))
            }
            val notices = mutableListOf<ExternalBillModel>()
            YiMuReviewPipeline.onPending = { notices += it }
            try {
                val result = pipe.process(remote)!!
                assertEquals(listOf("update_bill", "set_bill_tags"), fake.calls.map { it.first })
                assertEquals("pending", result.reviewState)
                assertEquals("早餐", result.category)
                val patch = JsonParser.parseString(result.suggestedPatchJson).asJsonObject
                assertEquals(setOf("tags", "appDataId"), patch.keySet())
                assertEquals(result, notices.single())
            } finally { YiMuReviewPipeline.onPending = null }
        }
    }

    @Test fun cancellingAutoApplyAfterSavingStillNotifiesThePendingRow() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val ready = CompletableDeferred<Unit>()
            val client = YiMuMcpClient(fake.config()).forSync {
                ready.complete(Unit)
                awaitCancellation()
            }
            val pipe = YiMuReviewPipeline(client, "auto_apply") { ReviewSuggestion(category = "早餐") }
            val notices = mutableListOf<ExternalBillModel>()
            YiMuReviewPipeline.onPending = { notices += it }
            try {
                val job = async { pipe.process(remote) }
                withTimeout(5000) { ready.await() }
                assertTrue(notices.isEmpty())
                job.cancelAndJoin()
                assertTrue(job.isCancelled)
                assertEquals(YiMuMcpAPI.pendingReviews().single(), notices.single())
                assertTrue(fake.calls.isEmpty())
            } finally { YiMuReviewPipeline.onPending = null }
        }
    }

    @Test fun invalidDateDoesNotAdvanceCursorOrLoseCorrectedHistory() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val puller = YiMuBillPuller(YiMuMcpClient(fake.config()), now = { time })
            fun data(date: String) = """{"bills":[{"id":"old","type":"expense","amount":5,"time":"$date"}]}"""
            fake.nextToolResponse = data("invalid")
            assertTrue(runCatching { puller.pullAndReview() }.isFailure)
            assertEquals(0L, db.ledgerSyncStateDao().get()?.lastBillSyncTime ?: 0L)
            fake.nextToolResponse = data("2026-06-01 15:20")
            assertEquals("old", puller.pullAndReview().newBills.single().remoteId)
            assertEquals(listOf("2026-05-26", "2026-05-26"), fake.calls.map { it.second.str("start_date") })
        }
    }

    @Test fun realCategoryMappingAndPullCursorAreIdempotentUnderConcurrency() = runBlocking<Unit> {
        db.categoryMapDao().insert(CategoryMapModel().apply { name = "餐饮"; mapName = "早餐" })
        FakeYiMuMcpServer().use { fake ->
            fake.respond = { _, _ -> """{"bills":[{"id":"one","type":"expense","amount":21,"time":"2026-06-02 00:02","category":"餐饮"}]}""" }
            val puller = YiMuBillPuller(YiMuMcpClient(fake.config()), now = { time })
            val results = List(2) { async { puller.pullAndReview() } }.awaitAll()
            assertEquals(1, results.sumOf { it.newBills.size })
            assertEquals(1, db.externalBillDao().count())
            assertTrue(YiMuMcpAPI.pendingReviews().single().suggestedPatchJson.contains("早餐"))
            assertEquals(time, db.ledgerSyncStateDao().get()?.lastBillSyncTime)
            assertEquals(listOf("2026-05-26", "2026-06-01"), fake.calls.map { it.second.str("start_date") })
        }
    }
}
