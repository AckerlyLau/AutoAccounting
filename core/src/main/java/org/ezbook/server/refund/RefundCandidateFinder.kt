package org.ezbook.server.refund

import kotlinx.coroutines.sync.withLock
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.yimu.BillQuery
import org.ezbook.server.ledger.yimu.LedgerBinding
import org.ezbook.server.ledger.yimu.YiMuMcpClient
import org.ezbook.server.ledger.yimu.YiMuSyncBatch
import org.ezbook.server.ledger.yimu.ledgerMutation
import org.ezbook.server.ledger.yimu.localDate
import org.ezbook.server.ledger.yimu.RefundRecovery
import org.ezbook.server.tools.runCatchingExceptCancel
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlin.math.abs

internal fun ExternalBillModel.eligible(bill: BillInfoModel) =
    type == "expense" && remoteId.isNotBlank() && !isExcluded && time in 1..bill.time &&
        bill.money.isFinite() && bill.money > 0 && money.isFinite() && refundedAmount >= 0 &&
        money - refundedAmount + 0.005 >= bill.money

class RefundCandidateFinder(private val client: YiMuMcpClient? = null) {
    suspend fun find(bill: BillInfoModel) = YiMuSyncBatch.run { findCandidates(bill) }

    private suspend fun findCandidates(bill: BillInfoModel): List<ExternalBillModel> {
        if (client != null) LedgerBinding.ensure(client.binding)
        val dao = Db.get().externalBillDao()
        val keywords = listOf(bill.shopName, bill.shopItem, bill.remark)
            .flatMap { it.split(Regex("退款|退货|原路退回|[\\s，,：:]+")) }.filter { it.length >= 2 }
        var online = client
        var coveredStart: Long? = null
        var coveredRows = emptyList<ExternalBillModel>()
        for (days in listOf(30L, 90L)) {
            val start = bill.time - TimeUnit.DAYS.toMillis(days)
            val queryStarted = System.currentTimeMillis()
            val remote = online?.let {
                runCatchingExceptCancel {
                    it.queryAllBills(BillQuery(type = "expense", startDate = localDate(start), endDate = localDate(bill.time)))
                }.onFailure { online = null }.getOrNull()
            }
            val candidates = ledgerMutation.withLock {
                if (client != null) LedgerBinding.requireCurrent(client.binding)
                // query_bills 按自然日查询。扩窗失败时，已查日期和已见 ID 均不能再由旧镜像填充。
                // 首日早于 30 天精确界线的远端记录，此时仍可按 90 天窗口参与匹配。
                val authoritative = remote ?: coveredRows
                val knownIds = authoritative.mapTo(hashSetOf()) { it.remoteId }
                val rows = if (remote != null) remote else {
                    val cache = dao.range(start, coveredStart?.minus(1) ?: bill.time)
                    authoritative + cache.filterNot { it.remoteId in knownIds }
                }
                // 远端金额可能已净扣 A，而已退额同时包含 A。先还原口径，再判断余额。
                val valid = rows.filter {
                    it.source == "yimu_mcp" && it.type == "expense" && it.time in start..bill.time
                }.distinctBy { it.remoteId }
                val mirrors = valid.map { it.remoteId }.filter { it in knownIds }
                    .chunked(500).flatMap { dao.findRemote(it) }.associateBy { it.remoteId }
                val recovery = client?.let { RefundRecovery(it.binding, queryStarted, authoritative) }
                val selected = valid.mapNotNull { row ->
                    if (row.remoteId !in knownIds || recovery == null) return@mapNotNull row
                    val previous = mirrors[row.remoteId]
                    if (YiMuSyncBatch.stale(row.remoteId)) previous else recovery.merge(row, previous)
                }.filter { it.eligible(bill) }
                    .sortedWith(compareByDescending<ExternalBillModel> { score(it, bill, keywords) }.thenByDescending { it.time })
                    .take(12)
                // history 仅提供编辑期间的原单快照，不抢占下次增量复核。
                selected.filter { it.remoteId in knownIds }.forEach { dao.upsert(it) }
                selected
            }
            if (candidates.isNotEmpty()) return candidates
            if (remote != null) {
                coveredStart = localDate(start).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
                coveredRows = remote
            }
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
