package org.ezbook.server.db

import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.AppDataAPI
import net.ankio.auto.http.api.BillAPI
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class BillCacheCleanerTest : CoreTestBase() {
    private val now = 1_800_000_000_000L
    private fun cutoff(days: Int) = now - 86_400_000L * days
    private suspend fun add(
        time: Long = cutoff(400), state: BillState = BillState.Synced, parent: Long = -1,
    ) = db.billInfoDao().insert(BillInfoModel(time = time, state = state, groupId = parent))

    private suspend fun confirm(localId: Long) {
        db.mcpWriteAuditDao().insert(McpWriteAuditModel(
            localBillId = localId, action = "add_bill", remoteBillId = "B$localId"
        ))
    }

    @Test fun exactCutoffsAndGroupDeletionAtBothRetentionPeriods() = runBlocking<Unit> {
        for (days in listOf(30, 7)) {
            db.billInfoDao().clear()
            val parent = add(cutoff(days) - 1)
            val child = add(cutoff(days) - 1, parent = parent)
            val mixedAge = add()
            val recentChild = add(cutoff(days), parent = mixedAge)
            val boundary = add(cutoff(days))
            val olderChild = add(parent = boundary)
            val newer = add(cutoff(days) + 1)
            listOf(parent, mixedAge, boundary, newer).forEach { confirm(it) }
            val counts = BillCacheCleaner.pruneIfNeeded(true, days, now)
            assertEquals(2, counts.synced)
            assertNull(BillAPI.get(parent))
            assertNull(BillAPI.get(child))
            for (id in listOf(boundary, olderChild, newer, mixedAge, recentChild)) assertNotNull(BillAPI.get(id))
        }
    }

    @Test fun switchingToMcpHidesExpiredLocalOriginalsWithoutDeletingThem() = runBlocking<Unit> {
        val local = add(cutoff(31))
        val parent = add()
        val child = add(parent = parent)
        confirm(child) // 子单有关联不能证明父单已有远端正本。
        val detached = add()
        val links = db.mcpWriteAuditDao()
        links.insert(McpWriteAuditModel(localBillId = detached, remoteBillId = "gone", undone = true))
        links.insert(McpWriteAuditModel(localBillId = detached, remoteBillId = "", writeLogId = "old"))
        links.insert(McpWriteAuditModel(localBillId = detached, remoteBillId = "removed", action = "delete_bill"))
        for (days in listOf(30, 7)) {
            assertEquals(0, BillCacheCleaner.pruneIfNeeded(true, days, now).synced)
            assertTrue(BillAPI.bufferBills(cutoff(days)).isEmpty())
            for (id in listOf(local, parent, child, detached)) assertNotNull(BillAPI.get(id))
        }
        confirm(parent)
        assertEquals(2, BillCacheCleaner.pruneIfNeeded(true, 7, now).synced)
        assertNull(BillAPI.get(parent))
        assertNull(BillAPI.get(child))
        assertNotNull(BillAPI.get(local))
        assertNotNull(BillAPI.get(detached))
    }

    @Test fun neverBreakGroupsWithOutstandingWorkOnEitherSide() = runBlocking<Unit> {
        val keep = mutableListOf<Long>()
        for (state in listOf(BillState.Edited, BillState.Wait2Edit)) {
            val pending = add(state = state)
            val synced = add()
            keep += listOf(pending, add(parent = pending), synced, add(state = state, parent = synced))
        }
        for (failParent in listOf(true, false)) {
            val parent = add()
            val child = add(parent = parent)
            BillAPI.setSyncError(if (failParent) parent else child, "离线")
            keep += listOf(parent, child)
        }
        for (status in listOf("applied", "failed", "confirmed")) {
            val id = add()
            db.refundMatchDao().insert(RefundMatchModel(localBillId = id, status = status,
                writeLogIdsJson = if (status == "failed") "[\"partial\"]" else "[]"))
            keep += id
        }
        val done = add()
        keep.forEach { confirm(it) }
        confirm(done)
        db.refundMatchDao().insert(RefundMatchModel(localBillId = done, status = "undone"))
        db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = done, action = "add_bill", undone = true))
        assertEquals(0, BillCacheCleaner.pruneIfNeeded(false, 7, now).synced)
        assertNotNull(BillAPI.get(done))
        assertEquals(1, BillCacheCleaner.pruneIfNeeded(true, 7, now).synced)
        assertNull(BillAPI.get(done))
        keep.forEach { assertNotNull(BillAPI.get(it)) }
        BillAPI.clear()
        assertNull(BillAPI.get(keep.first()))
    }

    @Test fun externalCacheProtectsPendingReviewsAndBothEndsOfRefunds() = runBlocking<Unit> {
        val rows = db.externalBillDao()
        suspend fun mirror(id: String, review: String = "none", time: Long = cutoff(90) - 1) =
            rows.insert(ExternalBillModel(source = "yimu_mcp", remoteId = id, time = time, reviewState = review))
        mirror("pending", "pending")
        mirror("conflict", "duplicate_suspected")
        mirror("target")
        mirror("income")
        mirror("edge", time = cutoff(90))
        mirror("old", "applied")
        mirror("complete", "ignored")
        val expense = add()
        val income = add()
        for ((id, remote) in listOf(expense to "target", income to "income")) {
            db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = id, action = "add_bill", remoteBillId = remote, writeLogId = "W$id"))
        }
        db.refundMatchDao().insert(RefundMatchModel(localBillId = income, targetRemoteId = "target", status = "applied"))
        db.refundMatchDao().insert(RefundMatchModel(targetRemoteId = "complete", status = "undone"))
        val counts = BillCacheCleaner.pruneIfNeeded(true, 30, now)
        assertEquals(0, counts.synced)
        assertEquals(2, counts.external)
        assertEquals(setOf("edge", "pending", "conflict", "income", "target"), rows.list().map { it.remoteId }.toSet())
    }

    @Test fun disabledMcpRetainsHistoryAndInvalidDaysUseThirty() = runBlocking<Unit> {
        val boundary = add(cutoff(365))
        val thirty = add(cutoff(30))
        val month = add(cutoff(31))
        val expired = add(cutoff(365) - 1)
        listOf(boundary, thirty, month, expired).forEach { confirm(it) }
        assertEquals(0, BillCacheCleaner.pruneIfNeeded(false, 7, now).synced)
        assertNotNull(BillAPI.get(expired))
        assertNotNull(BillAPI.get(month))
        assertNotNull(BillAPI.get(boundary))
        val result = BillCacheCleaner.pruneIfNeeded(true, -1, now)
        assertEquals(30, result.retentionDays)
        assertEquals(3, result.synced)
        assertNull(BillAPI.get(expired))
        assertNotNull(BillAPI.get(thirty))
    }

    @Test fun confirmSyncCompletesMergedGroupAndOrphanDeletionKeepsRealChildren() = runBlocking<Unit> {
        val parent = add(state = BillState.Edited)
        val child = add(state = BillState.Wait2Edit, parent = parent)
        val orphan = add(parent = 999)
        db.billInfoDao().deleteNoGroup()
        assertNull(BillAPI.get(orphan))
        assertNotNull(BillAPI.get(child))
        assertFalse(BillAPI.confirmSync(BillAPI.get(parent)!!.copy(money = 123.0)))
        assertEquals(BillState.Wait2Edit, BillAPI.get(child)!!.state)
        assertTrue(BillAPI.confirmSync(BillAPI.get(parent)!!))
        assertEquals(BillState.Synced, BillAPI.get(child)!!.state)
        assertEquals(0, BillCacheCleaner.pruneIfNeeded(true, 7, now).synced)
        confirm(parent)
        assertEquals(2, BillCacheCleaner.pruneIfNeeded(true, 7, now).synced)
    }

    @Test fun releaseStaleSuggestionsAndEmptyFailuresButKeepLiveRefunds() = runBlocking<Unit> {
        val matches = db.refundMatchDao()
        val external = db.externalBillDao()
        val row = RefundMatchModel(status = "suggested", createdAt = cutoff(40), updatedAt = cutoff(40))
        val fresh = matches.insert(row.copy(updatedAt = now))
        val orphan = matches.insert(row)
        val pending = add(state = BillState.Edited)
        val live = matches.insert(row.copy(localBillId = pending))
        for (state in listOf("suggested", "failed", "applied", "confirmed", "partial")) {
            val parent = add()
            confirm(parent)
            external.insert(ExternalBillModel(source = "yimu_mcp", remoteId = state, time = cutoff(100)))
            matches.insert(row.copy(localBillId = parent, targetRemoteId = state,
                status = if (state == "partial") "failed" else state,
                writeLogIdsJson = if (state == "partial") """["w"]""" else "[]"))
            BillCacheCleaner.pruneIfNeeded(true, 30, now)
            val protect = state in listOf("partial", "applied", "confirmed")
            assertEquals(state, protect, BillAPI.get(parent) != null)
            assertEquals(state, protect, external.find("yimu_mcp", state) != null)
        }
        assertNull(matches.byId(orphan))
        assertNotNull(matches.byId(live))
        assertNotNull(matches.byId(fresh))
        assertNotNull(BillAPI.get(pending))
    }

    @Test fun pendingReviewsPreserveTheEntireGroupThroughPatchOrLink() = runBlocking<Unit> {
        val external = db.externalBillDao()
        val protected = mutableListOf<Long>()
        for (state in listOf("pending", "duplicate_suspected")) {
            val parent = add()
            val child = add(parent = parent)
            val linked = add()
            val linkedChild = add(parent = linked)
            confirm(parent)
            confirm(linked)
            confirm(linkedChild)
            external.insert(ExternalBillModel(
                source = "yimu_mcp", remoteId = "B$linkedChild", time = cutoff(365), reviewState = state,
                suggestedPatchJson = """{"localBillId": $child}""",
            ))
            protected += listOf(parent, child, linked, linkedChild)
        }
        val other = add()
        val resolved = add()
        confirm(other)
        confirm(resolved)
        external.insert(ExternalBillModel(
            source = "yimu_mcp", remoteId = "resolved", time = cutoff(20), reviewState = "applied",
            suggestedPatchJson = """{"localBillId": $resolved}""",
        ))
        assertEquals(2, BillCacheCleaner.pruneIfNeeded(true, 7, now).synced)
        assertNull(BillAPI.get(other))
        assertNull(BillAPI.get(resolved))
        protected.forEach { assertNotNull(BillAPI.get(it)) }
        for (row in external.pending()) external.update(row.copy(reviewState = "ignored"))
        val counts = BillCacheCleaner.pruneIfNeeded(true, 7, now)
        assertEquals(protected.size, counts.synced)
        assertEquals(2, counts.external)
    }

    @Test fun cleanupKeepsAllBillSourcesAndOpenReviewSourcesBeyondTwoThousand() = runBlocking<Unit> {
        val data = db.dataDao()
        suspend fun source() = data.insert(AppDataModel().apply { image = "ocr" })
        val unused = source()
        val parent = add()
        val child = add(parent = parent)
        val referenced = mutableListOf<Long>()
        for (id in listOf(parent, child)) {
            val sourceId = source()
            db.billInfoDao().update(BillAPI.get(id)!!.copy(appDataId = sourceId))
            referenced += sourceId
        }
        for (state in listOf("pending", "duplicate_suspected")) {
            val sourceId = source()
            db.externalBillDao().insert(ExternalBillModel(
                source = "yimu_mcp", remoteId = state, reviewState = state,
                suggestedPatchJson = """{"appDataId": $sourceId}""",
            ))
            referenced += sourceId
        }
        // 旧行没有 patch 或 appDataId，也不应中断其他记录的清理。
        for (patch in listOf("", "{}", "invalid")) {
            db.externalBillDao().insert(ExternalBillModel(
                source = "yimu_mcp", remoteId = "old$patch", reviewState = "pending", suggestedPatchJson = patch,
            ))
        }
        db.openHelper.writableDatabase.execSQL("""
            WITH RECURSIVE ids(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM ids WHERE n<2000)
            INSERT INTO AppDataModel(data,type,app,time,`match`,rule,issue,version,image)
            SELECT '', 'DATA', 'demo', n, 0, '', 0, '', '' FROM ids
        """)
        AppDataAPI.clearOld()
        assertNull(AppDataAPI.get(unused))
        for (id in referenced) assertEquals("ocr", AppDataAPI.get(id)?.image)
        assertEquals(2000 + referenced.size, data.load(2100, 0, "", null, null, null).size)
    }

    @Test fun bufferReviewsKeepOnlyOpenAndRecentResolvedMcpRows() = runBlocking<Unit> {
        val dao = db.externalBillDao()
        suspend fun insert(id: String, state: String, age: Int, source: String = "yimu_mcp") =
            dao.insert(ExternalBillModel(source = source, remoteId = id, time = cutoff(age), reviewState = state))
        insert("old", "pending", 400)
        insert("duplicate", "duplicate_suspected", 400)
        insert("edge", "applied", 30)
        insert("recent", "ignored", 2)
        insert("settled", "applied", 31)
        insert("ordinary", "none", 1)
        insert("other", "pending", 1, source = "other")
        assertEquals(listOf("recent", "edge", "duplicate", "old"), dao.bufferReviews(cutoff(30)).map { it.remoteId })
    }

    @Test fun linksUseRemoteAndLocalIdsEvenWithoutWriteLogsOrCachedBill() = runBlocking<Unit> {
        val id = add()
        val links = db.mcpWriteAuditDao()
        val row = McpWriteAuditModel(localBillId = id, remoteBillId = "r")
        links.insert(row)
        links.insert(row.copy(action = "update_bill"))
        links.insert(row.copy(localBillId = 0, remoteBillId = "noLocal"))
        links.insert(row.copy(remoteBillId = " "))
        links.insert(row.copy(undone = true, remoteBillId = "gone"))
        links.insert(row.copy(action = "delete_bill", remoteBillId = "deleted"))
        assertEquals(id, links.contexts(listOf("r")).single().local.id)
        assertEquals("r", links.ledgerLinks(listOf(id), emptyList()).single().remoteBillId)
        assertTrue(links.wasAdded("r"))
        assertFalse(links.wasAdded("noLocal"))
        assertEquals(1, BillCacheCleaner.pruneIfNeeded(true, 7, now).synced)
        assertTrue(links.contexts(listOf("r")).isEmpty())
        assertEquals(id, links.ledgerLinks(emptyList(), listOf("r")).single().localBillId)
        assertEquals(2, links.deleteForRemote("r"))
        assertFalse(links.wasAdded("r"))
        assertTrue(links.activeForBill(id).isEmpty())
        val next = add()
        links.insert(row.copy(localBillId = next))
        assertEquals(1, links.deleteForBill(next))
        assertTrue(links.activeForRemote("r").isEmpty())
    }

    @Test fun expiredMirrorsFollowFailedAndUncommittedGroupsInBothDirections() = runBlocking<Unit> {
        val dao = db.externalBillDao()
        suspend fun link(local: Long, remote: String) {
            db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = local, remoteBillId = remote))
            dao.insert(ExternalBillModel(source = "yimu_mcp", remoteId = remote, time = cutoff(200)))
        }
        val parents = mutableListOf<Long>()
        for (state in BillState.entries) {
            val parent = add(state = state)
            confirm(parent)
            link(add(parent = parent), "child-$state")
            if (state == BillState.Synced) BillAPI.setSyncError(parent, "超时")
            val other = add()
            val child = add(state = state, parent = other)
            link(other, "parent-$state")
            if (state == BillState.Synced) BillAPI.setSyncError(child, "离线")
            parents += listOf(parent, other)
        }
        link(add(), "settled")
        val first = BillCacheCleaner.pruneIfNeeded(true, 7, now)
        assertEquals(1, first.external)
        assertNull(dao.find("yimu_mcp", "settled"))
        assertEquals(6, dao.count())
        parents.forEach { BillAPI.status(it, true) }
        val next = BillCacheCleaner.pruneIfNeeded(true, 7, now)
        assertEquals(12, next.synced)
        assertEquals(6, next.external)
        assertEquals(0, dao.count())
    }

    @Test fun pendingRefundDraftKeepsOriginalButHistoricalSourcesStayOutOfMcpQueries() = runBlocking<Unit> {
        val dao = db.externalBillDao()
        val draft = add(state = BillState.Edited)
        val original = add()
        confirm(original)
        val remote = "B$original"
        db.refundMatchDao().insert(RefundMatchModel(localBillId = draft, targetRemoteId = remote, status = "suggested"))
        val target = ExternalBillModel(source = "yimu_mcp", remoteId = remote, time = cutoff(200))
        dao.insert(target)
        dao.insert(target.copy(source = "legacy", remoteId = "legacy", time = now))
        assertEquals(0, BillCacheCleaner.pruneIfNeeded(true, 7, now).external)
        assertNotNull(BillAPI.get(original))
        assertEquals(listOf(remote), dao.ledgerRange(0, now).map { it.remoteId })
        assertEquals(listOf(remote), dao.cachedIds(listOf("legacy", remote)))
        assertEquals(2, dao.count())
    }
}
