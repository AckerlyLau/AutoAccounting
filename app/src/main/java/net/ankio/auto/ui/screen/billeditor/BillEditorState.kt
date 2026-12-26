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

package net.ankio.auto.ui.screen.billeditor

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.utils.BillTool
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.BookBillModel
import org.ezbook.server.refund.RefundDetector
import org.ezbook.server.refund.RefundMatchDecision
import org.ezbook.server.refund.RefundTier

/**
 * 编辑独立草稿。父账单合并时按识别输入核对选择，每次修改递增 [version] 触发重组。
 */
class BillEditorState(bill: BillInfoModel, val features: BillEditorFeatures, rememberCategory: Boolean, rememberAsset: Boolean) {
    var bill = bill.copy()
        private set

    // 匹配只依赖这些识别字段。备注、分类和标签编辑不应打断在途匹配。
    data class RefundInput(
        val type: BillType, val money: Double, val time: Long, val from: String,
        val to: String, val shop: String, val item: String,
    )
    private fun BillInfoModel.matchInput() = RefundInput(
        type, money, time, accountNameFrom, accountNameTo, shopName, shopItem,
    )

    val refundInput: RefundInput get() {
        version
        return bill.matchInput()
    }

    var version by mutableIntStateOf(0); private set
    var rememberCategory by mutableStateOf(rememberCategory)
    var rememberAsset by mutableStateOf(rememberAsset)
    /** 金额/手续费输入框文本（允许中间态如 "12."） */
    var amountText by mutableStateOf(fmt(bill.money)); private set
    var feeText by mutableStateOf(if (bill.fee == 0.0) "" else fmt(bill.fee)); private set
    val initialCateName: String = bill.cateName
    /** 已禁用规则后隐藏关闭按钮 */
    var ruleDisabled by mutableStateOf(false)

    var refund by mutableStateOf<RefundMatchDecision?>(null)
        private set
    // 缓存的推荐与最终采纳的选择分开。旧账单的 extendData 只能用于展示，不能签发选择来源。
    private var recommendationBinding: String? = null
    var selectionBinding: String? = null
        private set
    var selectionFingerprint: String = ""
        private set
    val refundMatchId: Long get() = refund?.takeIf {
        selectionBinding != null && recommendationBinding == selectionBinding &&
            it.matchedCandidate?.remoteId == bill.extendData
    }?.matchId ?: 0L

    fun recommendationFor(binding: String) =
        refund?.takeIf { recommendationBinding == binding && matchInput == refundInput }

    private fun resetSelection() {
        selectionBinding = null
        selectionFingerprint = ""
        recommendationBinding = null
        selectedRefund = null
        autoLinked = null
        manualExpense = null
        refund = null
    }

    var matching by mutableStateOf(false)
    private var matchInput = bill.matchInput()
    // null 表示未选，空字符串表示用户已经明确解绑。独立于可能被合并替换的账单对象。
    private var selectedRefund: String? = bill.extendData.takeIf { it.isNotBlank() }
    val chosenByUser get() = selectedRefund != null
    var manualExpense by mutableStateOf<BookBillModel?>(null)
        private set
    private var autoLinked: String? = null
    private var saving = false
    val canMatch get() = features.yiMu && (RefundDetector.isRefundSignal(bill) ||
        bill.type == BillType.Income && (refund != null || bill.extendData.isNotBlank()))

    fun beginMatch(): Boolean {
        val input = refundInput
        if (saving || chosenByUser && matchInput == input) return false
        if (autoLinked == bill.extendData || chosenByUser && matchInput != input && features.yiMu &&
            matchInput.type in listOf(BillType.IncomeRefund, BillType.Income)) {
            edit { extendData = "" }
        }
        matchInput = input
        resetSelection()
        matching = false
        return true
    }

    fun recommend(snapshot: BillInfoModel, result: RefundMatchDecision, selectionBinding: String? = null) {
        if (saving || chosenByUser || !features.yiMu || !RefundDetector.isRefundSignal(snapshot) ||
            snapshot.id != bill.id || snapshot.matchInput() != refundInput) return
        refund = result
        recommendationBinding = selectionBinding
        if (result.tier == RefundTier.HIGH && bill.extendData.isBlank()) {
            val row = result.matchedCandidate ?: return
            autoLinked = row.remoteId
            this.selectionBinding = selectionBinding
            selectionFingerprint = YiMuMcpAPI.refundFingerprint(row)
            edit { extendData = row.remoteId }
        }
    }

    fun chooseRefund(
        id: String, expense: BookBillModel? = null, selectionBinding: String? = null,
        selectionFingerprint: String = "",
    ) {
        if (saving) return
        if (recommendationBinding != selectionBinding || matchInput != refundInput) resetSelection()
        this.selectionBinding = selectionBinding?.takeIf { id.isNotBlank() }
        this.selectionFingerprint = if (id.isBlank()) "" else selectionFingerprint
        matchInput = refundInput
        selectedRefund = id
        manualExpense = expense?.takeIf { id.isNotBlank() && it.remoteId == id }
        matching = false
        autoLinked = null
        edit { extendData = id }
    }

    /** 保存被拒后保留草稿和解绑入口，强制下次选单重查，不得反复复用失效的推荐。 */
    fun requireReselection() {
        if (selectionBinding == null) return
        selectionFingerprint = ""
        recommendationBinding = null
        refund = null
        manualExpense = null
    }

    fun finishSave() { saving = false }

    fun prepareSave() {
        // 输入改变与确认可能发生在同一帧，不能只依赖下一次重组来清除过期选择。
        if (matchInput != refundInput) beginMatch()
        saving = true
        if (canMatch && bill.extendData.isNotBlank()) {
            bill.type = BillType.IncomeRefund
            matchInput = bill.matchInput()
        }
    }

    private fun fmt(d: Double) = if (d % 1.0 == 0.0) d.toLong().toString() else d.toString()

    fun touch() { version++ }
    inline fun edit(block: BillInfoModel.() -> Unit) { bill.block(); touch() }

    /** 外部（父账单编辑等）修改后同步输入框 */
    fun reload(source: BillInfoModel = bill) {
        val merged = source.copy()
        if (merged.id != bill.id) return
        val sameInput = merged.matchInput() == matchInput
        val linked = selectedRefund ?: autoLinked
        if (features.yiMu && linked != null && matchInput.type in listOf(BillType.IncomeRefund, BillType.Income)) {
            if (sameInput) merged.extendData = linked
            else if (merged.extendData == linked) merged.extendData = ""
        }
        bill = merged
        if (!sameInput) beginMatch()
        amountText = fmt(bill.money); feeText = if (bill.fee == 0.0) "" else fmt(bill.fee); touch()
    }

    val mainType: BillType get() = BillTool.getType(bill.type)

    private fun changeType(next: BillType) {
        if (features.yiMu && bill.type != next && (canMatch || next == BillType.IncomeRefund)) {
            bill.extendData = ""
            resetSelection()
        }
        edit { type = next }
    }
    fun setMainType(t: BillType) { if (t != mainType) changeType(t) }
    /** 再次点击已选子类型则回到主类型 */
    fun toggleSubType(t: BillType) = changeType(if (bill.type == t) BillTool.getType(t) else t)

    fun onAmount(t: String) {
        val value = if (t.isEmpty()) 0.0 else t.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 } ?: return
        amountText = t
        edit { money = value }
    }

    fun onFee(t: String) {
        val value = if (t.isEmpty() || t == "-") 0.0 else t.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return
        feeText = t
        edit { fee = value }
    }

    fun setFlag(flag: Int, on: Boolean) = edit { setFlag(flag, on) }
    fun setAccount(first: Boolean, name: String) = edit { BillEditorLogic.setAccount(this, first, name) }
    fun swap() = edit { BillEditorLogic.swap(this) }

    /** 确认时需要写入的"记住"副作用 */
    fun shouldRememberCategory() = rememberCategory && initialCateName != bill.cateName && !bill.needReCategory()
}
