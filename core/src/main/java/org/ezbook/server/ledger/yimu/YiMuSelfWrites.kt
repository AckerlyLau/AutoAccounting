package org.ezbook.server.ledger.yimu

import android.os.SystemClock
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel

/** URL Scheme 没有远端 ID，仅在三分钟内按同一指纹识别本进程的调起。 */
object YiMuSelfWrites {
    private val expires = mutableMapOf<String, Long>()

    @Synchronized
    internal fun remember(bill: BillInfoModel, transferType: String?, now: Long = SystemClock.elapsedRealtime()) {
        expires.entries.removeAll { it.value <= now }
        val type = transferType ?: if (bill.type == BillType.Income) "income" else "expense"
        val account = if (transferType != null) bill.accountNameFrom else bill.accountNameFrom.ifBlank { bill.accountNameTo }
        val to = if (transferType != null) bill.accountNameTo else ""
        val key = fingerprint(bill.bookName, type, bill.money, bill.time / 60_000, account, to, bill.remark)
        expires[key] = now + 180_000
    }

    @Synchronized
    fun contains(fingerprint: String, now: Long = SystemClock.elapsedRealtime()) = (expires[fingerprint] ?: 0L) > now
}
