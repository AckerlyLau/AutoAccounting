package org.ezbook.server.ledger.yimu

import android.os.SystemClock
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import kotlin.math.abs

/** URI 没有远端 ID。每次调起只抵消一张在时间、金额、方向上相符的新单。 */
object YiMuSelfWrites {
    private data class Receipt(val key: String, val type: String, val amount: Double, val time: Long, val until: Long)
    private val recent = mutableListOf<Receipt>()

    @Synchronized internal fun reset() = recent.clear()

    @Synchronized
    internal fun remember(bill: BillInfoModel, transferType: String?, now: Long = SystemClock.elapsedRealtime()) {
        recent.removeAll { it.until <= now }
        val type = transferType ?: if (bill.type == BillType.Income) "income" else "expense"
        val account = if (transferType != null) bill.accountNameFrom else bill.accountNameFrom.ifBlank { bill.accountNameTo }
        val to = if (transferType != null) bill.accountNameTo else ""
        val key = fingerprint(bill.bookName, type, bill.money, bill.time / 60_000, account, to, bill.remark)
        recent += Receipt(key, type, bill.money, bill.time, now + 180_000)
    }

    @Synchronized
    fun contains(fingerprint: String, now: Long = SystemClock.elapsedRealtime()) =
        recent.any { it.key == fingerprint && it.until > now }

    @Synchronized
    internal fun consume(bill: ExternalBillModel, now: Long = SystemClock.elapsedRealtime()): Boolean {
        recent.removeAll { it.until <= now }
        val match = recent.filter {
            it.type == bill.type && abs(it.amount - bill.money) <= 0.005 && abs(it.time - bill.time) <= 180_000
        }.minByOrNull { if (it.key == bill.fingerprint) -1L else abs(it.time - bill.time) } ?: return false
        return recent.remove(match)
    }
}
