package org.ezbook.server.refund

import kotlinx.coroutines.sync.withLock
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.yimu.BillQuery
import org.ezbook.server.ledger.yimu.YiMuMcpClient
import org.ezbook.server.ledger.yimu.YiMuSyncBatch
import org.ezbook.server.ledger.yimu.ledgerMutation
import org.ezbook.server.ledger.yimu.localDate
import org.ezbook.server.ledger.yimu.mergeRemote
import org.ezbook.server.tools.runCatchingExceptCancel
import java.util.concurrent.TimeUnit
import kotlin.math.abs

internal fun ExternalBillModel.eligible(bill: BillInfoModel) =
    type == "expense" && remoteId.isNotBlank() && !isExcluded && time in 1..bill.time &&
        bill.money.isFinite() && bill.money > 0 && money.isFinite() && refundedAmount >= 0 &&
        money - refundedAmount + 0.005 >= bill.money

class RefundCandidateFinder(private val client: YiMuMcpClient? = null) {
    suspend fun find(bill: BillInfoModel) = YiMuSyncBatch.run { findCandidates(bill) }

    private suspend fun findCandidates(bill: BillInfoModel): List<ExternalBillModel> {
        val dao = Db.get().externalBillDao()
        val keywords = listOf(bill.shopName, bill.shopItem, bill.remark)
            .flatMap { it.split(Regex("退款|退货|原路退回|[\\s，,：:]+")) }.filter { it.length >= 2 }
        var online = client
        for (days in listOf(30L, 90L)) {
            val start = bill.time - TimeUnit.DAYS.toMillis(days)
            val queryStarted = System.currentTimeMillis()
            val remote = online?.let {
                runCatchingExceptCancel {
                    it.queryAllBills(BillQuery(type = "expense", startDate = localDate(start), endDate = localDate(bill.time)))
                }.onFailure { online = null }.getOrNull()
            }
            val candidates = ledgerMutation.withLock {
                val rows = remote ?: dao.range(start, bill.time)
                val valid = rows.filter { it.time >= start && it.eligible(bill) }.distinctBy { it.remoteId }
                val mirrors = if (remote == null) emptyMap() else valid.map { it.remoteId }
                    .chunked(500).flatMap { dao.findRemote(it) }.associateBy { it.remoteId }
                val selected = valid.mapNotNull { row ->
                    val previous = mirrors[row.remoteId]
                    if (remote != null && YiMuSyncBatch.stale(row.remoteId)) previous
                    else row.mergeRemote(previous, queryStarted)
                }.filter { it.eligible(bill) }
                    .sortedWith(compareByDescending<ExternalBillModel> { score(it, bill, keywords) }.thenByDescending { it.time })
                    .take(12)
                // history 仅提供编辑期间的原单快照，不抢占下次增量复核。
                if (remote != null) selected.forEach { dao.upsert(it) }
                selected
            }
            if (candidates.isNotEmpty()) return candidates
        }
        return emptyList()
    }

    private fun score(row: ExternalBillModel, bill: BillInfoModel, keywords: List<String>): Int {
        val account = row.account.isNotBlank() && row.account in listOf(bill.accountNameFrom, bill.accountNameTo, bill.channel)
        val shared = keywords.any { row.remark.contains(it, true) }
        return (if (abs(row.money - bill.money) <= 0.005) 4 else 0) +
            (if (account) 2 else 0) + (if (shared) 1 else 0)
    }
}
