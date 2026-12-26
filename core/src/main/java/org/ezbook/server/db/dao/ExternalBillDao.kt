package org.ezbook.server.db.dao

import androidx.room.*
import org.ezbook.server.db.model.ExternalBillModel

internal const val OPEN_REVIEW = "reviewState IN ('pending','duplicate_suspected')"

@Dao
interface ExternalBillDao {
    @Insert
    suspend fun insert(row: ExternalBillModel): Long

    @Update
    suspend fun update(row: ExternalBillModel): Int

    @Query("SELECT * FROM external_bill WHERE source = :source AND remoteId = :remoteId")
    suspend fun find(source: String, remoteId: String): ExternalBillModel?

    @Query("SELECT * FROM external_bill WHERE source='yimu_mcp' AND remoteId IN (:ids)")
    suspend fun findRemote(ids: List<String>): List<ExternalBillModel>

    @Transaction
    suspend fun upsert(row: ExternalBillModel): Long {
        val old = find(row.source, row.remoteId) ?: return insert(row)
        update(row.copy(id = old.id))
        return old.id
    }

    @Query("SELECT * FROM external_bill WHERE time BETWEEN :start AND :end ORDER BY time DESC, id DESC")
    suspend fun range(start: Long, end: Long): List<ExternalBillModel>

    @Query("""
        SELECT * FROM external_bill WHERE source='yimu_mcp' AND time BETWEEN :start AND :end
        ORDER BY time DESC, id DESC
    """)
    suspend fun ledgerRange(start: Long, end: Long): List<ExternalBillModel>

    @Query("SELECT remoteId FROM external_bill WHERE source='yimu_mcp' AND remoteId IN (:ids)")
    suspend fun cachedIds(ids: List<String>): List<String>

    @Query("SELECT * FROM external_bill WHERE fingerprint=:fingerprint ORDER BY time DESC")
    suspend fun byFingerprint(fingerprint: String): List<ExternalBillModel>

    @Query("SELECT * FROM external_bill WHERE reviewState=:state ORDER BY time DESC")
    suspend fun review(state: String = "pending"): List<ExternalBillModel>

    @Query("SELECT * FROM external_bill ORDER BY time DESC, id DESC LIMIT :limit OFFSET :offset")
    suspend fun list(limit: Int = 100, offset: Int = 0): List<ExternalBillModel>

    @Query("SELECT COUNT(*) FROM external_bill")
    suspend fun count(): Int

    @Query("DELETE FROM external_bill WHERE source=:source AND remoteId=:remoteId")
    suspend fun delete(source: String, remoteId: String)

    @Query("""
        DELETE FROM external_bill WHERE time < :cutoffTime AND NOT ($OPEN_REVIEW)
          AND remoteId NOT IN ($REFUND_TARGETS)
          AND remoteId NOT IN (
              SELECT a.remoteBillId FROM mcp_write_audit a WHERE $ACTIVE_LINK
              AND (a.localBillId IN ($OUTSTANDING_BILLS)
                   OR a.localBillId IN (SELECT localBillId FROM refund_match WHERE $ACTIVE_REFUND))
          )
    """)
    suspend fun deleteExpired(cutoffTime: Long): Int

    @Query("SELECT * FROM external_bill WHERE id=:id")
    suspend fun byId(id: Long): ExternalBillModel?

    @Query("SELECT * FROM external_bill WHERE source='yimu_mcp' AND $OPEN_REVIEW ORDER BY time DESC, id DESC")
    suspend fun pending(): List<ExternalBillModel>

    @Query("""
        SELECT * FROM external_bill WHERE source='yimu_mcp'
          AND ($OPEN_REVIEW OR (reviewState IN ('applied','ignored') AND time>=:sinceMillis))
        ORDER BY time DESC, id DESC
    """)
    suspend fun bufferReviews(sinceMillis: Long): List<ExternalBillModel>
}
