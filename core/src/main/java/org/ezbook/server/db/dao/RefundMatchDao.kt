package org.ezbook.server.db.dao

import androidx.room.*
import org.ezbook.server.db.model.RefundMatchModel

@Dao
interface RefundMatchDao {
    /**
     * 换绑时与 isolateAll 同事务调用。旧版手选可能只给退款单留了原单编号，
     * 也覆盖之后可能被重新编辑的已同步退款。已有记录由 isolateAll 隔离，
     * 不能把已撤销的历史当作本次选择。
     */
    @Query("""
        INSERT INTO refund_match (
            localBillId, targetRemoteId, matchType, confidence, reason, strategy, status,
            refundAmount, writeLogIdsJson, errorMessage, createdAt, updatedAt
        )
        SELECT b.id, b.extendData, '', 0, '', '', 'isolated', b.money, '[]', '', :now, :now
        FROM BillInfoModel b
        WHERE b.type='IncomeRefund' AND TRIM(b.extendData, char(9,10,11,12,13,32))!=''
          AND NOT EXISTS (
              SELECT 1 FROM refund_match r WHERE r.localBillId=b.id
                  AND r.targetRemoteId=b.extendData AND r.status!='undone'
          )
    """)
    suspend fun isolateSelections(now: Long)

    @Query("UPDATE refund_match SET status='isolated' WHERE status NOT IN ('undone','isolated')")
    suspend fun isolateAll(): Int

    @Query("SELECT EXISTS(SELECT 1 FROM refund_match)")
    suspend fun hasAny(): Boolean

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
                   WHERE a.undone=0 AND a.localBillId>0 AND a.remoteBillId=:remoteId AND $ACTIVE_BINDING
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
            status!='isolated' AND writeLogIdsJson!='[]' AND (updatedAt>=:since OR status IN ('failed','confirmed')))
    """)
    suspend fun preserveSnapshot(id: String, since: Long): Boolean

    @Query("SELECT * FROM refund_match WHERE targetRemoteId=:id AND status='applied' AND strategy='strategy_a_adjust_origin' AND matchType='partial'")
    suspend fun adjustments(id: String): List<RefundMatchModel>
}
