package org.ezbook.server.ledger.yimu

import org.ezbook.server.db.Db
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.tools.roundAmount

/** 一次权威查询共用一次恢复索引。只处理镜像缺行的线上金额，不能对离线缓存再加一次退款。 */
internal class RefundRecovery(
    private val binding: String,
    private val queryStarted: Long,
    private val incoming: List<ExternalBillModel>,
) {
    private var recovered: Map<String, ExternalBillModel?>? = null

    suspend fun merge(remote: ExternalBillModel, old: ExternalBillModel?): ExternalBillModel? {
        if (old != null) return remote.mergeRemote(old, queryStarted)
        val index = recovered ?: load().also { recovered = it }
        return if (remote.remoteId in index) index[remote.remoteId] else remote
    }

    private suspend fun load(): Map<String, ExternalBillModel?> {
        val db = Db.get()
        val applied = db.refundMatchDao().byStatus("applied")
        if (applied.isEmpty()) return emptyMap()
        val rows = incoming.associateBy { it.remoteId }
        val groups = applied.filter { it.targetRemoteId in rows }.groupBy { it.targetRemoteId }.toMutableMap()
        // 正常清理不会删除活跃退款的原单。只有确实缺行时才分批读回执。
        for (ids in groups.keys.chunked(400)) {
            db.externalBillDao().findRemote(ids).forEach { groups.remove(it.remoteId) }
        }
        if (groups.isEmpty()) return emptyMap()
        val logs = groups.values.flatten().associate { it.id to runCatching { it.auditIds() }.getOrDefault(emptyList()) }
        val pending = logs.values.flatten().toMutableSet()
        val receipts = mutableMapOf<String, McpWriteAuditModel>()
        var offset = 0
        while (pending.isNotEmpty()) {
            val page = db.mcpWriteAuditDao().list(200, offset)
            for (row in page) {
                if (row.boundTo(binding) && pending.remove(row.writeLogId) && !row.undone &&
                    row.writeLogId.isNotBlank() && !McpAuditService.requiresManualReview(row.writeLogId)) {
                    receipts[row.writeLogId] = row
                }
            }
            if (page.size < 200) break
            offset += page.size
        }
        return groups.mapValues { (id, matches) -> recover(rows.getValue(id), matches, logs, receipts) }
    }

    private fun recover(
        row: ExternalBillModel, matches: List<RefundMatchModel>, logs: Map<Long, List<String>>,
        receipts: Map<String, McpWriteAuditModel>,
    ): ExternalBillModel? {
        if (row.type != "expense") return null
        var adjusted = 0.0
        var paid = 0.0
        var first: McpWriteAuditModel? = null
        var firstAdjustment: McpWriteAuditModel? = null
        for (match in matches) {
            if (match.updatedAt >= queryStarted || !match.refundAmount.isFinite() || match.refundAmount <= 0) return null
            val steps = logs.getValue(match.id).map { id ->
                receipts[id]?.takeIf { it.localBillId == match.localBillId } ?: return null
            }
            val origin = steps.firstOrNull()?.takeIf { it.remoteBillId == row.remoteId } ?: return null
            if (first == null || first.id > origin.id) first = origin
            if (match.strategy == ADJUST_ORIGIN) {
                // 整退已删单。部分退款必须有确实冲减原单的回执，不能将旧的冲减前响应抬高为新原额。
                if (match.matchType != "partial" || origin.action != "update_bill") return null
                if (steps.any { it.remoteBillId != row.remoteId }) return null
                if (firstAdjustment == null || firstAdjustment.id > origin.id) firstAdjustment = origin
                adjusted += match.refundAmount
            } else if (match.strategy != "strategy_b_tag_income" || origin.action != "set_bill_tags" ||
                steps.last().action != "add_bill") return null
            paid += match.refundAmount
        }
        // 旧版打标快照可能只有标签。最早一次 A 的写前金额仍然是原额，后续 A 的快照可能已是净额。
        fun McpWriteAuditModel.before() = AuditSnapshot.open(beforeJson, writeLogId, row.remoteId, before = true)
        val initial = first?.before()
        val basis = if (initial?.field("amount") != null) initial else firstAdjustment?.before()
        val cap = runCatching { basis?.optionalMoney("amount") }.getOrElse { return null }
        val gross = (row.money + adjusted).roundAmount()
        if (adjusted > 0 && cap == null || cap != null && gross > cap) return null
        // B 只减少可退余额。若远端已带回累计已退额，不重复计入。
        val prior = runCatching { initial?.optionalMoney("refunded_amount") }.getOrElse { return null } ?: 0.0
        val refunded = if (matches.any { it.matchType == "full" }) gross
            else maxOf((prior + paid).roundAmount(), row.refundedAmount)
        return row.copy(money = gross, refundedAmount = refunded).withFingerprint()
    }
}
