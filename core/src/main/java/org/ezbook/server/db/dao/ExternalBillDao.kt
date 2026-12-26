package org.ezbook.server.db.dao

import androidx.room.*
import org.ezbook.server.db.model.ExternalBillModel

@Dao
interface ExternalBillDao {
    @Query("SELECT EXISTS(SELECT 1 FROM external_bill WHERE source='yimu_mcp')")
    suspend fun hasMcp(): Boolean

    @Query("DELETE FROM external_bill WHERE source='yimu_mcp'")
    suspend fun clearMcp(): Int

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

    // 先按整个缓存确定同一编号的权威来源，再限制查询窗口。MCP 改月后不能复活原月的导入副本。
    @Query("""
        SELECT e.* FROM external_bill e WHERE e.time BETWEEN :start AND :end
          AND (e.source='yimu_mcp' OR e.remoteId='' OR NOT EXISTS (
              SELECT 1 FROM external_bill m WHERE m.source='yimu_mcp' AND m.remoteId=e.remoteId
          ))
        ORDER BY e.time DESC, e.id DESC
    """)
    suspend fun ledgerRange(start: Long, end: Long): List<ExternalBillModel>

    @Query("SELECT DISTINCT remoteId FROM external_bill WHERE remoteId IN (:ids)")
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
        DELETE FROM external_bill WHERE time < :cutoffTime
          AND reviewState NOT IN ('pending','duplicate_suspected')
          AND remoteId NOT IN (
              SELECT a.remoteBillId FROM mcp_write_audit a WHERE a.undone=0 AND a.remoteBillId!=''
                AND (a.writeLogId LIKE 'local-review:%' OR NOT COALESCE($ACTIVE_BINDING, 0))
          )
          AND remoteId NOT IN (SELECT targetRemoteId FROM refund_match WHERE (status IN ('confirmed','applied','isolated') OR (status='failed' AND writeLogIdsJson!='[]')))
          AND remoteId NOT IN (
              SELECT remoteBillId FROM mcp_write_audit WHERE undone=0 AND localBillId>0
              AND localBillId IN (SELECT localBillId FROM refund_match WHERE (status IN ('confirmed','applied','isolated') OR (status='failed' AND writeLogIdsJson!='[]')))
          )
    """)
    suspend fun deleteExpired(cutoffTime: Long): Int

    @Query("SELECT * FROM external_bill WHERE id=:id")
    suspend fun byId(id: Long): ExternalBillModel?

    @Query("SELECT * FROM external_bill WHERE source='yimu_mcp' AND reviewState IN ('pending','duplicate_suspected') ORDER BY time DESC, id DESC")
    suspend fun pending(): List<ExternalBillModel>
}
