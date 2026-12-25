package org.ezbook.server.agent

import androidx.room.withTransaction
import com.google.gson.JsonObject
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.dao.LedgerLink
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.yimu.BillQuery
import org.ezbook.server.ledger.yimu.minute
import org.ezbook.server.ledger.yimu.tagNames

internal const val YIMU = "yimu_mcp"

internal fun BillInfoModel.localRow(): ExternalBillModel {
    val (category, child) = categoryPair()
    return ExternalBillModel(
        type = when (type) {
            BillType.Expend -> "expense"
            BillType.Income -> "income"
            BillType.Transfer -> "transfer"
            BillType.IncomeRefund -> "refund"
            else -> type.name
        },
        time = time, money = money, bookName = bookName, category = category, subCategory = child,
        account = accountNameFrom, toAccount = accountNameTo, remark = remark, tagsJson = json.toJson(getTagList()),
        isExcluded = flag and BillInfoModel.FLAG_NOT_COUNT != 0,
    )
}

internal fun Window.includes(row: ExternalBillModel) =
    row.time in start..end && (period.book == null || row.bookName == period.book)

internal fun ExternalBillModel.path() = listOf(category, subCategory)
    .map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" - ")

internal fun ExternalBillModel.tags() = runCatching { tagNames() }.getOrDefault(emptyList())

internal fun ExternalBillModel.details(privacy: AgentPrivacy): JsonObject {
    val labels = privacy.tags(tags())
    // 本地分类显示为分开的父子字段，需同时保护拆分前的原值。
    val hidePath = subCategory.isNotEmpty() && privacy.redact("$category-$subCategory") == "***"
    return obj("time" to minute(time), "amount" to money, "type" to type, "book" to bookName,
        "category" to if (hidePath) "***" else category, "subCategory" to if (hidePath) "***" else subCategory,
        "account" to account, "toAccount" to toAccount,
        "remark" to remark, "tags" to labels.take(20), "tagsTruncated" to (labels.size > 20), "isExcluded" to isExcluded)
}

internal data class CachedBill(val row: ExternalBillModel, val context: BillInfoModel?) {
    fun matches(query: BillQuery): Boolean = with(row) {
        if (query.type != "all" && type != query.type ||
            query.minAmount?.let { money < it } == true || query.maxAmount?.let { money > it } == true ||
            query.category?.let { it != category && it != subCategory && it != path() } == true ||
            query.account?.let { it != account && it != toAccount } == true ||
            query.tag?.let { it !in tags() } == true
        ) return false
        val needle = query.keyword ?: return true
        return (listOf(remark, category, subCategory, path(), bookName, account, toAccount,
            context?.shopName.orEmpty(), context?.shopItem.orEmpty()) + tags()).any { it.contains(needle, true) }
    }
}

/** 批量读取关联，避免逐笔查询。过滤掉 0 号本地 ID，纯远端编辑不生成自动记账关联。 */
internal suspend fun AppDatabase.links(local: List<BillInfoModel>, remote: List<ExternalBillModel>): Set<LedgerLink> {
    val left = local.map { it.id }.chunked(400)
    val right = remote.map { it.remoteId }.filter { it.isNotBlank() }.distinct().chunked(400)
    return buildSet {
        repeat(maxOf(left.size, right.size)) { i ->
            addAll(mcpWriteAuditDao().ledgerLinks(left.getOrNull(i).orEmpty(), right.getOrNull(i).orEmpty()))
        }
    }
}

/** 本地仅补充镜像未覆盖的记录。先去重再按账本和检索条件过滤，避免旧版重新出现。 */
internal suspend fun AppDatabase.cached(window: Window): List<CachedBill> = withTransaction {
    val local = billInfoDao().getBillsByTimeRange(window.start, window.end)
    val mirrors = externalBillDao().ledgerRange(window.start, window.end)
    val byId = local.associateBy { it.id }
    val active = links(local, mirrors).filter { it.remoteBillId.isNotBlank() }
    val linked = active.associate { it.remoteBillId to it.localBillId }
    val visible = mirrors.map { it.remoteId }.toSet()
    // 一木账单改到窗口外后也不能重复使用本地旧日期。
    val moved = active.map { it.remoteBillId }.distinct().filterNot { it in visible }.chunked(400)
        .flatMap { externalBillDao().cachedIds(it) }.toSet()
    val covered = active.filter { it.remoteBillId in visible || it.remoteBillId in moved }.map { it.localBillId }.toSet()
    val entries = mirrors.map { CachedBill(it, byId[linked[it.remoteId]]) }.toMutableList()

    // URI 写入没有 MCP 凭证。仅在完整内容一致时一对一抵消，不能按金额或商户吞掉另一笔交易。
    val exact = entries.filter { it.row.remoteId !in linked }
        .groupingBy { it.row.identity() }.eachCount().toMutableMap()
    for (bill in local) {
        if (bill.id in covered) continue
        val row = bill.localRow()
        if (bill.state == BillState.Synced) {
            val key = row.identity()
            val copies = exact[key] ?: 0
            if (copies > 0) {
                exact[key] = copies - 1
                continue
            }
        }
        entries.add(CachedBill(row, bill))
    }
    entries.filter { window.includes(it.row) }
        .sortedByDescending { it.row.time }
}

private fun ExternalBillModel.identity() =
    listOf(time, type, money, bookName, path(), account, toAccount, remark)
