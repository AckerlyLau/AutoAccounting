package net.ankio.auto.ui.screen.bill

import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.junit.Assert.assertEquals
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDate

class BillDayHeaderTest {
    private fun b(t: BillType, m: Double, notCount: Boolean = false) = BillInfoModel().apply {
        type = t; money = m; if (notCount) setFlag(BillInfoModel.FLAG_NOT_COUNT, true)
    }

    @Test fun relativeDay() {
        val today = LocalDate.of(2026, 10, 16)
        assertEquals(BillDayHeader.Day.TODAY, BillDayHeader.dayOf("2026-10-16", today))
        assertEquals(BillDayHeader.Day.YESTERDAY, BillDayHeader.dayOf("2026-10-15", today))
        assertEquals(BillDayHeader.Day.OTHER, BillDayHeader.dayOf("2026-10-10", today))
        assertEquals(BillDayHeader.Day.OTHER, BillDayHeader.dayOf("garbage", today))
    }

    @Test fun netExcludesTransfersAndNotCounted() {
        val bills = listOf(
            b(BillType.Expend, 28.0), b(BillType.ExpendReimbursement, 4.0),
            b(BillType.Income, 10.0), b(BillType.IncomeRefund, 0.005),
            b(BillType.Transfer, 500.0), b(BillType.Expend, 99.0, notCount = true),
        )
        assertEquals(BigDecimal("-22.00"), BillDayHeader.net(bills))   // -32 +10 +0.005 = -21.995 → HALF_UP -22.00
        assertEquals("-¥32.00", BillDayHeader.format(BillDayHeader.net(listOf(b(BillType.Expend, 28.0), b(BillType.Expend, 4.0)))))
        assertEquals("+¥8,888.00", BillDayHeader.format(BillDayHeader.net(listOf(b(BillType.Income, 8888.0)))))
        assertEquals("¥0.00", BillDayHeader.format(BillDayHeader.net(listOf(b(BillType.Transfer, 1.0)))))
    }

    @Test fun netIgnoresDebtFlowsAndNonFiniteRows() {
        val rows = listOf(BillType.ExpendRepayment, BillType.ExpendLending, BillType.IncomeRepayment,
            BillType.IncomeLending).mapIndexed { i, t -> b(t, 10.0 * (i + 1)) }
        assertEquals(BigDecimal("8.00"), BillDayHeader.net(rows + listOf(
            b(BillType.Income, Double.POSITIVE_INFINITY), b(BillType.Expend, Double.NaN),
            b(BillType.IncomeRefund, 10.0), b(BillType.ExpendReimbursement, 2.0))))
    }
}
