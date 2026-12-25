package org.ezbook.server.db.model

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Index

@Entity(
    tableName = "mcp_write_audit",
    indices = [
        Index(value = ["writeLogId"]),
        Index(value = ["localBillId"]),
        Index(value = ["createdAt"]),
    ],
)
data class McpWriteAuditModel(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val writeLogId: String = "",
    val action: String = "",
    @ColumnInfo(defaultValue = "0") val localBillId: Long = 0,
    @ColumnInfo(defaultValue = "''") val remoteBillId: String = "",
    val summary: String = "",
    @ColumnInfo(defaultValue = "''") val beforeJson: String = "",
    @ColumnInfo(defaultValue = "''") val afterJson: String = "",
    @ColumnInfo(defaultValue = "0") val undone: Boolean = false,
    val createdAt: Long = 0,
)
