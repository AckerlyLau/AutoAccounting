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
import net.ankio.auto.utils.BillTool
import org.ezbook.server.constant.BillType
import org.ezbook.server.refund.RefundMatchDecision
import org.ezbook.server.refund.RefundTier
import org.ezbook.server.refund.RefundDetector
import org.ezbook.server.db.model.BillInfoModel

/**
 * 账单编辑状态。BillInfoModel 由调用方持有并被就地修改（父账单联动依赖这一点），
 * 每次修改递增 [version] 触发重组。
 */
class BillEditorState(val bill: BillInfoModel, val features: BillEditorFeatures, rememberCategory: Boolean, rememberAsset: Boolean) {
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
    var matching by mutableStateOf(false)
    private var chosenByUser = bill.extendData.isNotBlank()
    private var autoLinked: String? = null
    private var saving = false
    val canMatch get() = features.yiMu && RefundDetector.isRefundSignal(bill)

    fun beginMatch() {
        if (saving) return
        if (autoLinked != null && autoLinked == bill.extendData) edit { extendData = "" }
        autoLinked = null
        refund = null
        matching = false
    }

    fun recommend(snapshot: BillInfoModel, result: RefundMatchDecision) {
        if (saving || !canMatch || snapshot != bill) return
        refund = result
        if (result.tier == RefundTier.HIGH && !chosenByUser && bill.extendData.isBlank()) {
            val id = result.matchedCandidate?.remoteId ?: return
            autoLinked = id
            edit { extendData = id }
        }
    }

    fun chooseRefund(id: String) {
        chosenByUser = true
        autoLinked = null
        edit { extendData = id }
    }

    fun prepareSave() {
        saving = true
        if (canMatch && bill.extendData.isNotBlank()) bill.type = BillType.IncomeRefund
    }


    private fun fmt(d: Double) = if (d % 1.0 == 0.0) d.toLong().toString() else d.toString()

    fun touch() { version++ }
    inline fun edit(block: BillInfoModel.() -> Unit) { bill.block(); touch() }

    /** 外部（父账单编辑等）修改后同步输入框 */
    fun reload() { amountText = fmt(bill.money); feeText = if (bill.fee == 0.0) "" else fmt(bill.fee); touch() }

    val mainType: BillType get() = BillTool.getType(bill.type)

    private fun changeType(next: BillType) {
        if (features.yiMu && bill.type != next && (canMatch || next == BillType.IncomeRefund)) {
            bill.extendData = ""
            chosenByUser = false
            autoLinked = null
            refund = null
        }
        edit { type = next }
    }
    fun setMainType(t: BillType) { if (t != mainType) changeType(t) }
    /** 再次点击已选子类型则回到主类型 */
    fun toggleSubType(t: BillType) = changeType(if (bill.type == t) BillTool.getType(t) else t)

    fun onAmount(t: String) { amountText = t; t.toDoubleOrNull()?.let { v -> edit { money = v } } ?: if (t.isEmpty()) edit { money = 0.0 } else Unit }
    fun onFee(t: String) { feeText = t; t.toDoubleOrNull()?.let { v -> edit { fee = v } } ?: if (t.isEmpty() || t == "-") edit { fee = 0.0 } else Unit }

    fun setFlag(flag: Int, on: Boolean) = edit { setFlag(flag, on) }
    fun setAccount(first: Boolean, name: String) = edit { BillEditorLogic.setAccount(this, first, name) }
    fun swap() = edit { BillEditorLogic.swap(this) }

    /** 确认时需要写入的"记住"副作用 */
    fun shouldRememberCategory() = rememberCategory && initialCateName != bill.cateName && !bill.needReCategory()
}
