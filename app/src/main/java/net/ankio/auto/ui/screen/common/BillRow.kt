/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.auto.ui.screen.common

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.DateUtils
import net.ankio.auto.utils.PrefManager
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel

/** 账单行展示所需的偏好（便于测试） */
data class BillRowPrefs(
    val assetManage: Boolean = PrefManager.featureAssetManage,
    val baseCurrency: String = PrefManager.baseCurrency,
    val flagNotCount: Boolean = PrefManager.billFlagNotCount,
    val flagNotBudget: Boolean = PrefManager.billFlagNotBudget,
    val showMore: Boolean = PrefManager.autoGroup,
    val multiCurrency: Boolean = PrefManager.featureMultiCurrency,
    val expenseRed: Boolean = PrefManager.isExpenseRed,
)

/** 账单行的纯展示数据，替代 BillItemAdapter.onBindViewHolder 中的分支 */
data class BillRowData(
    val category: String,
    /** 保留原分类名，未命名时由账单类型选择图标。 */
    val categoryIconName: String,
    val fromAccount: String?,
    val toAccount: String?,
    val sign: String,
    val amount: String,
    val currencySuffix: String,
    val colorType: BillType,
    val time: String,
    val book: String?,
    /** <0 手续费，>0 优惠 */
    val fee: Double,
    val flagNotCount: Boolean,
    val flagNotBudget: Boolean,
    val tags: List<String>,
    val conversion: String?,
)

// 旧币种字段可能是代码或序列化对象。格式损坏时也不能把原文当作代码显示。
internal fun BillInfoModel.displayCurrencyCode(): String =
    currencyCode().takeIf { code -> code.length in 2..8 && code.all(Char::isLetter) }.orEmpty()

fun billRowData(
    bill: BillInfoModel,
    prefs: BillRowPrefs,
    defaultBookName: String,
    time: String,
    str: (Int, Array<out Any>) -> String,
): BillRowData {
    fun s(id: Int, vararg a: Any) = str(id, a)
    val transfer = bill.type in setOf(BillType.ExpendLending, BillType.ExpendRepayment, BillType.IncomeLending, BillType.IncomeRepayment, BillType.Transfer)
    val name = bill.cateName.ifBlank { s(R.string.bill_uncategorized) }
    val category = when (bill.type) {
        BillType.Expend, BillType.Income -> name
        BillType.ExpendReimbursement, BillType.IncomeReimbursement -> s(R.string.income_reimbursement_info, name)
        BillType.IncomeRefund -> s(R.string.income_refund_info, name)
        BillType.ExpendLending -> s(R.string.expend_lending)
        BillType.ExpendRepayment -> s(R.string.expend_repayment_info)
        BillType.IncomeLending -> s(R.string.income_lending)
        BillType.IncomeRepayment -> s(R.string.income_repayment_info)
        BillType.Transfer -> s(R.string.float_transfer)
    }
    val t = BillTool.getType(bill.type)
    val sign = when (t) { BillType.Expend -> "- "; BillType.Income -> "+ "; else -> "" }
    val cur = bill.displayCurrencyCode().takeIf { it != prefs.baseCurrency }
    return BillRowData(
        category = category,
        categoryIconName = bill.cateName,
        fromAccount = bill.accountNameFrom.takeIf { prefs.assetManage },
        toAccount = bill.accountNameTo.takeIf { prefs.assetManage && transfer },
        sign = sign,
        amount = BillTool.formatAmount(bill.money),
        currencySuffix = if (cur.isNullOrEmpty()) "" else " $cur",
        colorType = t,
        time = time,
        book = bill.bookName.takeIf { it.isNotEmpty() && it != defaultBookName },
        fee = bill.fee,
        flagNotCount = prefs.flagNotCount && bill.hasFlag(BillInfoModel.FLAG_NOT_COUNT),
        flagNotBudget = prefs.flagNotBudget && bill.hasFlag(BillInfoModel.FLAG_NOT_BUDGET),
        tags = bill.getTagList(),
        conversion = if (!prefs.multiCurrency) null else bill.currencyModel().let { m ->
            if (cur.isNullOrEmpty() || m.rate <= 0) null
            else "≈ ${BillTool.formatAmount(bill.money * m.rate)} ${prefs.baseCurrency}"
        },
    )
}

object BillRowTags {
    fun row(id: Long) = "bill_row_$id"
    fun more(id: Long) = "bill_more_$id"
    fun icon(id: Long) = "bill_icon_$id"
    fun pending(id: Long) = "bill.pending.row:$id"
}

/** 与 BillTool.getColor 一致，但不直接读偏好 */
fun billColorRes(t: BillType, expenseRed: Boolean): Int = when (t) {
    BillType.Expend -> if (expenseRed) R.color.danger else R.color.success
    BillType.Income -> if (expenseRed) R.color.success else R.color.danger
    BillType.Transfer -> R.color.info
    else -> R.color.danger
}

@Composable
private fun Label(text: String, bg: Color, fg: Color) {
    ThemeText(text, AnkioTheme.design.type.caption, fg,
        Modifier.clip(RoundedCornerShape(6.dp)).background(bg).padding(horizontal = 6.dp, vertical = 1.dp))
}

/**
 * 无独立操作的账单行不注册手势，整卡点选和多选由外层处理。
 * [detailed] 用于没有日期分组的缓冲区和对比卡，保留完整日期、识别信息及原始账户线索。
 */
@Composable
fun BillRow(
    bill: BillInfoModel,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    onMore: (() -> Unit)? = null,
    prefs: BillRowPrefs = BillRowPrefs(),
    container: Boolean = true,
    detailed: Boolean = false,
    rowTag: String = BillRowTags.row(bill.id),
) {
    @Composable fun Content() = BillRowContent(bill, onClick, onLongClick, onMore, prefs, detailed, rowTag)
    if (container) DesignCard { Content() } else Content()
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BillRowContent(
    bill: BillInfoModel,
    onClick: (() -> Unit)?,
    onLongClick: (() -> Unit)?,
    onMore: (() -> Unit)?,
    prefs: BillRowPrefs,
    detailed: Boolean,
    rowTag: String,
) {
    val ctx = LocalContext.current
    val ds = AnkioTheme.design
    val d = billRowData(
        bill,
        if (detailed) prefs.copy(assetManage = true, flagNotCount = true, flagNotBudget = true) else prefs,
        if (detailed) "" else stringResource(R.string.setting_default_book),
        DateUtils.stampToDate(bill.time, if (detailed) "yyyy-MM-dd HH:mm" else "HH:mm"),
    ) { id, args -> ctx.getString(id, *args) }
    val gestures = if (onClick == null) Modifier else Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)
    Row(
        Modifier.fillMaxWidth().testTag(rowTag).then(gestures).padding(horizontal = ds.dimens.cardPadding, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(ds.dimens.rowAvatar).clip(RoundedCornerShape(ds.dimens.rowAvatarRadius)).background(ds.colors.accentSoft),
            contentAlignment = Alignment.Center,
        ) {
            CategoryIconByName(
                name = d.categoryIconName, modifier = Modifier.size(26.dp).testTag(BillRowTags.icon(bill.id)),
                type = BillTool.getType(bill.type).name, billType = bill.type, bookName = bill.bookName,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            // 金额与分类放不下时自然换行，副行和标签仍可使用整列宽度。
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ThemeText(d.category, ds.type.rowTitle, ds.colors.text, maxLines = if (detailed) Int.MAX_VALUE else 1,
                    overflow = TextOverflow.Ellipsis)
                ThemeText(
                    stringResource(R.string.bill_amount_format, d.sign.trim(), d.amount, d.currencySuffix),
                    ds.type.amount.copy(textAlign = TextAlign.End), colorResource(billColorRes(d.colorType, prefs.expenseRed)),
                    Modifier.weight(1f),
                )
            }
            val accounts = listOfNotNull(d.fromAccount, d.toAccount).filter(String::isNotBlank).joinToString(" → ")
            val sub = listOf(accounts, d.time, bill.remark).filter(String::isNotBlank).joinToString(" · ")
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (bill.auto) ThemeIcon(Icons.Filled.Bolt, null, tint = ds.colors.accent, modifier = Modifier.size(12.dp))
                ThemeText(sub, ds.type.rowSub, ds.colors.muted, maxLines = if (detailed) Int.MAX_VALUE else 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                ThemeIcon(
                    when (bill.state) { BillState.Synced -> R.drawable.ic_sync; BillState.Wait2Edit -> R.drawable.icon_edit; else -> R.drawable.ic_no_sync },
                    null, tint = ds.colors.muted, modifier = Modifier.size(12.dp),
                )
            }
            if (detailed) {
                val merchant = listOf(bill.shopName, bill.shopItem).filter { it.isNotBlank() && it != bill.remark }.distinct()
                if (merchant.isNotEmpty()) ThemeText(merchant.joinToString(" · "), ds.type.rowSub, ds.colors.text)
            }
            val info = if (detailed) listOf(bill.channel, bill.ruleName).filter(String::isNotBlank).distinct() else emptyList()
            if (d.book != null || d.fee != 0.0 || d.flagNotCount || d.flagNotBudget || d.tags.isNotEmpty() || d.conversion != null || info.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    d.conversion?.let { Label(it, ds.colors.bg, ds.colors.muted) }
                    d.book?.let { Label(it, ds.colors.accentSoft, ds.colors.accent) }
                    if (d.fee < 0) Label(stringResource(R.string.bill_fee_label, BillTool.formatAmount(kotlin.math.abs(d.fee))), ds.colors.dangerSoft, ds.colors.danger)
                    if (d.fee > 0) Label(stringResource(R.string.bill_discount_label, BillTool.formatAmount(d.fee)), ds.colors.successSoft, ds.colors.success)
                    if (d.flagNotCount) Label(stringResource(R.string.bill_flag_not_count), ds.colors.bg, ds.colors.muted)
                    if (d.flagNotBudget) Label(stringResource(R.string.bill_flag_not_budget), ds.colors.bg, ds.colors.muted)
                    d.tags.forEach { Label(it, ds.colors.accentSoft, ds.colors.accent) }
                    info.forEach { Label(it, ds.colors.bg, ds.colors.muted) }
                }
            }
        }
        if (onMore != null && prefs.showMore) {
            ThemeIconButton(onClick = onMore, modifier = Modifier.size(32.dp).testTag(BillRowTags.more(bill.id))) {
                ThemeIcon(Icons.Filled.MoreHoriz, stringResource(R.string.a11y_more), tint = AnkioTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
