package org.ezbook.server.agent

import com.google.gson.JsonObject
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.yimu.minute
import org.ezbook.server.ledger.yimu.offlineRows
import org.ezbook.server.ledger.yimu.remoteRows
import org.ezbook.server.ledger.yimu.tags

internal const val YIMU = "yimu_mcp"

internal suspend fun AppDatabase.cached(window: Window, bidirectional: Boolean = false) =
    (if (bidirectional) remoteRows(window.start, window.end) else offlineRows(window.start, window.end)).filter { window.includes(it.row) }

internal fun Window.includes(row: ExternalBillModel) =
    row.time in start..end && (period.book == null || row.bookName == period.book)

private fun String.masked() = if (isEmpty()) "" else "***"

internal fun ExternalBillModel.details(privacy: AgentPrivacy): JsonObject {
    val labels = privacy.tags(tags())
    // 本地分类显示为分开的父子字段，需同时保护拆分前的原值。
    val hidePath = subCategory.isNotEmpty() && privacy.redact("$category-$subCategory") == "***"
    return obj("time" to minute(time), "amount" to money, "type" to type, "book" to bookName,
        "category" to if (hidePath) "***" else category, "subCategory" to if (hidePath) "***" else subCategory,
        "account" to account.masked(), "toAccount" to toAccount.masked(),
        "remark" to remark.masked(), "tags" to labels.take(20), "tagsTruncated" to (labels.size > 20), "isExcluded" to isExcluded)
}
