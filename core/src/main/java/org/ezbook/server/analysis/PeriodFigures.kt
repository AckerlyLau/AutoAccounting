package org.ezbook.server.analysis

import org.ezbook.server.constant.BillType
import org.ezbook.server.db.Db
import org.ezbook.server.db.dao.AmountRow
import org.ezbook.server.db.model.BillSummaryModel
import org.ezbook.server.db.model.CategoryStatsModel
import org.ezbook.server.db.model.ShopStatsModel
import org.ezbook.server.db.model.removeParent
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.projectAmount
import org.ezbook.server.tools.roundAmount

/** 月卡、图表和摘要共用本币口径。退款冲减净支出，分布的分母仍为消费总额。 */
internal class PeriodFigures(rows: List<AmountRow>, val base: String) {
    val totalTransactions = rows.size
    var missingRateCount = 0
        private set
    val bills = rows.mapNotNull { row ->
        if ((row.flag and 1) != 0) return@mapNotNull null
        val amount = projectAmount(row.money, row.currency, base)
        if (amount == null) {
            missingRateCount++
            return@mapNotNull null
        }
        BillSummaryModel(row.time, row.type, amount, row.cateName, row.shopName, row.shopItem)
    }
    val expenses by lazy { bills.filter { it.type == BillType.Expend } }
    val grossExpense = bills.sumOf { if (it.type == BillType.Expend) it.money else 0.0 }.roundAmount()
    val refund = bills.sumOf { if (it.type == BillType.IncomeRefund) it.money else 0.0 }.roundAmount()
    val expense = (grossExpense - refund).roundAmount()
    val income = bills.sumOf { if (it.type == BillType.Income) it.money else 0.0 }.roundAmount()

    fun categories(type: BillType) = bills.filter { it.type == type }.groupBy { it.cateName.removeParent() }
        .map { (name, values) -> CategoryStatsModel(name, values.sumOf { it.money }.roundAmount(), values.size) }
        .sortedByDescending { it.amount }

    fun shops() = expenses.groupBy { it.shopName }
        .map { (name, values) -> ShopStatsModel(name, values.sumOf { it.money }.roundAmount(), values.size) }
        .sortedByDescending { it.amount }.take(20)

    companion object {
        suspend fun load(start: Long, end: Long, base: String? = null): PeriodFigures {
            require(start <= end)
            val target = base ?: SettingUtils.baseCurrency()
            return PeriodFigures(Db.get().billInfoDao().amountRows(start, end), target)
        }
    }
}
