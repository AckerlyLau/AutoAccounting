package org.ezbook.server.ledger.yimu

import org.ezbook.server.log.ServerLog
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.invalidResponse
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/** 复核、退款和撤销在多次 MCP 调用之间也必须互斥。单次 HTTP 写入仍由 YiMuWrites 保护。 */
internal val ledgerMutation = Mutex()

internal fun localDate(millis: Long) = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate()

/** 余额计算始终使用原始总额。一木的金额已经扣除了策略 A 的部分冲减。 */
internal suspend fun ExternalBillModel.mergeRemote(
    old: ExternalBillModel?, queryStarted: Long = Long.MAX_VALUE,
): ExternalBillModel {
    if (old == null) return this
    val refunds = Db.get().refundMatchDao()
    // 查询与写回可以并发。跨过写入或撤销的旧快照，以及未完成的冲减，不能覆盖原始总额。
    if (refunds.preserveSnapshot(remoteId, queryStarted)) return old
    val adjusted = if (old.refundedAmount > 0) refunds.adjustments(remoteId).sumOf { it.refundAmount } else 0.0
    // 即使服务短暂返回冲减前的旧金额，也不允许扩大可退余额。
    val gross = if (adjusted > 0) minOf(old.money, money + adjusted) else money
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
        LedgerBinding.ensure(client.binding)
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
        val recovery = RefundRecovery(client.binding, queryStarted, incoming)
        val fresh = incoming.mapNotNull { pipeline.process(it, recovery) }
        ledgerMutation.withLock {
            LedgerBinding.requireCurrent(client.binding)
            state.billsSynced(end)
        }
        val windowDays = TimeUnit.MILLISECONDS.toDays((end - start - 1).coerceAtLeast(0)) + 1
        return PullResult(fresh, incoming.size).also {
            ServerLog.i("YiMu pullAndReview windowDays=$windowDays windowMs=${end - start} fetched=${rows.size} " +
                "new=${fresh.size} pending=${it.pending} ms=${(System.nanoTime() - started) / 1_000_000}")
        }
    }
}
