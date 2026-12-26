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
            YiMuMcpAPI.withSyncBatch { batchSync.withLock { syncPendingBills() } }
            onComplete()
        }
    }

    private suspend fun syncPendingBills() {
        ToastUtils.info(R.string.sync_starting)
        val billsToSync = BillAPI.sync()
        if (billsToSync.isEmpty()) {
            PendingSyncNotification.cancel(autoApp)
            ToastUtils.info(R.string.sync_no_bills)
            return
        }

        var syncedCount = 0
        var reviewReceipt = false
        var remoteMissing = false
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
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e("同步账单失败: ${bill.id}", e)
            }
        }
        val pendingCount = BillAPI.sync().size
        if (pendingCount == 0) PendingSyncNotification.cancel(autoApp)
        if (remoteMissing) {
            ToastUtils.warn(R.string.yimu_remote_missing)
        } else if (reviewReceipt) {
            ToastUtils.info(R.string.sync_review_receipt)
        } else if (pendingCount == 0) {
            ToastUtils.info(autoApp.resources.getQuantityString(R.plurals.sync_completed, syncedCount, syncedCount))
        } else {
            ToastUtils.info(autoApp.getString(R.string.sync_partial, syncedCount, pendingCount))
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

    fun saveBill(
        bill: BillInfoModel, refundMatchId: Long = 0, link: RemoteBillRef? = null,
        onComplete: (() -> Unit)? = null,
    ) {
        if (bill.id < 0 || link?.remoteOnly == true) return
        Logger.d("保存账单: ${bill.id}")

        // 更新状态
        bill.state = BillState.Edited

        // 异步保存
        App.launchIO {
            try {
                val savedId = if (link == null) BillAPI.put(bill) else {
                    if (PrefManager.usesYiMuLedger()) YiMuMcpAPI.saveLinkedEdit(bill, link) else 0L
                }
                if (link != null && savedId <= 0) {
                    App.launch {
                        ToastUtils.warn(R.string.yimu_edit_changed)
                        onComplete?.invoke()
                    }
                    return@launchIO
                }
                check(savedId > 0) { "账单保存失败" }
                bill.id = savedId
                YiMuMcpAPI.attachRefundSuggestion(refundMatchId, bill)
                var messageId = if (bill.isChild()) R.string.auto_success else R.string.pending_sync_saved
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
                            else -> R.string.yimu_pending_sync
                        }
                    } else {
                        // 阈值大于0，检查未同步账单数量
                        val unsyncedBills = BillAPI.sync()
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
                Logger.d("账单保存成功: ${bill.id}")

                // 在UI线程执行回调
                App.launch {
                    if (PrefManager.showSuccessPopup || messageId == R.string.yimu_remote_missing) {
                        ToastUtils.info(autoApp.getString(messageId, bill.money.toString()))
                    }

                    // 执行完成回调
                    onComplete?.invoke()
                }
            } catch (e: Exception) {
                Logger.e("账单保存失败: ${e.javaClass.simpleName}")
                App.launch {
                    onComplete?.invoke() // 即使失败也要执行回调
                }
            }
        }
    }

}
