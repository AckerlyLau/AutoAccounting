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

        /** 仅保留可信的撤销凭证。没有可用凭证时创建本地核对入口，禁止调远端撤销。 */
        internal suspend fun requireReview(localId: Long, action: String, trustedLogId: String? = null): String {
            val reviewId = trustedLogId ?: (LOCAL_REVIEW + java.util.UUID.randomUUID())
            try {
                Db.get().mcpWriteAuditDao().insert(McpWriteAuditModel(
                    writeLogId = reviewId, localBillId = localId, action = action,
                    createdAt = System.currentTimeMillis(),
                ))
            } catch (_: Exception) {
                throw McpException(McpException.Kind.AUDIT, "无法保存待核对凭证，请先核对一木账单")
            }
            return reviewId
        }

        suspend fun activeWrite(localBillId: Long) = Db.get().mcpWriteAuditDao().activeForBill(localBillId)
            .firstOrNull { it.remoteBillId.isNotBlank() && it.writeLogId.isNotBlank() && it.action != "delete_bill" }

        /** 只允许单一目标。退款收入、被冲减的原单、半完成写入和批量回执都不能按单笔处理。 */
        internal suspend fun linkedBill(id: Long, forUpdate: Boolean): McpWriteAuditModel? {
            val db = Db.get()
            val rows = db.mcpWriteAuditDao().activeForBill(id)
            val latest = rows.firstOrNull() ?: return null
            val remote = latest.remoteBillId
            if (remote.isBlank() || rows.any { it.remoteBillId != remote || it.writeLogId.isBlank() ||
                    it.action == "add_bills" || it.action == "delete_bill" || forUpdate && it.action == "add_transfer" }
            ) return null
            if (db.refundMatchDao().hasActiveLink(id, remote)) return null
            return latest
        }

        /** 本地确认人工处理过的整条关联，不向远端发撤销。已关闭的旧凭证不能影响后来重新写入的账单。 */
        suspend fun dismiss(writeLogId: String) = ledgerMutation.withLock {
            require(writeLogId.isNotBlank())
            val db = Db.get()
            val audit = db.mcpWriteAuditDao()
            val localId = YiMuWrites.guardedWrite(0L) {
                db.withTransaction {
                    val row = requireNotNull(audit.find(writeLogId)) { "未找到写入记录" }
                    val refunds = db.refundMatchDao()
                    val matches = if (row.localBillId > 0) refunds.byLocalBill(row.localBillId) else refunds.withWrites()
                    val related = matches.filter { it.status != "undone" && writeLogId in it.auditIds() }
                    if (row.undone && related.isEmpty()) return@withTransaction null
                    if (row.localBillId > 0) audit.dismissForBill(row.localBillId) else audit.markUndone(writeLogId)
                    for (refund in related) {
                        refund.auditIds().forEach { audit.markUndone(it) }
                        finishRefund(refund)
                    }
                    row.localBillId
                }
            }
            if (localId != null) {
                YiMuSyncBatch.invalidate(localId)
                ServerLog.i("YiMu audit dismissed localBillId=$localId")
            }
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
            db.refundMatchDao().update(match.copy(status = "undone", updatedAt = System.currentTimeMillis()))
        }

        internal suspend fun remoteGone(localBillId: Long, remoteId: String) {
            val db = Db.get()
            db.withTransaction {
                db.mcpWriteAuditDao().dismissForBill(localBillId)
                db.mcpWriteAuditDao().dismissForRemote(remoteId)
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
        val link = linkedBill(localBillId, forUpdate = false)
        if (link == null || expectedWriteLogId != null && expectedWriteLogId != link.writeLogId) {
            throw McpException(McpException.Kind.AUDIT, "关联已变更，请重新核对")
        }
        withContext(NonCancellable) {
            try {
                client.deleteBill(link.remoteBillId, localBillId)
            } catch (e: McpException) {
                if (e.toolFailure != McpException.ToolFailure.NOT_FOUND) throw e
            }
            remoteGone(localBillId, link.remoteBillId)
        }
    }

    suspend fun undo(writeLogId: String) = undo(listOf(writeLogId))

    /** 传入原写入顺序。部分成功时保留已撤销标记，重试从尚未完成的步骤继续。 */
    suspend fun undo(writeLogIds: List<String>) {
        val dao = Db.get().mcpWriteAuditDao()
        require(writeLogIds.all { it.isNotBlank() && dao.find(it) != null }) { "未找到可撤销的写入记录" }
        client.undoWrites(writeLogIds)
    }
}
