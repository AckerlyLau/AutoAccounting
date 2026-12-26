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
    suspend fun launch(uri: Uri): Boolean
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
    /** 异步等待后、发出实际写入前，由宿主核对本地原始账单是否仍有效。 */
    val isCurrent: (suspend () -> Boolean)? = null,
    /** 日志须核对原始字段，包括发送前按用户偏好移除的账户。 */
    val receiptIdFilter: ReceiptIdFilter? = null,
)

/** 仅供回执保护使用。不要把原始账单或字段放进 LedgerSyncOptions 的 toString。 */
class ReceiptIdFilter(
    private val source: BillInfoModel,
    private val related: List<String> = emptyList(),
) {
    private fun key(text: String) = text.filter(Char::isLetterOrDigit).lowercase()

    internal fun echoesText(id: String): Boolean = with(source) {
        sequenceOf(shopName, shopItem, remark, accountNameFrom, accountNameTo,
            rawAccountNameFrom, rawAccountNameTo, bookName, cateName, tags)
            .any { echoes(id, it, submitted = false) } || related.any { echoes(id, it) }
    }

    internal companion object {
        // 精确回显及在整段正文前后拼接前缀的情况。短数字和字母不能按子串误伤正常编号。
        fun echoes(id: String, text: String, submitted: Boolean = true): Boolean {
            val field = text.trim()
            if (field.isEmpty()) return false
            if (id.equals(field, true) || field.length >= 4 && id.contains(field, true)) return true
            if (!submitted) return false
            // 合成的退款备注、批量标签可能只回显其中的原始字段。双向比较归一化后的内容。
            val normalized = field.filter(Char::isLetterOrDigit)
            val candidate = id.filter(Char::isLetterOrDigit)
            return normalized.length >= 4 && candidate.length >= 4 &&
                (candidate.contains(normalized, true) || normalized.contains(candidate, true))
        }
    }

    internal fun allows(id: String): Boolean {
        val candidate = key(id)
        if (candidate.isEmpty()) return false
        return with(source) {
            sequenceOf(shopName, shopItem, remark, accountNameFrom, accountNameTo,
                rawAccountNameFrom, rawAccountNameTo, bookName, cateName, tags)
                .map(::key).none { it.isNotEmpty() && (candidate.contains(it) || it.contains(candidate)) }
        }
    }
}

enum class LedgerChannel { LOCAL, MCP, URI }

data class LedgerSyncResult(
    val success: Boolean,
    val channel: LedgerChannel? = null,
    val remoteId: String = "",
    val writeLogId: String = "",
    val reason: String = "",
    val bills: List<BookBillModel> = emptyList(),
    val defaultBook: String = "",
    /** 本次只清理了不存在的远端关联；不得在同一次同步中自动新增。 */
    val remoteMissing: Boolean = false,
    val needsReview: Boolean = false,
) {
    companion object {
        fun uri(started: Boolean) = LedgerSyncResult(
            started, LedgerChannel.URI, reason = if (started) "" else "无法调起记账应用",
        )
        fun failed(reason: String, channel: LedgerChannel? = null) = LedgerSyncResult(false, channel, reason = reason)
    }
}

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
    suspend fun syncBill(billInfoModel: BillInfoModel, options: LedgerSyncOptions, launcher: UriLauncher): LedgerSyncResult
    suspend fun syncCatalog(): LedgerSyncResult = LedgerSyncResult.failed("不支持目录同步")
    suspend fun queryPendingBills(billAction: BillAction, bookName: String): LedgerSyncResult =
        LedgerSyncResult.failed("不支持查询账单")
}
