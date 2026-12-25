package org.ezbook.server.refund

import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.junit.Assert.*
import org.junit.Test

class RefundMatchGuardTest {
    private val refund = BillInfoModel(type = BillType.IncomeRefund, money = 10.0, time = 99)
    private val row = ExternalBillModel(remoteId = "bill", type = "expense", money = 12.0, time = 90)
    private fun decide(index: String = "1", confidence: String = "0.85", item: ExternalBillModel = row) =
        RefundMatchGuard.decide(refund, listOf(item), RefundMatchTool.parse(
            "回答\n```json\n" + """{"candidateIndex":$index,"matchType":"full","confidence":$confidence,"reason":"一致"}""" + "\n```"))

    @Test fun markdownSelectionCorrectsPartialAndClamps() {
        assertEquals("partial", decide().matchType)
        assertEquals(row, decide().matchedCandidate)
        assertEquals("full", decide(item = row.copy(refundedAmount = 2.0)).matchType)
        assertEquals(1.0, decide(confidence = "3").confidence, 0.0)
        assertEquals(0.0, decide(confidence = "-3").confidence, 0.0)
        for ((v, tier) in listOf("0.85" to RefundTier.HIGH, "0.849" to RefundTier.MEDIUM,
            "0.5" to RefundTier.MEDIUM, "0.499" to RefundTier.LOW)) assertEquals(tier, decide(confidence = v).tier)
    }

    @Test fun invalidJudgmentsNeverLinkAnExpense() {
        listOf("2","-1","0","null","1.2","1.0","\"1\"","true").forEach { assertNull(it, decide(it).matchedCandidate) }
        assertNull(decide(item = row.copy(time = 100)).matchedCandidate)
        assertNull(decide(item = row.copy(refundedAmount = 2.006)).matchedCandidate)
        assertEquals("none", RefundMatchTool.parse("not json").matchType)
        assertEquals(RefundTier.LOW, RefundMatchGuard.decide(refund, listOf(row), RefundJudgment(1, "none", 1.0)).tier)
    }

    @Test fun onlyStrongIncomeSignals() {
        assertTrue(RefundDetector.isRefundSignal(refund))
        for (signal in listOf("退款", "退货", "原路退回", "冲正", "售后退")) {
            assertTrue(RefundDetector.isRefundSignal(refund.copy(type = BillType.Income, shopItem = signal)))
            assertFalse(RefundDetector.isRefundSignal(refund.copy(type = BillType.Expend, shopName = signal)))
        }
        assertFalse(RefundDetector.isRefundSignal(refund.copy(type = BillType.Income, remark = "转入")))
    }
}
