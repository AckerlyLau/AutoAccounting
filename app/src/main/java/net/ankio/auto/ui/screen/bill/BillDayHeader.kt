package net.ankio.auto.ui.screen.bill

import net.ankio.auto.utils.PrefManager
import net.ankio.auto.utils.BillTool
import org.ezbook.server.db.model.baseAmountOrNull
import org.ezbook.server.constant.BillType

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.db.model.BillInfoModel
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import java.time.LocalDate

/** 日期分组标题（设计稿：「今天 · -¥32.00」）：相对日期 + 当日净收支 */
object BillDayHeader {
    enum class Day { TODAY, YESTERDAY, OTHER }

    fun dayOf(date: String, today: LocalDate = LocalDate.now()): Day =
        when (runCatching { LocalDate.parse(date) }.getOrNull()) {
            today -> Day.TODAY
            today.minusDays(1) -> Day.YESTERDAY
            else -> Day.OTHER
        }

    /** 当日净额：收入为正、支出为负；转账与「不计收支」不计入 */
    fun net(bills: List<BillInfoModel>, base: String? = null): BigDecimal = bills.fold(BigDecimal.ZERO) { acc, b ->
        if (!b.money.isFinite() || b.hasFlag(BillInfoModel.FLAG_NOT_COUNT)) return@fold acc
        val amount = if (base == null) b.baseAmountOrNull() else b.baseAmountOrNull(base)
        val v = BigDecimal.valueOf(amount ?: return@fold acc).abs()
        when (b.type) {
            BillType.Expend, BillType.ExpendReimbursement -> acc - v
            BillType.Income, BillType.IncomeRefund, BillType.IncomeReimbursement -> acc + v
            else -> acc
        }
    }.setScale(2, RoundingMode.HALF_UP)

    fun format(net: BigDecimal, symbol: String = "¥"): String {
        val s = DecimalFormat("#,##0.00").format(net.abs())
        return when (net.signum()) { -1 -> "-$symbol$s"; 1 -> "+$symbol$s"; else -> "$symbol$s" }
    }

    fun tag(date: String) = "bill:dayHeader:$date"
}

@Composable
fun BillDayHeaderRow(date: String, bills: List<BillInfoModel>) {
    val d = AnkioTheme.design
    val base = PrefManager.baseCurrency
    val label = when (BillDayHeader.dayOf(date)) {
        BillDayHeader.Day.TODAY -> stringResource(R.string.bill_day_today)
        BillDayHeader.Day.YESTERDAY -> stringResource(R.string.bill_day_yesterday)
        BillDayHeader.Day.OTHER -> date
    }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp, start = 4.dp, end = 4.dp).testTag(BillDayHeader.tag(date)),
        verticalAlignment = Alignment.CenterVertically) {
        ThemeText(label, d.type.sectionLabel, d.colors.muted, modifier = Modifier.weight(1f))
        if (bills.any { !it.hasFlag(BillInfoModel.FLAG_NOT_COUNT) && it.baseAmountOrNull(base) == null }) {
            ThemeText(stringResource(R.string.rates_missing), d.type.rowSub, d.colors.muted, modifier = Modifier.weight(2f))
        }
        ThemeText(BillDayHeader.format(BillDayHeader.net(bills, base), BillTool.currencySymbol(base)), d.type.sectionLabel, d.colors.muted)
    }
}
