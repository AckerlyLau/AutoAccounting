package org.ezbook.server.db.dao

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.Query
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.McpWriteAuditModel

data class BillContext(
    val remoteBillId: String,
    @Embedded val local: BillInfoModel,
)

data class LedgerLink(val localBillId: Long, val remoteBillId: String)

// 旧表仅作本地与远端的关联表。退款给原消费打标或冲减，不代表两者是同一笔。
internal const val ACTIVE_LINK = """
    a.undone=0 AND a.localBillId>0 AND TRIM(a.remoteBillId)!='' AND a.action!='delete_bill'
    AND NOT EXISTS (SELECT 1 FROM refund_match r WHERE r.localBillId=a.localBillId
        AND r.targetRemoteId=a.remoteBillId AND r.status NOT IN ('undone','isolated'))
"""

@Dao
interface McpWriteAuditDao {
    @Insert
    suspend fun insert(row: McpWriteAuditModel): Long

    // 识别缓存过期后，一木写入仍有归属。
    @Query("""
        SELECT DISTINCT a.localBillId, a.remoteBillId FROM mcp_write_audit a
        WHERE $ACTIVE_LINK AND (a.localBillId IN (:localIds) OR a.remoteBillId IN (:remoteIds))
    """)
    suspend fun ledgerLinks(localIds: List<Long>, remoteIds: List<String>): List<LedgerLink>

    @Query("""
        SELECT a.remoteBillId, b.* FROM mcp_write_audit a
        JOIN BillInfoModel b ON b.id=a.localBillId AND b.groupId=-1
        WHERE $ACTIVE_LINK AND a.remoteBillId IN (:ids)
        GROUP BY a.localBillId, a.remoteBillId ORDER BY MAX(a.id) DESC
    """)
    suspend fun contexts(ids: List<String>): List<BillContext>

    @Query("SELECT EXISTS(SELECT 1 FROM mcp_write_audit a WHERE a.remoteBillId=:id AND $ACTIVE_LINK)")
    suspend fun wasAdded(id: String): Boolean

    @Query("SELECT * FROM mcp_write_audit a WHERE $ACTIVE_LINK ORDER BY createdAt DESC, id DESC LIMIT :limit OFFSET :offset")
    suspend fun list(limit: Int = 50, offset: Int = 0): List<McpWriteAuditModel>

    suspend fun byLocalBill(localBillId: Long): List<McpWriteAuditModel> = activeForBill(localBillId)

    @Query("SELECT * FROM mcp_write_audit a WHERE a.localBillId=:id AND $ACTIVE_LINK ORDER BY id DESC")
    suspend fun activeForBill(id: Long): List<McpWriteAuditModel>

    @Query("SELECT * FROM mcp_write_audit a WHERE a.remoteBillId=:remoteId AND $ACTIVE_LINK ORDER BY id DESC")
    suspend fun activeForRemote(remoteId: String): List<McpWriteAuditModel>

    @Query("DELETE FROM mcp_write_audit WHERE localBillId=:localBillId AND :localBillId>0")
    suspend fun deleteForBill(localBillId: Long): Int

    @Query("DELETE FROM mcp_write_audit WHERE remoteBillId=:remoteId AND TRIM(:remoteId)!=''")
    suspend fun deleteForRemote(remoteId: String): Int
}
