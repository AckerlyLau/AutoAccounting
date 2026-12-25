package org.ezbook.server.refund

import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel

object RefundDetector {
    private val signal = Regex("退款|退货|原路退回|冲正|售后退|退回原|退费|退还货款")
    fun isRefundSignal(bill: BillInfoModel) = bill.type == BillType.IncomeRefund ||
        bill.type == BillType.Income && listOf(bill.shopName, bill.shopItem, bill.remark).any(signal::containsMatchIn)
}
