package org.ezbook.server.db

import androidx.room.withTransaction
import org.ezbook.server.constant.DefaultData
import java.util.concurrent.TimeUnit

/** 只裁剪双向模式的本机缓存，保留账单关联。其他模式的本地账本不设期限。 */
object BillCacheCleaner {
    data class Pruned(val synced: Int, val external: Int, val retentionDays: Int)

    fun retentionDays(days: Int) = if (days == 7) 7 else DefaultData.LOCAL_BILL_CACHE_DAYS

    suspend fun pruneIfNeeded(
        yimuMcpEnabled: Boolean,
        localBillCacheDays: Int = DefaultData.LOCAL_BILL_CACHE_DAYS,
        now: Long = System.currentTimeMillis(),
    ): Pruned {
        if (!yimuMcpEnabled) return Pruned(0, 0, 0)
        val days = retentionDays(localBillCacheDays)
        fun cutoff(age: Int) = now - TimeUnit.DAYS.toMillis(age.toLong())
        val db = Db.get()
        return db.withTransaction {
            val synced = db.billInfoDao().deleteOldSynced(cutoff(days))
            val external = db.externalBillDao().deleteExpired(cutoff(90))
            db.refundMatchDao().deleteOrphanSuggestions(cutoff(days))
            Pruned(synced, external, days)
        }
    }
}
