package org.ezbook.server.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import org.ezbook.server.db.model.RuleChangeAuditModel

@Dao
interface RuleChangeAuditDao {
    @Insert
    suspend fun insert(row: RuleChangeAuditModel): Long

    @Query("SELECT * FROM rule_change_audit WHERE id = :id")
    suspend fun get(id: Long): RuleChangeAuditModel?

    @Query("SELECT * FROM rule_change_audit ORDER BY appliedAt DESC, id DESC LIMIT :limit OFFSET :offset")
    suspend fun list(limit: Int = 50, offset: Int = 0): List<RuleChangeAuditModel>

    @Query("UPDATE rule_change_audit SET undone = 1 WHERE id = :id AND undone = 0")
    suspend fun markUndone(id: Long): Int
}
