package org.ezbook.server.db.model

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Index

@Entity(
    tableName = "refund_match",
    indices = [
        Index(value = ["localBillId"]),
        Index(value = ["targetRemoteId"]),
        Index(value = ["status"]),
    ],
)
data class RefundMatchModel(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val localBillId: Long = 0,
    val targetRemoteId: String = "",
    val matchType: String = "",
    val confidence: Double = 0.0,
    val reason: String = "",
    val strategy: String = "",
    val status: String = "",
    val refundAmount: Double = 0.0,
    @ColumnInfo(defaultValue = "'[]'") val writeLogIdsJson: String = "[]",
    @ColumnInfo(defaultValue = "''") val errorMessage: String = "",
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
)
