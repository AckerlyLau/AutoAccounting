/*
 * Copyright (C) 2024 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package org.ezbook.server.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel

/** 只读统计投影，不载入整行的识别上下文。 */
data class AmountRow(
    val time: Long, val type: BillType, val money: Double, val currency: String,
    val flag: Int, val cateName: String, val shopName: String, val shopItem: String,
)

// 每笔原始识别单都可能有独立的远端关联，组内任一记录待处理时保护全组。
internal const val OUTSTANDING_BILLS = """
    SELECT id FROM BillInfoModel WHERE (CASE WHEN groupId=-1 THEN id ELSE groupId END) IN (
        SELECT CASE WHEN groupId=-1 THEN id ELSE groupId END FROM BillInfoModel
        WHERE state!='Synced' OR syncError!=''
    )
"""

@Dao
interface BillInfoDao {
    @Insert
    suspend fun insert(billInfo: BillInfoModel): Long

    @Query("SELECT * FROM BillInfoModel WHERE money = :money AND time >= :startTime AND time <= :endTime AND groupId = -1 AND type=:type ORDER BY time ASC")
    suspend fun query(
        money: Double,
        startTime: Long,
        endTime: Long,
        type: BillType
    ): List<BillInfoModel>

    @Query("SELECT * FROM BillInfoModel WHERE money = :money AND time >= :startTime AND time <= :endTime AND groupId = -1 ORDER BY time ASC")
    suspend fun queryNoType(
        money: Double,
        startTime: Long,
        endTime: Long,
    ): List<BillInfoModel>

    @Query("SELECT * FROM BillInfoModel WHERE id = :id")
    suspend fun queryId(id: Long): BillInfoModel?

    @Update
    suspend fun update(billInfo: BillInfoModel): Int

    /**
     * 本地记账也会标为 Synced。只有父单已关联远端，才可把整组当作识别缓存清理。
     * 任一成员未过期、未提交、失败、待复核或涉退款时整组保留。
     */
    @Query("""
        DELETE FROM BillInfoModel WHERE (CASE WHEN groupId=-1 THEN id ELSE groupId END) IN (
            SELECT id FROM BillInfoModel WHERE groupId=-1
            AND id IN (SELECT a.localBillId FROM mcp_write_audit a WHERE $ACTIVE_LINK)
            AND id NOT IN (
                SELECT CASE WHEN groupId=-1 THEN id ELSE groupId END FROM BillInfoModel
                WHERE state!='Synced' OR syncError!='' OR time>=:cutoffTime
                   OR id IN (SELECT localBillId FROM refund_match WHERE $ACTIVE_REFUND)
                   OR id IN (
                       SELECT CAST(json_extract(suggestedPatchJson, '$.localBillId') AS INTEGER)
                       FROM external_bill WHERE $OPEN_REVIEW AND json_valid(suggestedPatchJson)
                   )
                   OR id IN (
                       SELECT a.localBillId FROM mcp_write_audit a WHERE $ACTIVE_LINK AND (
                           a.remoteBillId IN ($REFUND_TARGETS)
                           OR a.remoteBillId IN (SELECT remoteId FROM external_bill WHERE $OPEN_REVIEW)
                       )
                   )
            )
        )
    """)
    suspend fun deleteOldSynced(cutoffTime: Long): Int

    @Query("DELETE FROM BillInfoModel")
    suspend fun clear()

    @Query("""
        SELECT * FROM BillInfoModel WHERE groupId=-1 AND state IN ('Edited','Wait2Edit')
        ORDER BY time DESC, id DESC
    """)
    suspend fun loadUncommitted(): List<BillInfoModel>

    @Query("""
        SELECT * FROM BillInfoModel WHERE groupId=-1
          AND (state!='Synced' OR syncError!='' OR time>=:sinceMillis) ORDER BY time DESC, id DESC
    """)
    suspend fun loadBuffer(sinceMillis: Long): List<BillInfoModel>

    @Query("UPDATE BillInfoModel SET syncError=:error WHERE id=:id")
    suspend fun updateSyncError(id: Long, error: String)

    @Query("SELECT * FROM BillInfoModel WHERE state = 'Wait2Edit' and groupId = -1")
    suspend fun loadWaitEdit(): List<BillInfoModel>

    @Query("""
        SELECT * FROM BillInfoModel WHERE groupId=-1 AND state IN ('Synced','Edited','Wait2Edit')
        AND time>=:start AND time<:end ORDER BY time ASC, id ASC
    """)
    suspend fun exportDaySnapshot(start: Long, end: Long): List<BillInfoModel>

    /** Read-only export query. It deliberately does not touch sync state. */
    @Query("SELECT * FROM BillInfoModel WHERE groupId = -1 AND state = :state AND time >= :startTime AND time < :endTime ORDER BY time ASC, id ASC")
    suspend fun exportByStateAndTimeRange(
        state: BillState,
        startTime: Long,
        endTime: Long
    ): List<BillInfoModel>

    @Query("DELETE FROM BillInfoModel WHERE groupId = :groupId")
    suspend fun deleteGroup(groupId: Long)

    @Query("DELETE FROM BillInfoModel WHERE groupId != -1 AND groupId NOT IN (SELECT id FROM BillInfoModel)")
    suspend fun deleteNoGroup()

    @Query("""
        UPDATE BillInfoModel SET groupId=-1,
        state=CASE WHEN EXISTS (
            SELECT 1 FROM mcp_write_audit a WHERE a.localBillId=:id AND $ACTIVE_LINK
        ) THEN 'Synced' ELSE 'Wait2Edit' END
        WHERE id=:id AND groupId!=-1
    """)
    suspend fun unGroup(id: Long)

    @Query("DELETE FROM BillInfoModel WHERE id =:id")
    suspend fun deleteId(id: Long): Int

    @Query("SELECT * FROM BillInfoModel WHERE groupId=-1 AND state!='Synced' AND time >= :start AND time < :end ORDER BY time DESC, id DESC")
    suspend fun pendingBetween(start: Long, end: Long): List<BillInfoModel>

    @Query("SELECT * FROM BillInfoModel WHERE state = 'Edited' and groupId = -1")
    suspend fun queryNoSync(): List<BillInfoModel>

    @Query("""
        UPDATE BillInfoModel SET state=:status,
            syncError=CASE WHEN :status='Synced' THEN '' ELSE syncError END
        WHERE id = :id
           OR (:status = 'Synced' AND groupId = :id AND :id > 0
               AND EXISTS (SELECT 1 FROM BillInfoModel WHERE id = :id AND groupId = -1))
    """)
    suspend fun updateStatus(id: Long, status: BillState)

    @Query("SELECT * FROM BillInfoModel WHERE groupId = :groupId")
    suspend fun queryGroup(groupId: Long): List<BillInfoModel>

    @Query("""
        SELECT * FROM BillInfoModel WHERE groupId=-1 AND time>=:startTime AND id>:afterId AND id<=:throughId
        ORDER BY id ASC LIMIT :limit
    """)
    suspend fun recentForRemap(startTime: Long, afterId: Long, throughId: Long, limit: Int): List<BillInfoModel>

    @Query("SELECT MAX(id) FROM BillInfoModel WHERE groupId=-1 AND time>=:startTime")
    suspend fun lastForRemap(startTime: Long): Long?

    @Query("""
        UPDATE BillInfoModel SET accountNameFrom=:mappedFrom, accountNameTo=:mappedTo
        WHERE id=:id AND groupId=-1 AND type=:type AND accountNameFrom=:oldFrom AND accountNameTo=:oldTo
          AND rawAccountNameFrom=:rawFrom AND rawAccountNameTo=:rawTo
    """)
    suspend fun remapIfCurrent(
        id: Long, type: BillType, oldFrom: String, oldTo: String, rawFrom: String, rawTo: String,
        mappedFrom: String, mappedTo: String,
    ): Int


    @Query("SELECT * FROM BillInfoModel WHERE groupId = -1 AND time >= :startTime AND time <= :endTime ORDER BY time DESC")
    suspend fun getBillsByTimeRange(startTime: Long, endTime: Long): List<BillInfoModel>

    @Query("""
        SELECT time,type,money,currency,flag,cateName,shopName,shopItem FROM BillInfoModel
        WHERE groupId=-1 AND time BETWEEN :start AND :end ORDER BY time DESC,id DESC
    """)
    suspend fun amountRows(start: Long, end: Long): List<AmountRow>
}
