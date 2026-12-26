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

package net.ankio.auto.ui.dialog

import android.content.Context
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.tools.runCatchingExceptCancel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.yimu.RemoteBillRef
import net.ankio.auto.App
import net.ankio.auto.R
import net.ankio.auto.http.api.AssetsAPI
import net.ankio.auto.http.api.AssetsMapAPI
import net.ankio.auto.http.api.BookNameAPI
import net.ankio.auto.http.api.CategoryRuleAPI
import net.ankio.auto.http.api.RuleManageAPI
import net.ankio.auto.ui.api.BaseSheetDialog
import net.ankio.auto.ui.api.ComposeSheetDialog
import net.ankio.auto.ui.screen.billeditor.AccountLayout
import net.ankio.auto.ui.screen.billeditor.BillEditor
import net.ankio.auto.ui.screen.billeditor.BillEditorFeatures
import net.ankio.auto.ui.screen.billeditor.BillEditorHost
import net.ankio.auto.ui.screen.billeditor.BillEditorLogic
import net.ankio.auto.ui.screen.billeditor.BillEditorState
import net.ankio.auto.ui.screen.common.UrlIcon
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.DateUtils
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.constant.BillAction
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.Currency
import org.ezbook.server.db.model.BillInfoModel

/** 账单编辑弹窗（Compose 内容）；API 与旧版一致，悬浮窗与页面共用 */
class BillEditorDialog internal constructor(context: Context) : ComposeSheetDialog(context), BillEditorHost {
    private var remote: RemoteBillRef? = null
    private var updating = false
    private var billInfoModel: BillInfoModel? = null
    private var onCancelClick: ((BillInfoModel) -> Unit)? = null
    private var onConfirmClick: ((BillInfoModel) -> Unit)? = null
    private var state: BillEditorState? = null

    fun setBillInfo(billInfo: BillInfoModel) = apply {
        val editor = state
        if (editor != null && editor.bill.id != billInfo.id) return@apply
        billInfoModel = billInfo
        editor?.reload(billInfo)
    }
    fun setOnCancel(callback: (BillInfoModel) -> Unit) = apply { onCancelClick = callback }
    fun setOnConfirm(callback: (BillInfoModel) -> Unit) = apply { onConfirmClick = callback }

    private fun features() = BillEditorFeatures(
        yiMu = remote == null && PrefManager.usesYiMuLedger() && PrefManager.yimuMcpSilentWrite,
        assetManage = PrefManager.featureAssetManage, debt = PrefManager.featureDebt, reimbursement = PrefManager.featureReimbursement,
        fee = PrefManager.featureFee, multiCurrency = PrefManager.featureMultiCurrency, tag = PrefManager.featureTag,
        flagNotCount = PrefManager.billFlagNotCount, flagNotBudget = PrefManager.billFlagNotBudget, showRuleName = PrefManager.showRuleName,
    ).let { features ->
        if (remote?.remoteOnly == true) features.copy(
            remoteOnly = true, fee = false, multiCurrency = false, flagNotCount = false, flagNotBudget = false,
            showRuleName = false,
        ) else features
    }

    @Composable
    override fun Content() {
        val bill = billInfoModel ?: return
        val s = remember(bill.id) {
            BillEditorState(bill, features(), PrefManager.rememberCategory, PrefManager.autoAssetMapping).also { state = it }
        }
        LaunchedEffect(s) { refreshEvent.collect { s.reload() } }
        LaunchedEffect(s, s.refundInput) {
            if (!s.beginMatch() || !s.canMatch || !PrefManager.yimuRefundAiEnabled ||
                !bill.money.isFinite() || bill.money <= 0) return@LaunchedEffect
            val snapshot = bill.copy()
            s.matching = true
            try {
                delay(350)
                val result = runCatchingExceptCancel { YiMuMcpAPI.matchRefund(snapshot, PrefManager.yimuConfig()) }
                result.getOrNull()?.let { s.recommend(snapshot, it) }
            } finally {
                s.matching = false
            }
        }
        val suggestions by produceState(emptyList<String>(), s.bill.type) {
            val wanted = when (s.bill.type) {
                BillType.ExpendLending, BillType.IncomeRepayment -> AssetsType.BORROWER
                BillType.ExpendRepayment, BillType.IncomeLending -> AssetsType.CREDITOR
                else -> null
            }
            value = if (wanted == null) emptyList() else runCatching { AssetsAPI.list().filter { it.type == wanted }.map { it.name } }.getOrDefault(emptyList())
        }
        val currencyName = runCatching { Currency.valueOf(s.bill.currencyCode()).name(ctx) }.getOrDefault(s.bill.currencyCode())
        BillEditor(s, this, suggestions, currencyName, BillTool.getConversionText(s.bill.also { s.version })) {
            val icon by produceState<String?>(null, s.bill.bookName) { value = runCatching { BookNameAPI.getBook(s.bill.bookName).icon }.getOrNull() }
            UrlIcon(icon, R.drawable.default_book, Modifier.size(28.dp))
        }
    }

    private fun edit(block: BillInfoModel.() -> Unit) { state?.edit(block) }

    override fun pickBook() {
        BaseSheetDialog.create<BookSelectorDialog>(ctx).setCurrent(billInfoModel?.bookName.orEmpty()).setCallback { book, _ -> edit { bookName = book.name } }.show()
    }

    override fun pickCategory() {
        val bill = billInfoModel ?: return
        BaseSheetDialog.create<CategorySelectorDialog>(ctx).setBookName(bill.bookName).setType(BillTool.getType(bill.type))
            .setOnTypeChanged { t -> state?.setMainType(t) }
            .setCallback { parent, child -> edit { cateName = BillTool.getCateName(parent?.name ?: "", child?.name) } }.show()
    }

    override fun pickTime() {
        val bill = billInfoModel ?: return
        BaseSheetDialog.create<DateTimePickerDialog>(ctx).setDateTimeFromMillis(bill.time)
            .setOnDateTimeSelected { y, mo, d, h, mi -> edit { time = DateUtils.getTime(y, mo, d, h, mi, 0) } }.show()
    }

    override fun pickTags() {
        val bill = billInfoModel ?: return
        BaseSheetDialog.create<TagSelectorDialog>(ctx).setSelectedTags(bill.getTagList()).setCallback { edit { setTagList(it) } }.show()
    }

    override fun pickCurrency() {
        val bill = billInfoModel ?: return
        BaseSheetDialog.create<CurrencySelectorDialog>(ctx).setSingleSelectMode(true).setBaseCurrency(PrefManager.baseCurrency)
            .setFilterCodes(PrefManager.getSelectedCurrencySet()).setSelectedCodes(setOf(bill.currencyCode()))
            .setCallback { models -> models.firstOrNull()?.let { m -> edit { currency = m.toJson() } } }.show()
    }

    override fun pickAsset(first: Boolean) {
        BaseSheetDialog.create<AssetsSelectorDialog>(ctx).setFilter(listOf(AssetsType.NORMAL, AssetsType.CREDIT))
            .setCurrent(billInfoModel?.let { if (first) it.accountNameFrom else it.accountNameTo }.orEmpty())
            .setCallback { a -> state?.setAccount(first, a.name) }.show()
    }

    override fun pickBills() {
        val bill = billInfoModel ?: return
        val selected = BillEditorLogic.chosenBills(bill).toMutableList()
        val action = if (bill.type == BillType.IncomeReimbursement) BillAction.SYNC_REIMBURSE_BILL else BillAction.SYNC_RECENT_EXPENSE_BILL
        BaseSheetDialog.create<BillSelectorDialog>(ctx).setSelectedBills(selected).setBillType(action, bill.bookName)
            .apply {
                val editor = state
                if (editor != null && editor.canMatch) {
                    val input = editor.refundInput
                    setRefund(bill.copy(), editor.refund) { id, summary ->
                        if (editor.refundInput == input) editor.chooseRefund(id, summary)
                    }
                } else setCallback { edit { extendData = selected.joinToString(", ") } }
            }.show()
    }

    override fun disableRule() {
        val bill = billInfoModel ?: return
        BaseSheetDialog.create<BottomSheetDialogBuilder>(ctx).setTitleInt(R.string.disable_rule_title)
            .setMessage(ctx.getString(R.string.disable_rule_message, bill.ruleName))
            .setPositiveButton(R.string.sure_msg) { _, _ ->
                launch {
                    runCatching {
                        val rule = RuleManageAPI.list("", "", "", 1, 1, BillEditorLogic.ruleSearchKey(bill.ruleName)).firstOrNull()
                        if (rule == null) { ToastUtils.error(R.string.rule_not_found); return@launch }
                        rule.enabled = false
                        RuleManageAPI.put(rule)
                        ToastUtils.info(R.string.rule_disabled_successfully)
                        state?.ruleDisabled = true
                    }.onFailure { ToastUtils.error(R.string.rule_disable_failed) }
                }
            }.setNegativeButton(R.string.cancel_msg, null).show()
    }

    override fun cancel() {
        val bill = billInfoModel ?: return
        dismiss()
        onCancelClick?.invoke(bill)
    }

    override fun confirm() {
        val s = state ?: return
        val bill = s.bill
        if (!validAmount(bill)) return
        val link = remote
        if (link?.remoteOnly == true) {
            saveRemote(bill, link)
            return
        }
        if (bill.id < 0 || link != null && !PrefManager.usesYiMuLedger()) {
            ToastUtils.warn(R.string.yimu_edit_changed)
            return
        }
        s.prepareSave()
        PrefManager.rememberCategory = s.rememberCategory
        PrefManager.autoAssetMapping = s.rememberAsset
        if (s.shouldRememberCategory()) BillEditorLogic.autoCategoryRule(bill)?.let { rule ->
            App.launchIO { runCatching { CategoryRuleAPI.put(rule); ToastUtils.info(ctx.getString(R.string.remember_category_success, bill.cateName)) } }
        }
        if (s.rememberAsset) {
            val pairs = BillEditorLogic.assetMapPairs(bill)
            if (pairs.isNotEmpty()) App.launchIO {
                pairs.forEach { (raw, new) ->
                    val m = AssetsMapAPI.getByName(raw) ?: return@forEach
                    if (m.mapName != new) { m.mapName = new; runCatching { AssetsMapAPI.put(m) } }
                }
            }
        }
        BillTool.saveBill(bill, refundMatchId = s.refund?.matchId ?: 0L, link = link) {
            onConfirmClick?.invoke(bill)
        }
        dismiss()
    }

    private fun validAmount(bill: BillInfoModel): Boolean {
        if (bill.money.isFinite() && bill.money > 0) return true
        ToastUtils.error(R.string.bill_positive_amount)
        return false
    }

    private fun saveRemote(bill: BillInfoModel, link: RemoteBillRef) {
        if (updating || !validAmount(bill)) return
        if (!PrefManager.usesYiMuLedger()) {
            ToastUtils.warn(R.string.yimu_edit_changed)
            return
        }
        if (bill.type != BillType.Expend && bill.type != BillType.Income) {
            ToastUtils.warn(R.string.yimu_edit_unsupported)
            return
        }
        updating = true
        val snapshot = bill.copy()
        val config = PrefManager.yimuConfig()
        App.launch {
            val result = runCatchingExceptCancel {
                YiMuMcpAPI.updateRemoteOnlyBill(config, link.remoteId, snapshot, link.initialTags)
            }
            updating = false
            val failure = result.exceptionOrNull()
            when {
                failure == null -> ToastUtils.info(R.string.yimu_edit_saved)
                (failure as? McpException)?.toolFailure == McpException.ToolFailure.NOT_FOUND ->
                    ToastUtils.warn(R.string.yimu_edit_gone)
                else -> {
                    ToastUtils.error(R.string.yimu_edit_failed)
                    return@launch
                }
            }
            dismiss()
            onConfirmClick?.invoke(snapshot)
        }
    }

    companion object {
        fun showLedgerBill(
            context: Context, bill: BillInfoModel, link: RemoteBillRef?, onConfirm: (BillInfoModel) -> Unit,
        ) {
            if (bill.id < 0 && link?.remoteOnly != true) {
                ToastUtils.warn(R.string.yimu_edit_changed)
                return
            }
            if (link?.remoteOnly == true && bill.type != BillType.Income && bill.type != BillType.Expend) {
                ToastUtils.warn(R.string.yimu_edit_unsupported)
                return
            }
            // 编辑投影的独立副本，取消、拒绝和网络失败均不修改列表。
            // 在生成出站快照前补回仅用于本地保存的元数据，确保回执校验与入库版本一致。
            val source = link?.localSnapshot
            val editing = when {
                source != null -> bill.copy(app = source.app, auto = source.auto, currency = source.currency)
                link != null -> bill.copy()
                else -> bill
            }
            BaseSheetDialog.create<BillEditorDialog>(context)
                .apply { remote = link }
                .setBillInfo(editing)
                .setOnConfirm(onConfirm)
                .show()
        }

        val refreshEvent = MutableSharedFlow<Boolean>(replay = 1)
        fun notifyRefresh() { refreshEvent.tryEmit(true) }
    }
}
