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

    @Query("""
        SELECT EXISTS(SELECT 1 FROM refund_match WHERE
            ((:localId>0 AND localBillId=:localId) OR (:remoteId!='' AND
               (targetRemoteId=:remoteId OR localBillId IN (
                   SELECT a.localBillId FROM mcp_write_audit a
                   WHERE a.undone=0 AND a.localBillId>0 AND a.remoteBillId=:remoteId
               ))))
            AND (status IN ('confirmed','applied') OR (status='failed' AND writeLogIdsJson!='[]')))
    """)
    suspend fun hasActiveLink(localId: Long, remoteId: String): Boolean

    @Query("""
        DELETE FROM refund_match WHERE status='suggested' AND writeLogIdsJson='[]'
          AND MAX(updatedAt, createdAt) < :cutoff
          AND NOT EXISTS (SELECT 1 FROM BillInfoModel b WHERE b.id=refund_match.localBillId)
    """)
    suspend fun deleteOrphanSuggestions(cutoff: Long): Int

    @Query("SELECT * FROM refund_match WHERE status=:status ORDER BY id DESC")
    suspend fun byStatus(status: String): List<RefundMatchModel>

    @Query("SELECT * FROM refund_match WHERE id=:id")
    suspend fun byId(id: Long): RefundMatchModel?

    @Query("SELECT * FROM refund_match ORDER BY updatedAt DESC, id DESC LIMIT :limit OFFSET :offset")
    suspend fun list(limit: Int = 100, offset: Int = 0): List<RefundMatchModel>

    @Query("SELECT * FROM refund_match WHERE writeLogIdsJson!='[]' ORDER BY id DESC")
    suspend fun withWrites(): List<RefundMatchModel>

    @Query("""
        UPDATE refund_match SET localBillId=:billId
        WHERE id=:matchId AND localBillId=0 AND status='suggested' AND targetRemoteId=:target AND refundAmount=:amount
    """)
    suspend fun attachSuggestion(matchId: Long, billId: Long, target: String, amount: Double): Int

    @Query("""
        SELECT EXISTS(SELECT 1 FROM refund_match WHERE targetRemoteId=:id AND
            (status='confirmed' OR (status='failed' AND writeLogIdsJson!='[]')))
    """)
    suspend fun hasUnfinishedRefund(id: String): Boolean

    @Query("""
        SELECT EXISTS(SELECT 1 FROM refund_match WHERE targetRemoteId=:id AND
            writeLogIdsJson!='[]' AND (updatedAt>=:since OR status IN ('failed','confirmed')))
    """)
    suspend fun preserveSnapshot(id: String, since: Long): Boolean

    @Query("SELECT * FROM refund_match WHERE targetRemoteId=:id AND status='applied' AND strategy='strategy_a_adjust_origin' AND matchType='partial'")
    suspend fun adjustments(id: String): List<RefundMatchModel>
}
