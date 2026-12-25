package org.ezbook.server.ledger

import android.net.Uri
import net.ankio.auto.constant.BookFeatures
import org.ezbook.server.constant.BillAction
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.BookBillModel

data class LedgerCapabilities(
    val supportsCatalogSync: Boolean = false,
    val supportsBillQuery: Boolean = false,
    val supportsSilentWrite: Boolean = false,
    val supportsRefundUpdate: Boolean = false,
    val supportsUriFallback: Boolean = false,
)

fun interface UriLauncher {
    fun launch(uri: Uri): Boolean
}

data class LedgerSyncOptions(
    val featureMultiBook: Boolean = false,
    val featureAssetManage: Boolean = false,
    val featureFee: Boolean = false,
    val featureMultiCurrency: Boolean = false,
    val featureTag: Boolean = false,
    val billFlagNotCount: Boolean = false,
    val billFlagNotBudget: Boolean = false,
    val showSuccessPopup: Boolean = false,
    val bookCount: () -> Int = { 1 },
    val isCreditAccount: (String) -> Boolean = { false },
)

interface ExternalLedger {
    val pkg: String
    val name: String
    val link: String
    val icon: String
    val desc: String
    val features: List<BookFeatures>
    val sleepMs: Long
    val capabilities: LedgerCapabilities

    /** URI 模式只能报告能否调起应用，最终的同步标记由宿主负责。 */
    fun syncBill(billInfoModel: BillInfoModel, options: LedgerSyncOptions, launcher: UriLauncher): Boolean
    fun syncCatalog(): Boolean = false
    fun queryPendingBills(billAction: BillAction, bookName: String): List<BookBillModel> = emptyList()
}
