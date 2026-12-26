package org.ezbook.server.db.dao

import androidx.room.*
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.db.model.BillInfoModel

data class BillContext(
    val remoteBillId: String,
    val writeLogId: String,
    @Embedded val local: BillInfoModel,
)

data class LedgerLink(val localBillId: Long, val remoteBillId: String)

// 未迁移的库仍能只读旧记录。一旦出现显式绑定，所有按远端 ID 的匹配必须属于该连接。
internal const val ACTIVE_BINDING = """
    (NOT EXISTS (SELECT 1 FROM SettingModel WHERE `key`='yimu_active_binding')
     OR substr(a.summary,1,22)=(SELECT value||'|' FROM SettingModel WHERE `key`='yimu_active_binding'))
"""
internal const val CONFIRMED_RECEIPT = """
    a.undone=0 AND a.action!='delete_bill' AND TRIM(a.remoteBillId)!=''
    AND TRIM(a.writeLogId)!='' AND TRIM(a.writeLogId) NOT LIKE 'local-review:%' AND $ACTIVE_BINDING
"""

@Dao
interface McpWriteAuditDao {
    @Query("UPDATE mcp_write_audit SET summary='isolated:'||summary WHERE undone=0 AND substr(summary,1,5)='bind:'")
    suspend fun isolateActive(): Int

    @Query("SELECT * FROM mcp_write_audit WHERE undone=0 AND remoteBillId=:remoteId AND remoteBillId!=''")
    suspend fun activeForRemote(remoteId: String): List<McpWriteAuditModel>

    @Query("DELETE FROM mcp_write_audit WHERE id=:id AND writeLogId LIKE 'local-review:%' AND undone=0")
    suspend fun deleteIntent(id: Long): Int

    @Query("UPDATE mcp_write_audit SET undone=1 WHERE id=:id AND undone=0")
    suspend fun closeAudit(id: Long): Int

    @Query("SELECT * FROM mcp_write_audit WHERE undone=0 AND writeLogId LIKE 'local-review:%' ORDER BY id DESC")
    suspend fun unresolved(): List<McpWriteAuditModel>

    @Query("SELECT EXISTS(SELECT 1 FROM mcp_write_audit)")
    suspend fun hasAny(): Boolean

    // 对账不能依赖 BillInfoModel 仍存在。识别缓存到期后，已确认的一木写入仍有归属。
    // 空目标只保留待核对的新增，退款在原账单上的标记和冲减不构成同笔关联。
    @Query("""
        SELECT DISTINCT a.localBillId, a.remoteBillId FROM mcp_write_audit a
        WHERE a.undone=0 AND a.localBillId>0 AND a.action!='delete_bill'
          AND (a.localBillId IN (:localIds) OR a.remoteBillId IN (:remoteIds))
          AND $ACTIVE_BINDING
          AND ((a.remoteBillId!='' AND a.writeLogId NOT LIKE 'local-review:%')
               OR (a.remoteBillId='' AND a.action IN ('add_bill','add_bills','add_transfer')))
          AND NOT EXISTS (SELECT 1 FROM refund_match r WHERE r.localBillId=a.localBillId
              AND r.targetRemoteId=a.remoteBillId AND r.targetRemoteId!='' AND r.status NOT IN ('undone','isolated'))
    """)
    suspend fun ledgerLinks(localIds: List<Long>, remoteIds: List<String>): List<LedgerLink>

    // 只取当前窗口仍有识别上下文的关联。退款给原消费打标不代表两者是同一笔。
    @Query("""
        WITH bound AS (
            SELECT a.id, a.localBillId, a.remoteBillId, a.writeLogId, a.action
            FROM mcp_write_audit a WHERE a.undone=0 AND a.writeLogId NOT LIKE 'local-review:%'
                AND a.remoteBillId IN (:ids) AND $ACTIVE_BINDING
        )
        SELECT a.remoteBillId, a.writeLogId, b.* FROM bound a
        JOIN BillInfoModel b ON b.id=a.localBillId AND b.groupId=-1
        WHERE a.localBillId>0
          AND a.action!='delete_bill'
          AND NOT EXISTS (
              SELECT 1 FROM refund_match r WHERE r.localBillId=b.id
                AND r.targetRemoteId=a.remoteBillId AND r.status NOT IN ('undone','isolated')
          )
          AND a.id=(SELECT MAX(x.id) FROM bound x
              WHERE x.localBillId=b.id AND x.remoteBillId=a.remoteBillId)
        ORDER BY a.id DESC
    """)
    suspend fun contexts(ids: List<String>): List<BillContext>

    @Insert
    suspend fun insert(row: McpWriteAuditModel): Long

    @Query("SELECT * FROM mcp_write_audit ORDER BY createdAt DESC, id DESC LIMIT :limit OFFSET :offset")
    suspend fun list(limit: Int = 50, offset: Int = 0): List<McpWriteAuditModel>

    @Query("SELECT * FROM mcp_write_audit WHERE writeLogId=:writeLogId ORDER BY id DESC LIMIT 1")
    suspend fun find(writeLogId: String): McpWriteAuditModel?

    @Query("SELECT * FROM mcp_write_audit WHERE writeLogId=:id")
    suspend fun forWrite(id: String): List<McpWriteAuditModel>

    @Query("SELECT * FROM mcp_write_audit WHERE localBillId=:localBillId ORDER BY id DESC")
    suspend fun byLocalBill(localBillId: Long): List<McpWriteAuditModel>

    @Query("""
        SELECT EXISTS(SELECT 1 FROM mcp_write_audit WHERE localBillId=:id
            AND action IN ('add_bill','add_bills','add_transfer') AND remoteBillId='' AND undone=0)
    """)
    suspend fun hasUnconfirmedAdd(id: Long): Boolean

    @Query("SELECT * FROM mcp_write_audit WHERE localBillId=:id AND :id>0 AND undone=0 ORDER BY id DESC")
    suspend fun activeForBill(id: Long): List<McpWriteAuditModel>

    @Query("UPDATE mcp_write_audit SET undone=1 WHERE localBillId=:id AND :id>0 AND undone=0")
    suspend fun dismissForBill(id: Long): Int

    @Query("UPDATE mcp_write_audit SET undone=1 WHERE remoteBillId=:remoteId AND :remoteId!='' AND undone=0")
    suspend fun dismissForRemote(remoteId: String): Int

    @Query("UPDATE mcp_write_audit SET undone=1 WHERE writeLogId=:writeLogId AND writeLogId!=''")
    suspend fun markUndone(writeLogId: String): Int

    @Query("SELECT EXISTS(SELECT 1 FROM mcp_write_audit a WHERE remoteBillId=:id AND undone=0 AND writeLogId NOT LIKE 'local-review:%' AND $ACTIVE_BINDING AND action IN ('add_bill','add_bills','add_transfer'))")
    suspend fun wasAdded(id: String): Boolean
}
