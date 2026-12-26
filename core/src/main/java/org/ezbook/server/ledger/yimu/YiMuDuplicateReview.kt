package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.ezbook.server.analysis.DuplicateDetector
import org.ezbook.server.analysis.toDedupCandidate
import org.ezbook.server.constant.DataType
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.runCatchingExceptCancel
import kotlin.math.abs

internal fun ExternalBillModel.duplicateLocalId(): Long? = runCatching {
    JsonParser.parseString(suggestedPatchJson).asJsonObject["localBillId"].asLong.takeIf { it > 0 }
}.getOrNull()

internal suspend fun pendingDuplicate(localId: Long) = Db.get().externalBillDao().pending().any {
    it.reviewState == "duplicate_suspected" && it.duplicateLocalId() == localId
}

private suspend fun window() = SettingUtils.autoGroupTimeThreshold().coerceAtLeast(0) * 1000L

internal suspend fun findDuplicateLocal(remote: ExternalBillModel): BillInfoModel? {
    val candidate = remote.toDedupCandidate() ?: return null
    val span = window()
    val base = SettingUtils.baseCurrency()
    return Db.get().billInfoDao().getBillsByTimeRange(remote.time - span, remote.time + span)
        .filter { bill ->
            val local = bill.toDedupCandidate(base) ?: return@filter false
            DuplicateDetector.isPotentialDuplicate(candidate, local, span)
        }.minByOrNull { abs(it.time - remote.time) }
}

/** 仅在准备新增时查询。复核行与来源一起落库，网络请求不占用事务。 */
internal suspend fun checkBeforeInsert(
    client: YiMuMcpClient, bill: BillInfoModel, isCurrent: (suspend () -> Boolean)?,
): Boolean {
    val local = bill.toDedupCandidate(SettingUtils.baseCurrency()) ?: return false
    val db = Db.get()
    val dao = db.externalBillDao()
    val span = window()
    val start = bill.time - span
    val end = bill.time + span
    val rows = runCatchingExceptCancel {
        client.queryAllBills(BillQuery(startDate = localDate(start), endDate = localDate(end), includeExcluded = true))
    }.getOrElse { dao.ledgerRange(start, end) }
    if (isCurrent?.invoke() == false) throw McpException(McpException.Kind.TOOL, "账单已变更，请刷新后重试")
    val matched = rows.filter {
        if (it.source != "yimu_mcp" || it.remoteId.isBlank() || YiMuSyncBatch.stale(it.remoteId)) return@filter false
        val remote = it.toDedupCandidate() ?: return@filter false
        DuplicateDetector.isPotentialDuplicate(remote, local, span)
    }.minByOrNull { abs(it.time - bill.time) }
    var saved: ExternalBillModel? = null
    val blocked = db.withTransaction {
        if (db.mcpWriteAuditDao().activeForBill(bill.id).isNotEmpty()) {
            throw McpException(McpException.Kind.TOOL, "该账单已关联一木，请刷新后重试")
        }
        if (pendingDuplicate(bill.id)) return@withTransaction true
        if (matched == null) return@withTransaction false
        val old = dao.find(matched.source, matched.remoteId)
        if (old?.reviewState == "duplicate_suspected") {
            throw McpException(McpException.Kind.TOOL, "一木账单已有其他待复核项，请先在账单缓冲区处理")
        }
        val merged = matched.mergeRemote(old)
            ?: throw McpException(McpException.Kind.TOOL, "原单退款状态已变更，请核对后重试")
        saved = saveDuplicate(merged, bill, "pre_insert")
        true
    }
    saved?.let { notifyReview(it) }
    return blocked
}

internal suspend fun saveDuplicate(
    remote: ExternalBillModel, bill: BillInfoModel, origin: String,
): ExternalBillModel {
    val local = requireNotNull(bill.toDedupCandidate(SettingUtils.baseCurrency()))
    val recommended = DuplicateDetector.recommendSide(requireNotNull(remote.toDedupCandidate()), local)
    val patch = args(
        "localBillId" to bill.id, "origin" to origin, "recommended" to recommended,
        "time" to minute(bill.time), "amount" to local.baseAmount, "type" to bill.type.name,
        "category" to bill.cateName, "book" to bill.bookName, "tags" to bill.getTagList(),
        "account" to bill.accountNameFrom.ifBlank { bill.accountNameTo }, "toAccount" to bill.accountNameTo,
        "remark" to bill.remark, "shopName" to bill.shopName, "shopItem" to bill.shopItem,
    )
    return saveReview(remote, "duplicate_suspected", patch)
}

/** 只能由调用者的 Room 事务调用。远端来源与本地识别来源分别保留，防止覆盖。 */
internal suspend fun saveReview(row: ExternalBillModel, state: String, patch: JsonObject): ExternalBillModel {
    val db = Db.get()
    // 哨兵的分类建议随后被写前查重提升为重复复核时，沿用首次采集的一木原文。
    val prior = if (row.reviewState == "pending") runCatching {
        JsonParser.parseString(row.suggestedPatchJson).asJsonObject["appDataId"]?.asLong
    }.getOrNull()?.let { db.dataDao().byId(it) }?.takeIf { it.app == "com.wangc.bill" } else null
    val source = prior ?: AppDataModel().apply {
        app = "com.wangc.bill"
        type = DataType.DATA
        time = row.time
        data = args("remoteId" to row.remoteId, "type" to row.type, "money" to row.money,
            "book" to row.bookName, "category" to row.category, "subCategory" to row.subCategory,
            "account" to row.account, "remark" to row.remark, "tags" to row.tags()).toString()
        match = true
    }
    source.rule = if (state == "duplicate_suspected") "一木·疑似重复" else "一木·分类复核"
    val sourceId = if (prior != null) {
        db.dataDao().update(source)
        prior.id
    } else db.dataDao().insert(source)
    patch.addProperty("appDataId", sourceId)
    val review = row.copy(origin = "external_auto", reviewState = state, suggestedPatchJson = patch.toString())
    return review.copy(id = db.externalBillDao().upsert(review))
}

internal suspend fun notifyReview(row: ExternalBillModel) {
    if (row.reviewState == "pending" || row.reviewState == "duplicate_suspected") {
        runCatchingExceptCancel { YiMuReviewPipeline.onPending?.invoke(row) }
    }
}
