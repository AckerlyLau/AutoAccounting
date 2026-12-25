package org.ezbook.server.analysis

import org.ezbook.server.tools.*

import org.ezbook.server.db.model.BillInfoModel
import org.junit.Assert.assertEquals
import org.junit.Test

class BillMergerFeeTest {

    @Test
    fun fillsTargetFeeFromSourceWhenTargetIsZero() {
        val parent = BillInfoModel(fee = 0.0)
        BillMerger.mergeFeeInfo(BillInfoModel(fee = 1.55), parent)
        assertEquals(1.55, parent.fee, 0.0)
    }

    @Test
    fun keepsTargetFeeWhenBothNonZero() {
        val parent = BillInfoModel(fee = 2.0)
        BillMerger.mergeFeeInfo(BillInfoModel(fee = 3.5), parent)
        assertEquals(2.0, parent.fee, 0.0)
    }

    @Test
    fun keepsTargetFeeWhenSourceIsZero() {
        val parent = BillInfoModel(fee = 2.0)
        BillMerger.mergeFeeInfo(BillInfoModel(fee = 0.0), parent)
        assertEquals(2.0, parent.fee, 0.0)
    }
}
