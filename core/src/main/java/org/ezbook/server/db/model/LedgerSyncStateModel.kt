package org.ezbook.server.db.model

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(
    tableName = "ledger_sync_state",
)
data class LedgerSyncStateModel(
    @PrimaryKey val ledgerKey: String = "yimu_mcp",
    @ColumnInfo(defaultValue = "0") val lastBillSyncTime: Long = 0,
    @ColumnInfo(defaultValue = "0") val lastCatalogSyncTime: Long = 0,
    @ColumnInfo(defaultValue = "'{}'") val capabilitiesJson: String = "{}",
    @ColumnInfo(defaultValue = "''") val lastError: String = "",
    @ColumnInfo(defaultValue = "0") val updatedAt: Long = 0,
)
