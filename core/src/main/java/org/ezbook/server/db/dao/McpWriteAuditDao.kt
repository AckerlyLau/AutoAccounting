package org.ezbook.server.db.dao

import androidx.room.*
import org.ezbook.server.db.model.McpWriteAuditModel

@Dao
interface McpWriteAuditDao {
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

    @Query("UPDATE mcp_write_audit SET undone=1 WHERE writeLogId=:writeLogId AND writeLogId!=''")
    suspend fun markUndone(writeLogId: String): Int

    @Query("SELECT EXISTS(SELECT 1 FROM mcp_write_audit WHERE remoteBillId=:id AND undone=0 AND action IN ('add_bill','add_bills','add_transfer'))")
    suspend fun wasAdded(id: String): Boolean
}
