/*
 * Copyright (C) 2024 ankio(ankio@ankio.net)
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

package net.ankio.auto.utils

import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.ankio.auto.App
import net.ankio.auto.R
import net.ankio.auto.adapter.AppAdapterManager
import net.ankio.auto.autoApp
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.service.PendingSyncNotification
import net.ankio.auto.storage.Logger
import net.ankio.auto.ui.utils.ToastUtils
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.LedgerChannel
import org.ezbook.server.ledger.yimu.RemoteBillRef
import org.ezbook.server.ledger.LedgerSyncResult
import java.util.Locale

object BillTool {
    /** ISO 代码非法时显示原代码，不将其他币种固定标作人民币。 */
    fun currencySymbol(code: String): String = when (code) {
        "CNY" -> "¥"
        else -> runCatching { java.util.Currency.getInstance(code).symbol }.getOrDefault(code)
    }


    /**
     * 获取页面显示颜色
     */
    fun getColor(type: BillType): Int {
        val isExpenseRed = PrefManager.isExpenseRed

        return when (type) {
            BillType.Expend -> if (isExpenseRed) R.color.danger else R.color.success
            BillType.Income -> if (isExpenseRed) R.color.success else R.color.danger
            BillType.Transfer -> R.color.info
            else -> R.color.danger
        }
    }

    /**
     * 获取箭头图标
     */
    fun getIcon(type: BillType): Int {
        val isIncomeUp = PrefManager.isIncomeUp

        return when (type) {
            BillType.Income -> if (isIncomeUp) R.drawable.ic_trending_up else R.drawable.ic_trending_down
            BillType.Expend -> if (isIncomeUp) R.drawable.ic_trending_down else R.drawable.ic_trending_up
            BillType.Transfer -> R.drawable.ic_swap_horiz
            else -> R.drawable.ic_trending_down
        }
    }

    /**
     * 获取背景drawable
     */
    fun getBackground(type: BillType): Int {
        val isExpenseRed = PrefManager.isExpenseRed

        return when (type) {
            BillType.Expend -> if (isExpenseRed) R.drawable.bg_danger_icon else R.drawable.bg_success_icon
            BillType.Income -> if (isExpenseRed) R.drawable.bg_success_icon else R.drawable.bg_danger_icon

            else -> R.drawable.bg_danger_icon
        }
    }

    /**
     * 获取账单类型的完整样式信息
     * @return Triple(colorRes, iconRes, backgroundRes)
     */
    fun getStyle(type: BillType): Triple<Int, Int, Int> {
        return Triple(getColor(type), getIcon(type), getBackground(type))
    }

    /**
     * 格式化金额显示
     * 只显示数字，不带货币符号
     */
    fun formatAmount(amount: Double): String {
        return String.format(Locale.getDefault(), "%.2f", amount)
    }

    fun getType(type: BillType): BillType {
        return when (type) {
            BillType.ExpendReimbursement -> BillType.Expend
            BillType.ExpendLending -> BillType.Expend
            BillType.ExpendRepayment -> BillType.Expend
            BillType.IncomeLending -> BillType.Income
            BillType.IncomeRepayment -> BillType.Income
            BillType.IncomeReimbursement -> BillType.Income
            BillType.IncomeRefund -> BillType.Income
            else -> type
        }
    }



    /**
     * 获取多币种转换提示文本
     *
     * 当启用多币种且账单币种与本位币不同时，返回 "≈ 72.30 CNY" 格式的文本；
     * 否则返回 null。
     *
     * @param bill 账单信息
     * @return 转换文本或 null
     */
    fun getConversionText(bill: BillInfoModel): String? {
        if (!PrefManager.featureMultiCurrency) return null
        val model = bill.currencyModel()
        val baseCurrency = PrefManager.baseCurrency
        if (model.code == baseCurrency || model.code.isEmpty()) return null
        if (model.rate <= 0) return null
        val converted = bill.money * model.rate
        return "≈ ${formatAmount(converted)} $baseCurrency"
    }

    fun getCateName(category1: String, category2: String? = null): String {

        if (category2 === null) {
            return category1
        }
        return "$category1 - $category2"
    }

    // 通知、手动同步和延迟同步可能同时触发。前一批完成后再读取待同步列表。
    private val batchSync = Mutex()

    fun syncBills(onComplete: () -> Unit = {}) {
        App.launch {
            try {
                YiMuMcpAPI.withSyncBatch { batchSync.withLock { syncPendingBills() } }
            } finally {
                onComplete()
            }
        }
    }

    // 未进入写入通道的原单校验失败。核对凭据、远端已删及 URI 错误沿用各自的提示。
    private fun LedgerSyncResult.checkRefundSelection(bill: BillInfoModel): Boolean =
        channel == null && bill.type == BillType.IncomeRefund && bill.extendData.isNotBlank() &&
            PrefManager.usesYiMuLedger()

    private suspend fun syncPendingBills() {
        ToastUtils.info(R.string.sync_starting)
        val billsToSync = BillAPI.syncResult().getOrElse {
            if (it is CancellationException) throw it
            ToastUtils.error(R.string.bill_queue_failed)
            return
        }
        if (billsToSync.isEmpty()) {
            PendingSyncNotification.cancel(autoApp)
            ToastUtils.info(R.string.sync_no_bills)
            return
        }

        var syncedCount = 0
        var reviewReceipt = false
        var remoteMissing = false
        var checkRefund = false
        billsToSync.forEachIndexed { index, bill ->
            try {
                val result = AppAdapterManager.adapter().syncBill(bill, ::prepareBillForSync)
                if (result.success) {
                    syncedCount++
                    if (result.channel == LedgerChannel.URI && index < billsToSync.lastIndex) delay(3000L)
                } else if (result.remoteMissing) {
                    remoteMissing = true
                } else if (result.needsReview || result.writeLogId.isNotBlank()) {
                    reviewReceipt = true
                } else if (result.checkRefundSelection(bill)) {
                    checkRefund = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e("同步账单失败: ${bill.id}", e)
            }
        }
        val pendingCount = BillAPI.syncResult().getOrElse {
            if (it is CancellationException) throw it
            ToastUtils.error(R.string.bill_queue_failed)
            return
        }.size
        if (pendingCount == 0) PendingSyncNotification.cancel(autoApp)
        if (remoteMissing) {
            ToastUtils.warn(R.string.yimu_remote_missing)
        } else if (reviewReceipt) {
            ToastUtils.info(R.string.sync_review_receipt)
        } else if (pendingCount == 0) {
            ToastUtils.info(autoApp.resources.getQuantityString(R.plurals.sync_completed, syncedCount, syncedCount))
        } else {
            val summary = autoApp.getString(R.string.sync_partial, syncedCount, pendingCount)
            if (checkRefund) ToastUtils.warn("$summary ${autoApp.getString(R.string.yimu_refund_pending_check)}")
            else ToastUtils.info(summary)
        }
    }

    /**
     * 按功能开关裁剪发往记账软件的账单副本。
     *
     * 本地库中的原始字段保持不变；只影响同步出去的内容：
     * - 关闭手续费/优惠：不传 fee
     * - 关闭资产管理：不传账户，且 Transfer 降级为 Expend
     */
    fun prepareBillForSync(bill: BillInfoModel): BillInfoModel =
        prepareBillForSync(bill, PrefManager.featureFee, PrefManager.featureAssetManage)

    /** [prepareBillForSync] 的纯函数版本，开关由调用方传入（便于单元测试） */
    fun prepareBillForSync(
        bill: BillInfoModel,
        featureFee: Boolean,
        featureAssetManage: Boolean
    ): BillInfoModel {
        val syncBill = bill.copy()
        if (!featureFee) {
            syncBill.fee = 0.0
        }
        if (!featureAssetManage) {
            if (syncBill.type == BillType.Transfer) {
                syncBill.type = BillType.Expend
            }
            syncBill.accountNameFrom = ""
            syncBill.accountNameTo = ""
        }
        return syncBill
    }

    suspend fun syncBill(billInfoModel: BillInfoModel): LedgerSyncResult {
        val adapter = AppAdapterManager.adapter()
        val result = adapter.syncBill(billInfoModel, ::prepareBillForSync)
        if (result.success) delay(adapter.sleep())
        return result
    }

    enum class SaveResult { Saved, Changed, Failed }

    fun saveBill(
        bill: BillInfoModel, refundMatchId: Long = 0, link: RemoteBillRef? = null,
        onResult: (SaveResult) -> Unit = {},
        onComplete: (() -> Unit)? = null,
    ) = saveBill(bill, refundMatchId, link, null, "", onResult, onComplete)

    fun saveBill(
        bill: BillInfoModel, refundMatchId: Long = 0, link: RemoteBillRef? = null,
        selectionBinding: String?, selectionFingerprint: String = "",
        onResult: (SaveResult) -> Unit = {},
        onComplete: (() -> Unit)? = null,
    ) {
        if (bill.id < 0 || link?.remoteOnly == true) {
            try { onResult(SaveResult.Changed) } finally { onComplete?.invoke() }
            return
        }
        val original = bill
        val draft = bill.copy(state = BillState.Edited)
        App.launchIO {
            val bill = draft
            val refundTarget = bill.type == BillType.IncomeRefund && bill.extendData.isNotBlank()
            val newSelection = selectionBinding != null || selectionFingerprint.isNotEmpty() || refundMatchId != 0L
            var outcome = SaveResult.Failed
            var messageId = R.string.pending_sync_saved
            try {
                // 旧单只改备注等字段可以保留原关联，不能把随草稿带来的新 ID 当作可信选择。
                if (!newSelection && refundTarget && (link != null || PrefManager.usesYiMuLedger())) {
                    val stored = when {
                        link != null -> link.localSnapshot
                        bill.id > 0 -> BillAPI.get(bill.id)
                        else -> null
                    }
                    if (stored == null || stored.type != bill.type || stored.extendData != bill.extendData ||
                        stored.money != BillAPI.snapshot(bill).money) {
                        outcome = SaveResult.Changed
                        return@launchIO
                    }
                }
                val savedId = when {
                    newSelection -> {
                        outcome = SaveResult.Changed
                        if (!refundTarget || link != null || selectionBinding.isNullOrBlank() ||
                            selectionFingerprint.isBlank() || selectionBinding != PrefManager.refundBinding()) return@launchIO
                        YiMuMcpAPI.saveRefundDraft(bill, refundMatchId, selectionBinding, selectionFingerprint)
                    }
                    link != null -> if (PrefManager.usesYiMuLedger()) YiMuMcpAPI.saveLinkedEdit(bill, link) else 0L
                    else -> BillAPI.put(bill)
                }
                if (savedId <= 0) {
                    if (link != null || bill.id != 0L) outcome = SaveResult.Changed
                    return@launchIO
                }
                outcome = SaveResult.Saved
                bill.id = savedId
                // 绑定可能在事务提交后、同步前发生切换。保留待同步状态，交由队列重新核对。
                if (selectionBinding != null && selectionBinding != PrefManager.refundBinding()) return@launchIO
                messageId = if (bill.isChild()) R.string.auto_success else R.string.pending_sync_saved
                // 若未开启手动同步，则根据延迟同步阈值决定同步策略
                if (!PrefManager.manualSync && !bill.isChild()) {
                    val threshold = PrefManager.delayedSyncThreshold
                    if (threshold == 0) {
                        // 阈值为0表示实时同步，立即同步当前账单
                        val result = syncBill(bill)
                        messageId = when {
                            result.success -> R.string.auto_success
                            result.remoteMissing -> R.string.yimu_remote_missing
                            result.needsReview || result.writeLogId.isNotBlank() -> R.string.sync_review_receipt
                            result.channel == LedgerChannel.URI -> R.string.pending_sync_saved
                            result.checkRefundSelection(bill) -> R.string.yimu_refund_pending_check
                            else -> R.string.yimu_pending_sync
                        }
                    } else {
                        // 阈值大于0，检查未同步账单数量
                        val unsyncedBills = BillAPI.syncResult().getOrThrow()
                        val unsyncedCount = unsyncedBills.size
                        Logger.d("未同步账单数量: $unsyncedCount, 阈值: $threshold")

                        // 如果未同步账单数量达到阈值，触发批量同步
                        if (unsyncedCount >= threshold) {
                            Logger.d("未同步账单达到阈值，触发批量同步")
                            syncBills()
                        }
                        // 否则延迟同步，不立即同步
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w("Bill save or sync failed kind=${e.javaClass.simpleName}")
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    try {
                        when (outcome) {
                            SaveResult.Saved -> {
                                original.id = bill.id
                                original.state = bill.state
                                if (refundTarget && (messageId == R.string.yimu_refund_pending_check ||
                                        messageId == R.string.sync_review_receipt)) {
                                    ToastUtils.warn(messageId)
                                } else if (PrefManager.showSuccessPopup || messageId == R.string.yimu_remote_missing) {
                                    ToastUtils.info(autoApp.getString(messageId, bill.money.toString()))
                                }
                            }
                            SaveResult.Changed -> ToastUtils.warn(
                                if (newSelection || refundTarget) R.string.yimu_refund_reselect else R.string.yimu_edit_changed
                            )
                            SaveResult.Failed -> ToastUtils.error(R.string.bill_save_failed)
                        }
                        onResult(outcome)
                    } finally {
                        onComplete?.invoke()
                    }
                }
            }
        }
    }
}
