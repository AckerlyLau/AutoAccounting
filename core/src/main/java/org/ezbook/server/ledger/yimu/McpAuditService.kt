package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import com.google.gson.JsonParser
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.log.ServerLog
import org.ezbook.server.db.model.McpWriteAuditModel

internal fun RefundMatchModel.auditIds() = JsonParser.parseString(writeLogIdsJson).asJsonArray.map { it.asString }

class McpAuditService(private val client: YiMuMcpClient) {
    companion object {
        private const val LOCAL_REVIEW = "local-review:"
        fun requiresManualReview(writeLogId: String) = writeLogId.startsWith(LOCAL_REVIEW)

        internal suspend fun rowsFor(id: String, expected: McpWriteAuditModel?): List<McpWriteAuditModel> {
            require(id.isNotBlank())
            val rows = Db.get().mcpWriteAuditDao().forWrite(id)
            if (expected != null) {
                if (rows.none { it.id == expected.id && it.summary == expected.summary &&
                        it.localBillId == expected.localBillId && it.remoteBillId == expected.remoteBillId &&
                        it.action == expected.action && it.createdAt == expected.createdAt }) LedgerBinding.blocked()
                return rows.filter { it.summary == expected.summary }
            }
            if (rows.isEmpty() || rows.map { it.summary }.distinct().size > 1) LedgerBinding.blocked()
            return rows
        }

        suspend fun activeWrite(localBillId: Long) = Db.get().mcpWriteAuditDao().activeForBill(localBillId)
            .firstOrNull { it.remoteBillId.isNotBlank() && it.writeLogId.isNotBlank() && !requiresManualReview(it.writeLogId) && it.action != "delete_bill" }

        /** 只允许单一目标。退款收入、被冲减的原单、半完成写入和批量回执都不能按单笔处理。 */
        internal suspend fun linkedBill(id: Long, forUpdate: Boolean): McpWriteAuditModel? {
            val db = Db.get()
            val rows = db.mcpWriteAuditDao().activeForBill(id)
            val latest = rows.firstOrNull() ?: return null
            val binding = LedgerBinding.current() ?: return null
            if (rows.any { !it.boundTo(binding) || requiresManualReview(it.writeLogId) }) return null
            val remote = latest.remoteBillId
            if (remote.isBlank() || rows.any { it.remoteBillId != remote || it.writeLogId.isBlank() ||
                    it.action == "add_bills" || it.action == "delete_bill" || forUpdate && it.action == "add_transfer" }
            ) return null
            if (db.refundMatchDao().hasActiveLink(id, remote)) return null
            return latest
        }

        /** 本地确认人工处理过的整条关联，不向远端发撤销。已关闭的旧凭证不能影响后来重新写入的账单。 */
        suspend fun dismiss(writeLogId: String, expected: McpWriteAuditModel? = null) = ledgerMutation.withLock {
            val db = Db.get()
            val audit = db.mcpWriteAuditDao()
            YiMuWrites.guardedWrite(0L) {
                db.withTransaction {
                    val rows = rowsFor(writeLogId, expected)
                    val row = rows.first()
                    val localId = row.localBillId
                    val refunds = db.refundMatchDao()
                    val matches = if (localId > 0) refunds.byLocalBill(localId) else refunds.withWrites()
                    val active = LedgerBinding.current()
                    val isolated = active != null && !row.boundTo(active)
                    val related = matches.filter { it.status != "undone" && writeLogId in it.auditIds() &&
                        (it.status == "isolated") == isolated }
                    if (rows.all { it.undone } && related.isEmpty()) return@withTransaction
                    // 单独核销不确定的编辑或撤销步骤，不能顺带销掉仍有效的新增凭证。
                    val close = rows.toMutableList()
                    if (localId > 0 && (!requiresManualReview(writeLogId) || related.isNotEmpty())) {
                        close += audit.activeForBill(localId).filter { it.summary.substringBefore('|') == row.summary.substringBefore('|') }
                    }
                    for (refund in related) {
                        for (id in refund.auditIds()) close += audit.forWrite(id).filter {
                            it.localBillId == localId && it.summary == row.summary
                        }
                        finishRefund(refund)
                    }
                    for (item in close.distinctBy { it.id }) {
                        audit.closeAudit(item.id)
                        YiMuSyncBatch.mirrorChanged(item.remoteBillId)
                        YiMuSyncBatch.invalidate(item.localBillId)
                    }
                }
            }
            ServerLog.i("YiMu audit dismissed")
        }

        /** 仅在用户确认已人工还原整组退款或远端确认全部撤销后调用，随当前事务一起提交。 */
        internal suspend fun finishRefund(match: RefundMatchModel) {
            val db = Db.get()
            if (match.status == "applied") {
                val dao = db.externalBillDao()
                dao.find("yimu_mcp", match.targetRemoteId)?.let {
                    dao.update(it.copy(refundedAmount = (it.refundedAmount - match.refundAmount).coerceAtLeast(0.0)))
                }
            }
            check(db.refundMatchDao().update(match.copy(status = "undone", updatedAt = System.currentTimeMillis())) == 1)
            YiMuSyncBatch.mirrorChanged(match.targetRemoteId)
            YiMuSyncBatch.invalidate(match.localBillId)
        }

        internal suspend fun remoteGone(localBillId: Long, remoteId: String) {
            val db = Db.get()
            db.withTransaction {
                val binding = LedgerBinding.current() ?: LedgerBinding.blocked()
                val audit = db.mcpWriteAuditDao()
                audit.activeForRemote(remoteId).filter { it.boundTo(binding) && !requiresManualReview(it.writeLogId) }
                    .forEach { audit.closeAudit(it.id) }
                db.externalBillDao().delete("yimu_mcp", remoteId)
            }
            YiMuSyncBatch.invalidate(localBillId)
            YiMuSyncBatch.mirrorChanged(remoteId)
            ServerLog.i("YiMu remote absent localBillId=$localBillId link=cleared")
        }

        suspend fun list(page: Int = 1, pageSize: Int = 50): List<McpWriteAuditModel> {
            require(page > 0 && pageSize in 1..500)
            return Db.get().mcpWriteAuditDao().list(pageSize, Math.multiplyExact(page - 1, pageSize))
        }
    }

    suspend fun deleteRemoteBill(localBillId: Long, expectedWriteLogId: String? = null) = ledgerMutation.withLock {
        LedgerBinding.requireCurrent(client.binding)
        val link = linkedBill(localBillId, forUpdate = false)
        if (link == null || expectedWriteLogId != null && expectedWriteLogId != link.writeLogId) {
            throw McpException(McpException.Kind.AUDIT, "关联已变更，请重新核对")
        }
        try {
            client.deleteBill(link.remoteBillId, localBillId)
        } catch (e: McpException) {
            if (e.toolFailure != McpException.ToolFailure.NOT_FOUND) throw e
        }
        withContext(NonCancellable) { remoteGone(localBillId, link.remoteBillId) }
    }

    suspend fun undo(writeLogId: String) = undo(listOf(writeLogId))

    /** 传入原写入顺序。部分成功时保留已撤销标记，重试从尚未完成的步骤继续。 */
    suspend fun undo(writeLogIds: List<String>, expected: McpWriteAuditModel? = null) =
        client.undoWrites(writeLogIds, expected)
}
