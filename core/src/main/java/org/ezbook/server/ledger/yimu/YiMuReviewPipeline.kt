package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import com.google.gson.JsonParser
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.tools.runCatchingExceptCancel

class YiMuReviewPipeline(
    private val client: YiMuMcpClient,
    private val mode: String = "suggest",
    private val analyze: suspend (ExternalBillModel) -> ReviewSuggestion = ::reviewRules,
) {
    companion object {
        @Volatile var onPending: ((ExternalBillModel) -> Unit)? = null

        // 分类建议结案后仍允许缓冲区回看原始来源，不再保留可执行字段。
        private fun sourceOnly(id: Long?) = if (id == null) "" else args("appDataId" to id).toString()

        suspend fun ignoreReview(externalBillId: Long) {
            val db = Db.get()
            db.withTransaction {
                val dao = db.externalBillDao()
                val row = requireNotNull(dao.byId(externalBillId))
                require(row.source == "yimu_mcp" && row.reviewState in listOf("pending", "duplicate_suspected"))
                val source = if (row.reviewState == "pending") runCatching {
                    JsonParser.parseString(row.suggestedPatchJson).asJsonObject["appDataId"]?.asLong
                }.getOrNull() else null
                dao.update(row.copy(reviewState = "ignored", suggestedPatchJson = sourceOnly(source)))
                YiMuSyncBatch.mirrorChanged(row.remoteId)
            }
        }
    }

    /** 静默读页及退款候选的 history 镜像仍需首次复核。已处理或在途的建议不得被重置。 */
    suspend fun process(remote: ExternalBillModel, queryStarted: Long = Long.MAX_VALUE): ExternalBillModel? {
        require(remote.source == "yimu_mcp" && remote.remoteId.isNotBlank())
        val db = Db.get()
        val dao = db.externalBillDao()
        val row = db.withTransaction {
            if (YiMuSyncBatch.stale(remote.remoteId)) return@withTransaction null
            val old = dao.find(remote.source, remote.remoteId)
            val merged = remote.mergeRemote(old, queryStarted) ?: return@withTransaction null
            when {
                old?.reviewState in setOf("duplicate_suspected", "pending", "ignored", "applied") -> {
                    dao.upsert(merged)
                    null
                }
                old?.origin == "self_written" || db.mcpWriteAuditDao().wasAdded(remote.remoteId) ||
                    YiMuSelfWrites.consume(remote) -> {
                    dao.upsert(merged.copy(origin = "self_written"))
                    null
                }
                old?.origin == "external_auto" -> {
                    dao.update(merged)
                    null
                }
                else -> merged.copy(origin = "external_auto")
            }
        } ?: return null

        // 分析可以联网。保存前再检查一次在此期间新到的本地识别结果。
        val suggestion = if (findDuplicateLocal(row) == null) analyze(row) else null
        val saved = db.withTransaction {
            if (YiMuSyncBatch.stale(row.remoteId) || db.mcpWriteAuditDao().wasAdded(row.remoteId)) return@withTransaction null
            val latest = dao.find(row.source, row.remoteId)
            if (latest != null && (latest.origin != "history" || latest.reviewState != "none" ||
                    latest.refundedAmount != row.refundedAmount)) return@withTransaction null
            val duplicate = findDuplicateLocal(row)
            if (duplicate != null) saveDuplicate(row, duplicate, "sentinel")
            else {
                val patch = suggestion?.changes(row) ?: return@withTransaction null
                if (patch.size() > 0) saveReview(row, "pending", patch)
                else row.copy(id = dao.upsert(row))
            }
        } ?: return null
        if (mode == "auto_apply" && saved.reviewState == "pending" && (suggestion?.confidence ?: 0.0) >= 0.85) {
            val latest: ExternalBillModel?
            try {
                runCatchingExceptCancel { applyReviewSuggestion(saved.id) }
            } finally {
                // 待办已落库。即使写入被取消，也只按最终状态提醒，包含仅剩标签未完成的情况。
                latest = withContext(NonCancellable) { dao.byId(saved.id)?.also { notifyReview(it) } }
            }
            return latest
        }
        notifyReview(saved)
        return saved
    }

    suspend fun applyReviewSuggestion(externalBillId: Long) {
        val dao = Db.get().externalBillDao()
        var row = requireNotNull(dao.byId(externalBillId))
        require(row.reviewState == "pending" && row.origin == "external_auto" && row.source == "yimu_mcp")
        val changes = JsonParser.parseString(row.suggestedPatchJson).asJsonObject
        val sourceId = changes.remove("appDataId")?.asLong
        val tags = changes.remove("tags")?.asJsonArray?.map { it.asString }.orEmpty()
        fun field(name: String) = changes.get(name)?.asString
        if (changes.size() > 0) {
            val patch = BillPatch(type = field("type"), category = field("category"), subCategory = field("sub_category"),
                book = field("book"), account = field("account"))
            val after = row.copy(
                type = patch.type ?: row.type, category = patch.category ?: row.category,
                subCategory = patch.subCategory ?: row.subCategory, bookName = patch.book ?: row.bookName,
                account = patch.account ?: row.account,
                suggestedPatchJson = if (tags.isEmpty()) sourceOnly(sourceId) else args("tags" to tags, "appDataId" to sourceId).toString(),
                reviewState = if (tags.isEmpty()) "applied" else "pending",
            ).withFingerprint()
            client.updateBill(row.remoteId, patch, 0, after)
            row = after
        }
        if (tags.isNotEmpty()) {
            val after = row.copy(tagsJson = McpJsonRpc.gson.toJson((row.tagNames() + tags).distinct()),
                reviewState = "applied", suggestedPatchJson = sourceOnly(sourceId))
            client.setBillTags(listOf(row.remoteId), tags, emptyList(), true, 0, after)
        }
    }
}
