package org.ezbook.server.db.dao

import androidx.room.*
import org.ezbook.server.db.model.RefundMatchModel

@Dao
interface RefundMatchDao {
    @Insert
    suspend fun insert(row: RefundMatchModel): Long

    @Update
    suspend fun update(row: RefundMatchModel): Int

    @Query("SELECT * FROM refund_match WHERE localBillId=:id ORDER BY id DESC")
    suspend fun byLocalBill(id: Long): List<RefundMatchModel>

    @Query("SELECT * FROM refund_match WHERE targetRemoteId=:remoteId ORDER BY id DESC")
    suspend fun byTarget(remoteId: String): List<RefundMatchModel>

    @Query("SELECT * FROM refund_match WHERE status=:status ORDER BY id DESC")
    suspend fun byStatus(status: String): List<RefundMatchModel>
}
