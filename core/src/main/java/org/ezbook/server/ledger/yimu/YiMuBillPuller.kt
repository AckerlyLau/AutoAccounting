package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.invalidResponse
import org.ezbook.server.log.ServerLog
import org.ezbook.server.tools.roundAmount
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit

internal fun localDate(millis: Long) = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate()

/** 仅策略 A 的已执行部分退款改变一木原单金额。策略 B 另记收入。 */
internal suspend fun ExternalBillModel.appliedReduction(): Double =
    if (refundedAmount > 0) Db.get().refundMatchDao().adjustments(remoteId).sumOf { it.refundAmount }.roundAmount()
    else 0.0

/** 余额计算始终使用原始总额。一木的金额已经扣除了策略 A 的部分冲减。 */
internal suspend fun ExternalBillModel.mergeRemote(
    old: ExternalBillModel?, queryStarted: Long = Long.MAX_VALUE,
): ExternalBillModel? {
    val refunds = Db.get().refundMatchDao()
    if (old == null) {
        // 完成退款后意外丢失了镜像。只有新返回的净额、累计已退额能相互印证才恢复。
        val applied = refunds.byTarget(remoteId).filter { it.status == "applied" }
        val latest = applied.maxByOrNull { it.updatedAt } ?: return this
        if (applied.any { it.matchType == "full" }) return null
        val gross = (money + applied.filter { it.strategy == ADJUST_ORIGIN }.sumOf { it.refundAmount }).roundAmount()
        val cumulative = (refundedAmount + applied.sumOf { it.refundAmount }).roundAmount()
        val balance = listOf(refundedAmount, cumulative).firstOrNull { latest.matchesBalance(gross, it) }
            ?: return null
        return copy(money = gross, refundedAmount = balance).withFingerprint()
    }
    // 查询与写回可以并发。跨过写入或删除的旧快照，以及未完成的冲减，不能覆盖原始总额。
    if (refunds.hasUnfinishedRefund(remoteId) || refunds.preserveSnapshot(remoteId, queryStarted)) return old
    val adjusted = old.appliedReduction()
    // 即使服务短暂返回冲减前的旧金额，也不允许扩大可退余额。
    val gross = if (adjusted > 0) minOf(old.money, (money + adjusted).roundAmount()) else money
    return copy(
        id = old.id, origin = old.origin, reviewState = old.reviewState, suggestedPatchJson = old.suggestedPatchJson,
        money = gross, refundedAmount = maxOf(old.refundedAmount, refundedAmount),
    ).withFingerprint()
}

data class PullResult(val newBills: List<ExternalBillModel>, val processed: Int) {
    val pending get() = newBills.count { it.reviewState in setOf("pending", "duplicate_suspected") }
}

class YiMuBillPuller(
    private val client: YiMuMcpClient,
    private val pipeline: YiMuReviewPipeline = YiMuReviewPipeline(client),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private companion object { val pulling = Mutex() }

    suspend fun pullAndReview(days: Int? = null): PullResult = pulling.withLock {
        YiMuSyncBatch.run { pull(days) }
    }

    private suspend fun pull(days: Int?): PullResult {
        require(days == null || days in 1..90)
        val started = System.nanoTime()
        val state = Db.get().ledgerSyncStateDao()
        val end = now()
        val last = state.get()?.lastBillSyncTime ?: 0
        val start = if (days == null && last in 1..end) last - 300_000
            else end - TimeUnit.DAYS.toMillis((days ?: 7).toLong())
        val queryStarted = System.currentTimeMillis()
        val rows = client.queryAllBills(BillQuery(
            startDate = localDate(start), endDate = localDate(end), includeExcluded = true,
        ))
        // 先校验全部页面，缺少时间的行无法判断归属，不能当作窗口外的旧单跳过。
        if (rows.any { it.remoteId.isBlank() || it.time <= 0 || it.type.isBlank() }) invalidResponse()
        val incoming = rows.filter { it.time in start..end }.distinctBy { it.remoteId }.sortedBy { it.time }
        val fresh = incoming.mapNotNull { pipeline.process(it, queryStarted) }
        state.billsSynced(end)
        val windowDays = TimeUnit.MILLISECONDS.toDays((end - start - 1).coerceAtLeast(0)) + 1
        return PullResult(fresh, incoming.size).also {
            ServerLog.i("YiMu pullAndReview windowDays=$windowDays windowMs=${end - start} fetched=${rows.size} " +
                "new=${fresh.size} pending=${it.pending} ms=${(System.nanoTime() - started) / 1_000_000}")
        }
    }
}
