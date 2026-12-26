package org.ezbook.server.db.dao

import androidx.room.*
import org.ezbook.server.db.model.LedgerSyncStateModel

@Dao
interface LedgerSyncStateDao {
    @Upsert
    suspend fun upsert(state: LedgerSyncStateModel)

    @Query("SELECT * FROM ledger_sync_state WHERE ledgerKey=:key")
    suspend fun get(key: String = "yimu_mcp"): LedgerSyncStateModel?

    @Query("SELECT capabilitiesJson FROM ledger_sync_state WHERE ledgerKey='yimu_mcp'")
    fun cachedCapabilities(): String?

    @Transaction
    suspend fun saveCapabilities(json: String, now: Long) {
        upsert((get() ?: LedgerSyncStateModel()).copy(capabilitiesJson = json, lastError = "", updatedAt = now))
    }

    @Transaction
    suspend fun catalogSynced(now: Long) {
        upsert((get() ?: LedgerSyncStateModel()).copy(lastCatalogSyncTime = now, lastError = "", updatedAt = now))
    }

    @Transaction
    suspend fun recordFailure(reason: String, now: Long) {
        upsert((get() ?: LedgerSyncStateModel()).copy(lastError = reason, updatedAt = now))
    }

    @Transaction
    suspend fun billsSynced(now: Long) {
        upsert((get() ?: LedgerSyncStateModel()).copy(lastBillSyncTime = now, lastError = "", updatedAt = now))
    }
}
