package org.ezbook.server.db.model

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "rule_change_audit", indices = [Index("appliedAt")])
data class RuleChangeAuditModel(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val summary: String,
    val operationsJson: String,
    val beforeJson: String,
    val afterJson: String,
    val appliedAt: Long = System.currentTimeMillis(),
    val undone: Boolean = false,
)
