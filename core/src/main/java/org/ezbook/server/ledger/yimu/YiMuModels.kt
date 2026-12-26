package org.ezbook.server.ledger.yimu

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.ledger.mcp.invalidResponse
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class YiMuBook(val id: String, val name: String, val isDefault: Boolean, val icon: String)
data class YiMuCategory(val id: String, val name: String, val type: String, val parentId: String, val icon: String)
data class YiMuAccount(
    val name: String, val type: String, val creditLimit: Double, val billDay: Int, val icon: String,
)
data class YiMuTag(val name: String, val group: String)

data class BillQuery(
    val month: YearMonth? = null,
    val startDate: LocalDate? = null,
    val endDate: LocalDate? = null,
    val book: String? = null,
    val type: String = "all",
    val category: String? = null,
    val tag: String? = null,
    val account: String? = null,
    val keyword: String? = null,
    val minAmount: Double? = null,
    val maxAmount: Double? = null,
    val ids: List<String>? = null,
    val includeExcluded: Boolean = false,
    val sort: String? = null,
    val limit: Int = 500,
    val offset: Int = 0,
) {
    init {
        require(type in listOf("all", "expense", "income"))
        require(limit in 1..500 && offset >= 0)
        require(startDate == null || endDate == null || !startDate.isAfter(endDate))
    }
}

data class BillPage(
    val bills: List<ExternalBillModel>, val truncated: Boolean, val nextOffset: Int?, val total: Int? = null,
)
data class BillInput(
    val type: String,
    val amount: Double,
    val time: Long,
    val category: String,
    val subCategory: String = "",
    val account: String = "",
    val book: String = "",
    val remark: String = "",
    val tags: List<String> = emptyList(),
    val excluded: Boolean = false,
) {
    init { require(type == "income" || type == "expense") }

    internal fun params() = args(
        "type" to type, "amount" to amount, "time" to minute(time), "category" to category,
        "sub_category" to subCategory.takeIf { type == "expense" && it.isNotBlank() },
        "account" to account, "book" to book, "remark" to remark, "tags" to tags, "create_tags" to true,
    )
}

// 标签仅通过 set_bill_tags 修改，避免用空数组覆盖一木已有标签。
data class BillPatch(
    val type: String? = null,
    val amount: Double? = null,
    val time: Long? = null,
    val category: String? = null,
    val subCategory: String? = null,
    val account: String? = null,
    val book: String? = null,
    val remark: String? = null,
    val excluded: Boolean? = null,
    val reimburse: Boolean? = null,
) {
    init {
        if (type != null) require(type in setOf("expense", "income") && !category.isNullOrBlank())
    }
}

data class WriteResult(
    val writeLogId: String, val remoteId: String, val summary: String, val beforeJson: String,
    val afterJson: String, val remoteIds: List<String>,
    // 一木已返回写入回执，但编号含敏感信息，不能作为可用的关联凭证。
    val needsReview: Boolean = false,
)
data class WriteLog(val id: String, val action: String, val summary: String, val undone: Boolean, val time: Long)
data class AccountFlow(val id: String, val time: Long, val amount: Double, val balance: Double, val remark: String)
data class Debt(val id: String, val account: String, val type: String, val amount: Double, val remaining: Double?)
data class Reimbursement(val billId: String, val amount: Double, val status: String, val remark: String)
data class Investment(val id: String, val name: String, val balance: Double, val profit: Double?)
data class InvestmentRecord(val id: String, val time: Long, val type: String, val amount: Double)
data class Period(val startDate: LocalDate, val endDate: LocalDate, val book: String? = null) {
    init { require(!endDate.isBefore(startDate)) }
}
data class Overview(
    val expense: Double, val income: Double, val balance: Double, val count: Int? = null,
    val hasExpense: Boolean = true, val hasIncome: Boolean = true,
)
data class Stat(
    val name: String, val amount: Double, val count: Int?, val expense: Double?, val income: Double?,
    val hasAmount: Boolean = true,
)
data class Budget(val total: Double, val spent: Double, val remaining: Double)
data class Comparison(val current: Overview, val previous: Overview)
data class Upcoming(val name: String, val time: Long, val amount: Double?, val type: String)

private val minuteFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)
internal fun minute(time: Long): String =
    Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).format(minuteFormat)

internal fun parseTime(value: String): Long? {
    value.toLongOrNull()?.let { return if (it in 1_000_000_000..9_999_999_999) it * 1000 else it }
    val text = value.trim().replace(' ', 'T')
    val zone = ZoneId.systemDefault()
    return runCatching {
        if ('T' in text) LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()
        else LocalDate.parse(text).atStartOfDay(zone).toInstant().toEpochMilli()
    }.getOrNull()
}

internal fun args(vararg pairs: Pair<String, Any?>) = JsonObject().apply {
    pairs.forEach { (name, value) ->
        if (value != null) add(name, McpJsonRpc.gson.toJsonTree(value))
    }
}

internal fun JsonElement.field(vararg keys: String): JsonElement? =
    if (!isJsonObject) null else keys.firstNotNullOfOrNull { asJsonObject[it]?.takeUnless { v -> v.isJsonNull } }

internal fun JsonElement.str(vararg keys: String): String {
    val value = if (isJsonPrimitive && "name" in keys) this else field(*keys) ?: return ""
    return when {
        value.isJsonPrimitive -> value.asString.trim()
        value.isJsonObject -> value.asJsonObject["name"]?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        else -> ""
    }
}
/** 查账必须区分真正的 0 元和缺失、溢出等无效金额。可选的审计快照仍允许缺字段。 */
internal fun JsonElement.requiredMoney(vararg keys: String): Double {
    val value = field(*keys)?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.toBigDecimalOrNull()
        ?: invalidResponse()
    return value.toDouble().takeIf { it.isFinite() && (it != 0.0 || value.signum() == 0) } ?: invalidResponse()
}

internal fun JsonElement.optionalMoney(vararg keys: String): Double? =
    field(*keys)?.let { requiredMoney(*keys) }

internal fun JsonElement.billCount(): Int? = field("count", "bill_count")?.let {
    str("count", "bill_count").toIntOrNull()?.takeIf { n -> n >= 0 } ?: invalidResponse()
}

internal fun JsonElement.number(vararg keys: String) = str(*keys).toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
internal fun JsonElement.flag(vararg keys: String) = str(*keys).lowercase() in listOf("1", "true", "是")
internal fun JsonElement.date() = parseTime(str("time", "date", "created_at", "due_date")) ?: 0L
internal fun JsonElement.items(vararg keys: String): List<JsonElement> {
    val list = if (isJsonArray) this else field(*keys, "items", "list", "data", "records")
    return list?.takeIf { it.isJsonArray }?.asJsonArray?.toList() ?: invalidResponse()
}

internal fun fingerprint(vararg fields: Any): String {
    val bytes = McpJsonRpc.gson.toJson(fields).toByteArray()
    return MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
}

internal fun ExternalBillModel.withFingerprint() = copy(
    fingerprint = fingerprint(bookName, type, money, time / 60_000, account, toAccount, remark),
)

internal fun JsonElement.bill(
    amount: Double = number("amount", "money"), protectTags: (String) -> String = { it },
): ExternalBillModel {
    val tags = field("tags")
    val names = if (tags?.isJsonArray == true) tags.asJsonArray.map { it.str("name") }
        else protectTags(str("tags")).split(',').filter(String::isNotBlank)
    return ExternalBillModel(
        source = "yimu_mcp", remoteId = str("bill_id", "id", "remoteId", "remote_id"),
        type = str("type"), bookName = str("book", "book_name"), money = amount,
        time = date(), category = str("category"), subCategory = str("sub_category", "subCategory"),
        account = str("account", "from_account"), toAccount = str("to_account"), fee = number("fee"),
        refundedAmount = number("refunded_amount", "refundedAmount"), remark = str("remark"),
        tagsJson = McpJsonRpc.gson.toJson(names), isExcluded = flag("is_excluded", "excluded", "isExcluded"),
        isReimburse = flag("is_reimburse", "reimburse"), syncedAt = System.currentTimeMillis(),
    ).withFingerprint()
}
