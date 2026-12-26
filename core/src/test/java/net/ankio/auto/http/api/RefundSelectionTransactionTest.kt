package net.ankio.auto.http.api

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
                error("selection changed")
            }
            assertEquals(0L, rejected)
            assertNull(db.billInfoDao().queryId(ids.single()))
            assertFalse(matches.list().isNotEmpty())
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
