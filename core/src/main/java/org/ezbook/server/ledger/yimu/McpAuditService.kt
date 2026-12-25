package org.ezbook.server.ledger.yimu

import org.ezbook.server.db.Db
import org.ezbook.server.db.model.McpWriteAuditModel

class McpAuditService(private val client: YiMuMcpClient) {
    companion object {
        suspend fun list(page: Int = 1, pageSize: Int = 50): List<McpWriteAuditModel> {
            require(page > 0 && pageSize in 1..500)
            return Db.get().mcpWriteAuditDao().list(pageSize, Math.multiplyExact(page - 1, pageSize))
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
