package org.ezbook.server.db.dao

import androidx.room.*
import org.ezbook.server.db.model.RefundMatchModel

// 已确认或已执行的退款、旧版有部分写入的失败退款仍需保存两端记录。
internal const val ACTIVE_REFUND = """
    (status IN ('confirmed','applied') OR (status='failed' AND writeLogIdsJson!='[]'))
"""

// 草稿已选中原单时也要保留原消费，直到用户提交或丢弃草稿。
internal const val REFUND_TARGETS = """
    SELECT targetRemoteId FROM refund_match WHERE $ACTIVE_REFUND
        OR (status IN ('suggested','failed') AND localBillId IN ($OUTSTANDING_BILLS))
"""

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
                   WHERE a.remoteBillId=:remoteId AND $ACTIVE_LINK
               ))))
            AND $ACTIVE_REFUND)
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
            $ACTIVE_REFUND AND (updatedAt>=:since OR status IN ('failed','confirmed')))
    """)
    suspend fun preserveSnapshot(id: String, since: Long): Boolean

    @Query("SELECT * FROM refund_match WHERE targetRemoteId=:id AND status='applied' AND strategy='strategy_a_adjust_origin' AND matchType='partial'")
    suspend fun adjustments(id: String): List<RefundMatchModel>
}
