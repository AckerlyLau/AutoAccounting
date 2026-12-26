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

import net.ankio.auto.R
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.ui.screen.billeditor.BillEditorState
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import net.ankio.auto.adapter.AppAdapterManager
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.refund.RefundMatchDecision
import org.ezbook.server.refund.RefundTier
import net.ankio.auto.ui.api.ComposeSheetDialog
import net.ankio.auto.ui.screen.billselect.BillSelector
import net.ankio.auto.ui.screen.billselect.BillSelectorState
import org.ezbook.server.constant.BillAction
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BookBillModel

/**
 * 账单选择弹窗（Compose 内容）；API 与旧版一致：
 * 确认时把选择结果写回 [setSelectedBills] 传入的列表，然后回调。
 */
class BillSelectorDialog internal constructor(context: Context) : ComposeSheetDialog(context) {
    private var selectedBills: MutableList<String> = mutableListOf()
    private var billType: BillAction = BillAction.SYNC_REIMBURSE_BILL
    private var callback: (() -> Unit)? = null
    var bookName: String = ""

    fun setSelectedBills(bills: MutableList<String>) = apply { selectedBills = bills }
    fun setBillType(type: BillAction, bookName: String) = apply { billType = type; this.bookName = bookName }
    fun setCallback(callback: () -> Unit) = apply { this.callback = callback }

    private var refund: BillInfoModel? = null
    private var decision: RefundMatchDecision? = null

    private var onRefund: ((String, BookBillModel?) -> Unit)? = null
    fun setRefund(
        bill: BillInfoModel, result: RefundMatchDecision?,
        onSelected: ((String, BookBillModel?) -> Unit)? = null,
    ) = apply {
        onRefund = onSelected
        refund = bill
        decision = result
    }

    private var queryBinding: String? = null
    private var fingerprints = emptyMap<String, String>()

    /** A preexisting ID is not a fresh selection, even when another ledger uses the same ID. */
    internal fun setBoundRefund(editor: BillEditorState, binding: String) = apply {
        val input = editor.refundInput
        queryBinding = binding
        if (editor.selectionBinding != binding || editor.selectionFingerprint.isBlank()) selectedBills.clear()
        setRefund(editor.bill.copy(), editor.recommendationFor(binding)) { id, expense ->
            if (editor.refundInput != input || !editor.canMatch || binding != PrefManager.refundBinding() ||
                id.isNotBlank() && (expense == null || id !in fingerprints)) {
                ToastUtils.warn(R.string.yimu_refund_reselect)
            } else {
                editor.chooseRefund(id, expense, binding, fingerprints[id].orEmpty())
            }
        }
    }

    private suspend fun fetch(): List<BookBillModel> {
        val input = refund ?: return AppAdapterManager.adapter().syncWaitBills(billType, bookName).bills
        val config = PrefManager.refundConfig() ?: return emptyList()
        val binding = config.bindingLabel()
        if (queryBinding != null && binding != queryBinding) return emptyList()
        val rows = decision?.candidates?.takeIf { it.isNotEmpty() }
            ?: YiMuMcpAPI.refundCandidates(input, config)
        if (binding != PrefManager.refundBinding()) {
            ToastUtils.warn(R.string.yimu_refund_reselect)
            return emptyList()
        }
        // Compute from the original expense before reducing it to display fields.
        fingerprints = rows.associate { it.remoteId to YiMuMcpAPI.refundFingerprint(it) }
        return rows.map { row ->
            BookBillModel().apply {
                remoteId = row.remoteId
                money = row.money
                time = row.time
                remark = row.remark
                category = listOf(row.category, row.subCategory).filter(String::isNotEmpty).joinToString("-")
            }
        }
    }

    @Composable
    override fun Content() {
        val state = remember {
            val preferred = decision?.takeUnless { it.tier == RefundTier.LOW }
            BillSelectorState(billType == BillAction.SYNC_REIMBURSE_BILL, selectedBills,
                preferred?.matchedCandidate?.remoteId, preferred?.reason.orEmpty()) { fetch() }
        }
        LaunchedEffect(state) { state.refresh() }
        BillSelector(state) {
            if (queryBinding != null && (state.loading || !state.interacted)) {
                dismiss()
                return@BillSelector
            }
            selectedBills.clear(); selectedBills.addAll(it)
            val id = selectedBills.firstOrNull().orEmpty()
            onRefund?.invoke(id, state.bills.firstOrNull { row -> row.remoteId == id })
            callback?.invoke(); dismiss()
        }
    }
}

/** 待选账单的同步类型（与 Hook 端上传使用的类型一致） */
internal fun selectorHashKey(type: BillAction): String =
    if (type == BillAction.SYNC_RECENT_EXPENSE_BILL) Setting.HASH_BILL else Setting.HASH_BAOXIAO_BILL
