package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpJsonRpc
import java.util.UUID

/**
 * 所有业务 POST 共用一道持久化屏障。初始化和本地版本检查完成后才登记，绝不持事务等网络。
 * 进程退出或提交失败时，核对行及退款步骤仍同时存在。多目标写入逐个保护，使用同一核对号。
 */
internal class WriteIntent(
    private val binding: String,
    private val action: String,
    private val localId: Long,
    private val targets: Set<String>,
    private val refundId: Long = 0,
    private val undoId: String? = null,
) {
    private val journalId = "local-review:" + UUID.randomUUID()
    private val db = Db.get()
    private val audit = db.mcpWriteAuditDao()
    private val summary = "$binding|" + undoId.orEmpty()
    private var rows = emptyList<Long>()

    suspend fun reserve() {
        rows = transaction {
            LedgerBinding.ensure(binding)
            val pending = audit.unresolved()
            if (pending.any {
                (localId > 0 && it.localBillId == localId) || it.boundTo(binding) && (
                    it.remoteBillId in targets || undoId != null && it.summary == summary ||
                    localId == 0L && targets.isEmpty() && it.localBillId == 0L && it.action == action)
            }) blocked()
            if (localId > 0) {
                val active = audit.activeForBill(localId)
                if (active.any { !it.boundTo(binding) }) LedgerBinding.blocked()
                if (active.isNotEmpty() && refundId == 0L && action.startsWith("add_")) blocked()
            }
            amendRefund(journalId)
            targets.ifEmpty { setOf("") }.map { target ->
                audit.insert(McpWriteAuditModel(writeLogId = journalId, localBillId = localId,
                    action = action, remoteBillId = target, createdAt = System.currentTimeMillis(), summary = summary))
            }
        }
    }

    /** 只允许经确定的拒绝或未发送证明释放，取消、协议损坏、矛盾回执均保留。 */
    suspend fun onFailure(error: McpException) {
        if (rows.isNotEmpty() && !error.uncertainWrite) finish(null) {}
    }

    suspend fun finish(logId: String?, commit: suspend () -> Unit) = withContext(NonCancellable) {
        transaction {
            LedgerBinding.requireCurrent(binding)
            check(rows.isNotEmpty() && Db.get() === db)
            // 同一绑定下撤销号必须能唯一标识一次写入。服务端重装后复用编号时只能人工核对。
            if (logId != null && audit.forWrite(logId).any { it.boundTo(binding) }) blocked()
            for (id in rows) check(audit.deleteIntent(id) == 1)
            amendRefund(logId)
            commit()
        }
    }

    private suspend fun amendRefund(id: String?) {
        if (refundId == 0L) return
        val dao = db.refundMatchDao()
        val row = checkNotNull(dao.byId(refundId))
        val ids = (row.auditIds() - journalId) + listOfNotNull(id)
        check(dao.update(row.copy(status = "confirmed", writeLogIdsJson = McpJsonRpc.gson.toJson(ids),
            updatedAt = System.currentTimeMillis())) == 1)
    }

    private fun blocked(): Nothing = throw McpException(McpException.Kind.AUDIT,
        "已有未核对的一木写入，请先查看写入与撤销记录")

    private suspend fun <T> transaction(block: suspend () -> T): T = try {
        db.withTransaction { block() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: McpException) {
        throw e
    } catch (_: Exception) {
        throw McpException(McpException.Kind.AUDIT, "一木写入记录保存失败，请核对后再操作")
    }
}
