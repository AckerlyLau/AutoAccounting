package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import kotlinx.coroutines.sync.withLock
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.LedgerSyncStateModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.ledger.mcp.McpException

/**
 * 只绑定空库。旧库无来源证明时必须明确确认，确认也不会把旧凭证认领为新账户。
 * 切换顺序固定为业务锁、发包锁、短事务。网络探测发生在取得任何锁之前。
 */
internal object LedgerBinding {
    const val KEY = "yimu_active_binding"

    suspend fun current() = Db.get().settingDao().query(KEY)?.value

    fun blocked(): Nothing = throw McpException(McpException.Kind.AUDIT,
        "一木连接或账单关联已变更，请先在设置中确认连接并核对历史记录")

    suspend fun requireCurrent(binding: String) {
        if (current() != binding) blocked()
    }

    suspend fun ensure(binding: String) {
        val db = Db.get()
        db.withTransaction {
            val active = current()
            if (active == binding) return@withTransaction
            val state = db.ledgerSyncStateDao().get()
            if (active != null || db.mcpWriteAuditDao().hasAny() || db.externalBillDao().hasMcp() ||
                db.refundMatchDao().hasAny() || state != null &&
                (state.lastBillSyncTime > 0 || state.lastCatalogSyncTime > 0 || state.capabilitiesJson != "{}")) blocked()
            // 旧版手选退款可能完全没有审计、镜像和建议行，首次绑定也必须隔离。
            db.refundMatchDao().isolateSelections(System.currentTimeMillis())
            db.settingDao().set(KEY, binding)
        }
    }

    suspend fun confirm(client: YiMuMcpClient) = ledgerMutation.withLock {
        YiMuWrites.guardedWrite(0) {
            val db = Db.get()
            db.withTransaction {
                if (current() != client.binding) {
                    db.mcpWriteAuditDao().isolateActive()
                    db.refundMatchDao().isolateSelections(System.currentTimeMillis())
                    db.refundMatchDao().isolateAll()
                    db.externalBillDao().clearMcp()
                    db.ledgerSyncStateDao().upsert(LedgerSyncStateModel())
                    db.settingDao().set(KEY, client.binding)
                    YiMuSyncBatch.invalidateAll()
                    YiMuSelfWrites.reset()
                }
                client.cacheCapabilities()
            }
        }
    }
}

internal fun McpWriteAuditModel.boundTo(binding: String) = summary.startsWith("$binding|")
