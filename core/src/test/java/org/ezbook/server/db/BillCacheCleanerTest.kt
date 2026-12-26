package org.ezbook.server.db

import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.BillAPI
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
            localBillId = localId, action = "add_bill", remoteBillId = "B$localId", writeLogId = "W$localId"
        ))
    }

    @Test fun exactCutoffsAndGroupDeletionAtBothRetentionPeriods() = runBlocking<Unit> {
        for (days in listOf(30, 7)) {
            db.billInfoDao().clear()
            val parent = add(cutoff(days) - 1)
            val child = add(now, parent = parent)
            val boundary = add(cutoff(days))
            val olderChild = add(parent = boundary)
            val newer = add(cutoff(days) + 1)
            listOf(parent, boundary, newer).forEach { confirm(it) }
            val counts = BillCacheCleaner.pruneIfNeeded(true, days, now)
            assertEquals(2, counts.synced)
            assertNull(BillAPI.get(parent))
            assertNull(BillAPI.get(child))
            for (id in listOf(boundary, olderChild, newer)) assertNotNull(BillAPI.get(id))
        }
    }

    @Test fun neverBreakGroupsWithOutstandingWorkOnEitherSide() = runBlocking<Unit> {
        val keep = mutableListOf<Long>()
        for (state in listOf(BillState.Edited, BillState.Wait2Edit)) {
            val pending = add(state = state)
            val synced = add()
            keep += listOf(pending, add(parent = pending), synced, add(state = state, parent = synced))
        }
        for (action in listOf("add_bill", "add_bills", "add_transfer")) {
            val parent = add()
            val child = add(parent = parent)
            db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = child, action = action, writeLogId = action))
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

    @Test fun disabledMcpRetainsLocalYearAndInvalidDaysUseThirty() = runBlocking<Unit> {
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

    @Test fun parentReceiptCompletesMergedGroupAndOrphanDeletionKeepsRealChildren() = runBlocking<Unit> {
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
    @Test fun localAndUriOriginalsRemainEvenWhenMcpTurnsOn() = runBlocking<Unit> {
        val original = add()
        val child = add(parent = original)
        val guard = listOf(
            McpWriteAuditModel(writeLogId = "W1", remoteBillId = "B1", undone = true),
            McpWriteAuditModel(writeLogId = "local-review:pending", remoteBillId = "B2"),
            McpWriteAuditModel(writeLogId = "", remoteBillId = "B3"),
            McpWriteAuditModel(writeLogId = "W4", remoteBillId = ""),
            McpWriteAuditModel(writeLogId = "W5", remoteBillId = "B5", action = "delete_bill")
        ).map { row ->
            val id = add()
            db.mcpWriteAuditDao().insert(row.copy(action = row.action.ifBlank { "add_bill" }, localBillId = id))
            id
        }
        val pending = add()
        confirm(pending)
        db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = pending, action = "update_bill",
            writeLogId = "local-review:edit", remoteBillId = "B$pending"))
        for (enabled in listOf(false, true)) {
            assertEquals(0, BillCacheCleaner.pruneIfNeeded(enabled, 7, now).synced)
            (guard + listOf(original, child, pending)).forEach { assertNotNull(BillAPI.get(it)) }
        }
    }

    @Test fun boundLinksExcludeIsolatedConnectionsAndUnfinishedUpdates() = runBlocking<Unit> {
        val first = add()
        val second = add()
        val third = add()
        val audit = db.mcpWriteAuditDao()
        val current = "bind:0123456789abcdef"
        db.settingDao().set("yimu_active_binding", current)
        val row = McpWriteAuditModel(localBillId = first, action = "add_bill", remoteBillId = "r",
            summary = "$current|", writeLogId = "w1")
        audit.insert(row)
        audit.insert(row.copy(localBillId = second, writeLogId = "w2", summary = "bind:fedcba9876543210|"))
        val pending = audit.insert(row.copy(action = "update_bill", writeLogId = "local-review:pending"))
        val unconfirmed = audit.insert(row.copy(localBillId = third, remoteBillId = "", writeLogId = "local-review:add"))
        assertEquals(2, audit.unresolved().size)
        assertEquals("w1", audit.contexts(listOf("r")).single().writeLogId)
        assertEquals(setOf(first, third), audit.ledgerLinks(listOf(first, second, third), listOf("r")).map { it.localBillId }.toSet())
        assertTrue(audit.wasAdded("r"))
        assertEquals(0, BillCacheCleaner.pruneIfNeeded(true, 7, now).synced)
        assertEquals(1, audit.deleteIntent(pending))
        assertEquals(1, audit.closeAudit(unconfirmed))
        assertEquals(1, BillCacheCleaner.pruneIfNeeded(true, 7, now).synced)
        assertNotNull(BillAPI.get(second))
        assertTrue(audit.isolateActive() > 0)
        assertFalse(audit.wasAdded("r"))
        assertTrue(audit.ledgerLinks(listOf(second), listOf("r")).isEmpty())
        assertEquals(2, audit.activeForRemote("r").size)
        assertTrue(audit.activeForBill(second).isNotEmpty())
    }
}
