package org.ezbook.server.agent

import com.google.gson.JsonObject
import org.ezbook.server.ledger.yimu.BillQuery
import org.ezbook.server.ledger.yimu.Period
import java.time.DateTimeException
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit

internal const val STATS = "query_yimu_stats"
internal const val BILLS = "query_yimu_bills"
internal const val RECONCILE = "reconcile_ledger"

internal val metrics = listOf("overview", "category_stats", "time_stats", "tag_stats", "budget",
    "compare_periods", "upcoming", "debts", "reimbursements", "investments")
internal val directions = listOf("expense", "income")
internal val granularities = listOf("day", "week", "month")

private val monthPattern = Regex("""[0-9]{4}-[0-9]{2}""")
private val datePattern = Regex("""[0-9]{4}-[0-9]{2}-[0-9]{2}""")

/** 用日历日约束查询范围。缓存按本地时区取次日零点开区间，避免夏令时及跨月漏单。 */
internal data class Window(val period: Period, val month: YearMonth? = null) {
    private val zone = ZoneId.systemDefault()
    val start = period.startDate.atStartOfDay(zone).toInstant().toEpochMilli()
    val end = period.endDate.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1
    fun dates() = obj("startDate" to period.startDate.toString(), "endDate" to period.endDate.toString())
    fun query() = BillQuery(month, period.startDate.takeIf { month == null },
        period.endDate.takeIf { month == null }, period.book, includeExcluded = true)

    fun previous(): Window {
        val earlier = if (month != null) monthly(month.minusMonths(1), period.book) else {
            val days = ChronoUnit.DAYS.between(period.startDate, period.endDate) + 1
            Window(Period(period.startDate.minusDays(days), period.startDate.minusDays(1), period.book))
        }
        if (earlier.period.startDate.year < 1) invalid("compareStartDate")
        return earlier
    }
}

private fun monthly(value: YearMonth, book: String?) =
    Window(Period(value.atDay(1), value.atEndOfMonth(), book), value)

private fun JsonObject.filterText(key: String) = string(key)?.trim()?.let {
    if (it.isEmpty() || it.length > 200 || it.any(Char::isISOControl)) invalid(key)
    it
}

private fun JsonObject.window(
    maxDays: Int, today: LocalDate, compare: Boolean = false, recent: Boolean = false,
): Window {
    val month = if (compare) "compareMonth" else "month"
    val from = if (compare) "compareStartDate" else "startDate"
    val to = if (compare) "compareEndDate" else "endDate"
    val book = filterText("book")
    string(month)?.let {
        if (has(from) || has(to) || !monthPattern.matches(it)) invalid(month)
        val m = try { YearMonth.parse(it) } catch (_: DateTimeException) { invalid(month) }
        if (m.year < 1) invalid(month)
        return monthly(m, book)
    }
    if (!has(from) && !has(to)) return if (recent) Window(Period(today.minusDays(29), today, book))
        else monthly(YearMonth.from(today), book)
    fun date(key: String): LocalDate {
        val text = string(key)?.takeIf { datePattern.matches(it) } ?: invalid(key)
        val date = try { LocalDate.parse(text) } catch (_: DateTimeException) { invalid(key) }
        return date.takeIf { it.year > 0 } ?: invalid(key)
    }
    val start = date(from)
    val end = date(to)
    if (ChronoUnit.DAYS.between(start, end) !in 0L until maxDays.toLong()) invalid(to)
    return Window(Period(start, end, book))
}

private fun JsonObject.choice(key: String, allowed: List<String>, default: String) =
    (string(key) ?: default).also { if (it !in allowed) throw RuleValidationError(key, allowed) }

private fun JsonObject.bounded(key: String, default: Int, min: Int, max: Int) =
    integer(key)?.let { if (it in min.toLong()..max.toLong()) it.toInt() else invalid(key) } ?: default

private fun JsonObject.amount(key: String): Double? = get(key)?.let {
    if (!it.isJsonPrimitive || !it.asJsonPrimitive.isNumber) invalid(key)
    val decimal = it.asString.toBigDecimalOrNull() ?: invalid(key)
    decimal.toDouble().takeIf { n -> n.isFinite() && n >= 0 && (n != 0.0 || decimal.signum() == 0) } ?: invalid(key)
}

internal data class StatsQuery(
    val metric: String, val book: String?, val window: Window?, val comparison: Window?,
    val direction: String, val granularity: String, val days: Int,
)

private val rangeKeys = arrayOf("startDate", "endDate", "month")

internal fun JsonObject.statsQuery(today: LocalDate): StatsQuery {
    val metric = choice("metric", metrics, "overview")
    val extra = when (metric) {
        "upcoming" -> arrayOf("days")
        "budget" -> arrayOf("month")
        "debts", "investments", "reimbursements" -> emptyArray()
        "category_stats" -> rangeKeys + "type"
        "time_stats" -> rangeKeys + "granularity"
        "compare_periods" -> rangeKeys + arrayOf("compareMonth", "compareStartDate", "compareEndDate")
        else -> rangeKeys
    }
    fields("metric", "book", *extra)
    val current = if ("month" in extra) window(366, today) else null
    val previous = if (metric != "compare_periods") null
        else if (has("compareMonth") || has("compareStartDate") || has("compareEndDate"))
            window(366, today, compare = true)
        else checkNotNull(current).previous()
    return StatsQuery(metric, filterText("book"), current, previous, choice("type", directions, "expense"),
        choice("granularity", granularities, "day"), bounded("days", 7, 1, 90))
}

internal fun JsonObject.billQuery(today: LocalDate): Pair<Window, BillQuery> {
    fields(*rangeKeys, "book", "type", "category", "tag", "account", "keyword", "minAmount", "maxAmount", "limit", "offset")
    val window = window(180, today, recent = true)
    val min = amount("minAmount")
    val max = amount("maxAmount")
    if (min != null && max != null && min > max) invalid("maxAmount")
    val limit = bounded("limit", 30, 1, 50)
    return window to window.query().copy(
        type = choice("type", directions + "all", "all"), category = filterText("category"), tag = filterText("tag"),
        account = filterText("account"), keyword = filterText("keyword"), minAmount = min, maxAmount = max,
        limit = limit, offset = bounded("offset", 0, 0, Int.MAX_VALUE - limit),
    )
}

internal fun JsonObject.reconciliationWindow(today: LocalDate): Window {
    fields(*rangeKeys, "book")
    return window(90, today)
}
