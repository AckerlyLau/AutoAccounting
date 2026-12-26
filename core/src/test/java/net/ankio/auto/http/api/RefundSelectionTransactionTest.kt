package net.ankio.auto.http.api

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.testing.CoreTestBase
import org.ezbook.server.tools.BillExportSignal
import org.junit.Assert.*
import org.junit.Test

class RefundSelectionTransactionTest : CoreTestBase() {
    private val refund = BillInfoModel(type = BillType.IncomeRefund, state = BillState.Edited,
        money = 15.0, extendData = "original")

    @Test fun switchIsolatesBareRefundsOnceWithoutChangingBillsOrReceipts() = runBlocking<Unit> {
        val bills = db.billInfoDao()
        val matches = db.refundMatchDao()
        val states = listOf(BillState.Edited, BillState.Wait2Edit, BillState.Synced)
        val selections = states.map { bills.insert(refund.copy(state = it)) }
        bills.insert(refund.copy(extendData = " \t\n"))
        bills.insert(refund.copy(type = BillType.IncomeReimbursement))
        bills.insert(refund.copy(type = BillType.Expend))
        val receipt = RefundMatchModel(localBillId = bills.insert(refund), targetRemoteId = refund.extendData,
            status = "applied", writeLogIdsJson = """["receipt"]""")
        val receiptId = matches.insert(receipt)
        val undone = matches.insert(RefundMatchModel(localBillId = selections.first(),
            targetRemoteId = refund.extendData, status = "undone"))
        val other = matches.insert(RefundMatchModel(localBillId = selections.last(),
            targetRemoteId = "earlier", status = "isolated"))
        suspend fun switch(now: Long) = db.withTransaction {
            matches.isolateSelections(now)
            matches.isolateAll()
        }
        switch(4)
        switch(5)
        val markers = matches.list().filter { it.id !in setOf(receiptId, undone, other) }
        assertEquals(selections, markers.map { it.localBillId }.sorted())
        markers.forEach {
            assertEquals(RefundMatchModel(id = it.id, localBillId = it.localBillId,
                targetRemoteId = refund.extendData, status = "isolated", refundAmount = refund.money,
                createdAt = 4, updatedAt = 4), it)
        }
        assertEquals(receipt.copy(id = receiptId, status = "isolated"), matches.withWrites().single())
        assertEquals("undone", matches.byId(undone)?.status)
        states.zip(selections).forEach { (state, id) ->
            assertEquals(refund.copy(id = id, state = state), bills.queryId(id))
        }
        // 曾隔离的同号目标重新被显式选中，再切换时也要封住新行。
        val newer = matches.insert(RefundMatchModel(localBillId = selections[1], targetRemoteId = refund.extendData,
            status = "suggested", reason = "second", refundAmount = refund.money))
        switch(6)
        assertEquals("isolated", matches.byId(newer)?.status)
        assertEquals("second", matches.byId(newer)?.reason)
        assertEquals(2, matches.byLocalBill(selections[1]).size)
    }

    @Test fun checkedWriteRollsBackBothSidesAndOnlyNotifiesAfterCommit() = runBlocking<Unit> {
        val matches = db.refundMatchDao()
        val ids = mutableListOf<Long>()
        var notifications = 0
        BillExportSignal.register { notifications++ }
        try {
            val row = RefundMatchModel(targetRemoteId = refund.extendData, status = "suggested")
            val rejected = BillAPI.putChecked(refund) { id ->
                ids += id
                matches.insert(row.copy(localBillId = id))
                error("binding changed")
            }
            assertEquals(0L, rejected)
            assertNull(db.billInfoDao().queryId(ids.single()))
            assertFalse(matches.hasAny())
            assertEquals(0, notifications)
            val id = BillAPI.putChecked(refund.copy(money = 15.002)) { saved ->
                assertEquals(refund.copy(id = saved), db.billInfoDao().queryId(saved))
                assertEquals(0, notifications)
                matches.insert(row.copy(localBillId = saved))
            }
            assertTrue(id > 0)
            val saved = matches.byLocalBill(id).single()
            assertEquals(1, notifications)
            val edit = refund.copy(id = id, extendData = "other")
            val cancelled = runCatching {
                BillAPI.putChecked(edit) {
                    matches.update(saved.copy(status = "undone"))
                    throw CancellationException()
                }
            }
            assertTrue(cancelled.exceptionOrNull() is CancellationException)
            assertEquals(refund.copy(id = id), db.billInfoDao().queryId(id))
            assertEquals(saved, matches.byLocalBill(id).single())
            assertEquals(0L, BillAPI.putChecked(edit) { error("expired") })
            assertEquals(refund.copy(id = id), db.billInfoDao().queryId(id))
            var invalidCallbacks = 0
            assertEquals(0L, BillAPI.putChecked(refund.copy(money = 0.001)) { invalidCallbacks++ })
            assertEquals(0L, BillAPI.putChecked(refund.copy(id = id + 1)) { invalidCallbacks++ })
            assertEquals(0, invalidCallbacks)
            assertEquals(1, notifications)
        } finally {
            BillExportSignal.register(null)
        }
    }
}
