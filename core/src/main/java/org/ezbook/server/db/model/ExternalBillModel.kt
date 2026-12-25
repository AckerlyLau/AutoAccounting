package org.ezbook.server.db.model

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Index

@Entity(
    tableName = "external_bill",
    indices = [
        Index(value = ["source", "remoteId"], unique = true),
        Index(value = ["time"]),
        Index(value = ["reviewState"]),
        Index(value = ["fingerprint"]),
    ],
)
data class ExternalBillModel(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val source: String = "",
    val remoteId: String = "",
    val bookName: String = "",
    val type: String = "",
    val money: Double = 0.0,
    @ColumnInfo(defaultValue = "0.0") val refundedAmount: Double = 0.0,
    val category: String = "",
    val subCategory: String = "",
    val account: String = "",
    val toAccount: String = "",
    @ColumnInfo(defaultValue = "0.0") val fee: Double = 0.0,
    val remark: String = "",
    @ColumnInfo(defaultValue = "'[]'") val tagsJson: String = "[]",
    val time: Long = 0,
    val isExcluded: Boolean = false,
    val isReimburse: Boolean = false,
    @ColumnInfo(defaultValue = "'history'") val origin: String = "history",
    @ColumnInfo(defaultValue = "'none'") val reviewState: String = "none",
    @ColumnInfo(defaultValue = "''") val suggestedPatchJson: String = "",
    val fingerprint: String = "",
    val syncedAt: Long = 0,
)
