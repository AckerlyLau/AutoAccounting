package org.ezbook.server.ledger.yimu

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.ezbook.server.constant.BillType
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.db.model.baseAmountOrNull
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.tools.runCatchingExceptCancel
import kotlin.math.abs

class YiMuReviewPipeline(
    private val client: YiMuMcpClient,
    private val mode: String = "suggest",
    private val analyze: suspend (ExternalBillModel) -> ReviewSuggestion = ::reviewRules,
) {
    companion object {
        @Volatile var onPending: ((ExternalBillModel) -> Unit)? = null

        suspend fun ignoreReview(externalBillId: Long) = ledgerMutation.withLock {
            val dao = Db.get().externalBillDao()
            val row = requireNotNull(dao.byId(externalBillId))
            require(row.reviewState in listOf("pending", "duplicate_suspected"))
            dao.update(row.copy(reviewState = "ignored", suggestedPatchJson = ""))
            YiMuSyncBatch.mirrorChanged(row.remoteId)
        }
    }

    private suspend fun collision(row: ExternalBillModel): JsonObject? {
        val base = SettingUtils.baseCurrency()
        val local = Db.get().billInfoDao().getBillsByTimeRange(row.time - 180_000, row.time + 180_000)
            .filter { bill ->
                val direction = when (bill.type) {
                    BillType.Expend -> "expense"
                    BillType.Income, BillType.IncomeRefund -> "income"
                    BillType.Transfer -> "transfer"
                    BillType.ExpendRepayment -> "repayment"
                    else -> return@filter false
                }
                val account = bill.accountNameFrom.ifBlank { bill.accountNameTo }
                val amount = bill.baseAmountOrNull(base) ?: return@filter false
                direction == row.type && abs(amount - row.money) <= 0.005 &&
                    (account.isBlank() || row.account.isBlank() || account == row.account)
            }.minByOrNull { abs(it.time - row.time) } ?: return null
        return args("localBillId" to local.id, "time" to minute(local.time), "amount" to local.baseAmountOrNull(base),
            "account" to local.accountNameFrom.ifBlank { local.accountNameTo }, "category" to local.cateName,
            "remark" to local.remark.ifBlank { local.shopName })
    }

    /** 返回首次复核的单据，游标重叠不会重置忽略、已应用或待处理的决定。 */
    suspend fun process(remote: ExternalBillModel, queryStarted: Long = Long.MAX_VALUE): ExternalBillModel? =
        process(remote, RefundRecovery(client.binding, queryStarted, listOf(remote)))

    internal suspend fun process(remote: ExternalBillModel, recovery: RefundRecovery): ExternalBillModel? {
        require(remote.source == "yimu_mcp" && remote.remoteId.isNotBlank())
        val db = Db.get()
        val dao = db.externalBillDao()
        val row = ledgerMutation.withLock {
            YiMuWrites.guardedWrite(0) {
                LedgerBinding.ensure(client.binding)
                if (YiMuSyncBatch.stale(remote.remoteId)) return@guardedWrite null
                val old = dao.find(remote.source, remote.remoteId)
                val merged = recovery.merge(remote, old) ?: return@guardedWrite null
                when {
                    old?.origin == "self_written" || db.mcpWriteAuditDao().wasAdded(remote.remoteId) ||
                        (merged.origin == "history" && YiMuSelfWrites.consume(remote)) -> {
                        dao.upsert(merged.copy(origin = "self_written", reviewState = "none", suggestedPatchJson = ""))
                        null
                    }
                    old?.origin == "external_auto" -> {
                        dao.update(merged)
                        null
                    }
                    else -> merged.copy(origin = "external_auto")
                }
            }
        } ?: return null

        val initial = collision(row)
        val suggestion = if (initial == null) analyze(row) else null
        // 网络分类期间短信入账也要走人工判重。
        val duplicate = initial ?: collision(row)
        val patch = duplicate ?: requireNotNull(suggestion).changes(row)
        val state = when {
            duplicate != null -> "duplicate_suspected"
            patch.size() == 0 -> "none"
            else -> "pending"
        }
        val reviewed = row.copy(reviewState = state, suggestedPatchJson = if (state == "none") "" else patch.toString())
        val id = ledgerMutation.withLock {
            YiMuWrites.guardedWrite(0) {
                LedgerBinding.ensure(client.binding)
                if (YiMuSyncBatch.stale(row.remoteId)) return@guardedWrite null
                val latest = dao.find(row.source, row.remoteId)
                if (latest != null && (latest.origin != "history" || latest.refundedAmount != row.refundedAmount)) null
                else dao.upsert(reviewed)
            }
        } ?: return null
        val saved = reviewed.copy(id = id)
        if (mode == "popup" && state != "none") runCatchingExceptCancel { onPending?.invoke(saved) }
        if (mode == "auto_apply" && state == "pending" && requireNotNull(suggestion).confidence >= 0.85) {
            runCatchingExceptCancel { applyReviewSuggestion(id) }
            return dao.byId(id)
        }
        return saved
    }

    suspend fun applyReviewSuggestion(externalBillId: Long) = ledgerMutation.withLock {
        LedgerBinding.requireCurrent(client.binding)
        val dao = Db.get().externalBillDao()
        var row = requireNotNull(dao.byId(externalBillId))
        require(row.reviewState == "pending" && row.origin == "external_auto" && row.source == "yimu_mcp")
        val changes = JsonParser.parseString(row.suggestedPatchJson).asJsonObject
        val tags = changes.remove("tags")?.asJsonArray?.map { it.asString }.orEmpty()
        fun field(name: String) = changes.get(name)?.asString
        if (changes.size() > 0) {
            val patch = BillPatch(type = field("type"), category = field("category"), subCategory = field("sub_category"),
                book = field("book"), account = field("account"))
            val after = row.copy(
                type = patch.type ?: row.type, category = patch.category ?: row.category,
                subCategory = patch.subCategory ?: row.subCategory, bookName = patch.book ?: row.bookName,
                account = patch.account ?: row.account,
                suggestedPatchJson = if (tags.isEmpty()) "" else args("tags" to tags).toString(),
                reviewState = if (tags.isEmpty()) "applied" else "pending",
            ).withFingerprint()
            client.updateBill(row.remoteId, patch, 0, after, row)
            row = after
        }
        if (tags.isNotEmpty()) {
            val after = row.copy(tagsJson = McpJsonRpc.gson.toJson((row.tagNames() + tags).distinct()),
                reviewState = "applied", suggestedPatchJson = "")
            client.setBillTags(listOf(row.remoteId), tags, emptyList(), true, 0, after, row)
        }
    }

    suspend fun resolveDuplicateDeleteRemote(externalBillId: Long) = ledgerMutation.withLock {
        val dao = Db.get().externalBillDao()
        val row = requireNotNull(dao.byId(externalBillId))
        require(row.reviewState == "duplicate_suspected" && row.origin == "external_auto" && row.source == "yimu_mcp")
        LedgerBinding.requireCurrent(client.binding)
        try {
            client.deleteBill(row.remoteId)
        } catch (e: McpException) {
            if (e.toolFailure != McpException.ToolFailure.NOT_FOUND) throw e
        }
        withContext(NonCancellable) { McpAuditService.remoteGone(0, row.remoteId) }
    }
}
