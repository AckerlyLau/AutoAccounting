/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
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

package net.ankio.auto.service.overlay

import net.ankio.auto.ui.utils.ToastUtils
import android.content.Context
import android.view.WindowManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import net.ankio.auto.R
import net.ankio.auto.App
import net.ankio.auto.autoApp
import net.ankio.auto.constant.FloatEvent
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.storage.Logger
import net.ankio.auto.ui.api.BaseSheetDialog
import net.ankio.auto.ui.dialog.BillEditorDialog
import net.ankio.auto.ui.dialog.BottomSheetDialogBuilder
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import net.ankio.auto.utils.toThemeCtx
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.intent.BillInfoIntent
import org.ezbook.server.tools.MD5HashTable

/**
 * 账单浮动窗口管理器
 *
 * 职责：
 * 1. 管理账单队列的处理流程
 * 2. 控制浮动提示窗口的显示和交互
 * 3. 协调账单编辑对话框的生命周期
 * 4. 处理用户对账单的各种操作（确认、编辑、删除）
 *
 * 设计原则：
 * - 使用简单的队列替代复杂的Channel，避免过度设计
 * - 明确分离UI逻辑和业务逻辑
 * - 确保窗口生命周期的正确管理，防止内存泄漏
 *
 * @param host 提供生命周期和上下文的浮窗宿主
 */
class BillWindowManager(
    private val host: BillOverlayHost
) {
    // ============ 核心状态管理 ============

    /** 主题化的上下文，用于UI创建 */
    private val themedContext: Context = host.hostContext.toThemeCtx()

    /** 系统窗口管理器，用于添加和移除浮动窗口 */
    private val windowManager: WindowManager =
        host.hostContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    /** 只在主线程操作。查询 Room 时仍保留队首，宿主销毁后可将未接手的账单按序移交。 */
    private val waiting = linkedMapOf<Long, BillInfoModel>()
    private var processing = false
    private var destroyed = false

    /** 当前正在处理的账单，null表示没有账单在处理 */
    private var currentBill: BillInfoModel? = null

    /** 当前显示的账单编辑对话框，确保同时只有一个对话框 */
    private var currentDialog: BillEditorDialog? = null
    private var deleteDialog: BottomSheetDialogBuilder? = null
    private var repeatToast: RepeatToast? = null

    private val parentBills = hashMapOf<Long, BillInfoModel>()

    /** 浮动提示视图控制器 */
    private val floatingTip: FloatingTip by lazy { FloatingTip(themedContext, windowManager) }

    private fun launch(block: suspend CoroutineScope.() -> Unit) = host.launch(block)

    /** 服务宿主与进程宿主共用同一套账单入队、合并及撤销合并逻辑。 */
    internal fun handleBillIntent(intent: BillInfoIntent) {
        val bill = intent.billInfoModel
        val parent = intent.parent
        Logger.d("Bill received: id=${bill.id}, merge=${parent != null}")
        if (parent == null) {
            addBill(bill)
            return
        }
        if (PrefManager.showDuplicatedPopup) {
            val context = host.hostContext
            repeatToast?.destroy()
            RepeatToast(context).also { repeatToast = it }.show(
                context.getString(R.string.repeat_bill),
                context.getString(R.string.repeat_toast_action_dont_merge)
            ) {
                App.launch {
                    BillAPI.unGroup(bill.id)
                    val detached = BillAPI.get(bill.id)
                    if (detached == null || detached.groupId != -1L) {
                        ToastUtils.warn(R.string.yimu_edit_changed)
                    } else if (detached.state == BillState.Wait2Edit) {
                        autoApp.dispatchBillIntent(BillInfoIntent(detached, "UndoMerge"))
                    }
                }
            }
        }
        updateCurrentBill(parent)
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        processing = false
        repeatToast?.destroy()
        repeatToast = null
        deleteDialog?.dismissImmediately()
        deleteDialog = null
        // 正在保存的账单已交给 App 作用域。只移交尚未开始保存或展示的账单，保留合并结果。
        val remaining = waiting.map { (id, bill) -> parentBills[id] ?: bill }
        waiting.clear()
        parentBills.clear()
        if (remaining.isNotEmpty()) {
            // 等当前宿主完成清理，再按届时的服务状态选择新宿主。
            autoApp.mainExecutor.execute {
                remaining.forEach { autoApp.dispatchBillIntent(BillInfoIntent(it, "OverlayHandoff")) }
            }
        }
        floatingTip.destroy()
        currentBill = null
        currentDialog?.dismissImmediately()
        currentDialog = null
    }

    private fun addBill(bill: BillInfoModel) {
        if (destroyed || hashTable.contains(bill.id.toString())) return
        waiting.putIfAbsent(bill.id, bill)
        if (!processing) processNextBill()
    }

    /**
     * 更新当前编辑对话框中的账单信息
     *
     * 重复账单合并时：若浮动小窗口仍在显示，自动刷新其内容。
     *
     * @param parentBill 父账单信息，用于重复账单的情况
     */
    private fun updateCurrentBill(parentBill: BillInfoModel) {
        if (currentBill != null && currentBill?.id == parentBill.id) {
            currentBill = parentBill
            currentDialog?.setBillInfo(parentBill)
            if (floatingTip.isVisible()) floatingTip.updateContent(parentBill)
        } else if (waiting.containsKey(parentBill.id)) {
            parentBills[parentBill.id] = parentBill
        }
    }

    // ============ 核心处理逻辑 ============

    private val hashTable = MD5HashTable(7200_000)

    private fun processNextBill() {
        if (destroyed) return
        currentBill = null
        currentDialog = null
        deleteDialog = null
        processing = waiting.isNotEmpty()
        if (!processing) return
        launch {
            while (!destroyed && waiting.isNotEmpty()) {
                val id = waiting.keys.first()
                try {
                    val state = BillAPI.get(id)?.state
                    if (destroyed) return@launch
                    val queued = waiting.remove(id) ?: continue
                    val bill = parentBills.remove(id) ?: queued
                    if (state != BillState.Wait2Edit) continue
                    hashTable.put(id.toString())
                    if (bill.auto) {
                        val progress = if (PrefManager.keepAliveOverlay) {
                            SaveProgressView().also { it.show(host, SaveProgressView.DEFAULT_TIMEOUT_MS) }
                        } else null
                        BillTool.saveBill(bill) {
                            progress?.destroy()
                            processNextBill()
                        }
                    } else {
                        processBill(bill)
                    }
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    waiting.remove(id)
                    parentBills.remove(id)
                    Logger.e("Error processing queued bill: $id", e)
                }
            }
            processing = false
        }
    }

    /**
     * 处理单个账单
     *
     * 根据配置决定显示方式：
     * 1. 超时时间为0 -> 直接编辑
     * 2. 关闭自动提示 -> 直接编辑
     * 3. 自动账单 -> 直接编辑
     * 4. 其他情况 -> 显示浮动提示
     *
     * @param bill 要处理的账单
     */
    private fun processBill(bill: BillInfoModel) {
        currentBill = bill
        if (PrefManager.floatTimeoutOff == 0) {
            handleBillAction(Setting.FLOAT_TIMEOUT_ACTION)
        } else {
            showFloatingTip()
        }
    }

    // ============ 浮动窗口UI管理 ============

    // 浮动视图由 FloatingTip 负责，无需在此管理视图与移除

    /**
     * 显示浮动提示窗口
     *
     * 功能：
     * 1. 显示账单金额和类型颜色
     * 2. 显示倒计时
     * 3. 处理用户交互（点击、长按）
     * 4. 超时后自动进入编辑模式
     *
     * @param bill 要显示的账单信息
     */
    private fun showFloatingTip() {
        val bill = currentBill
        if (bill == null) {
            Logger.w("showFloatingTip: currentBill is null")
            processNextBill()
            return
        }
        floatingTip.show(bill) { event ->
            when (event) {
                is FloatingTip.Event.Click -> handleBillAction(Setting.FLOAT_CLICK)
                is FloatingTip.Event.LongClick -> handleBillAction(Setting.FLOAT_LONG_CLICK)
                is FloatingTip.Event.Timeout -> handleBillAction(Setting.FLOAT_TIMEOUT_ACTION)
            }
        }
    }

    /**
     * 处理账单操作
     *
     * @param configKey 配置键
     * @param bill 账单信息
     */
    private fun handleBillAction(configKey: String) {

        // 获取用户配置的操作
        val actionStr = when (configKey) {
            Setting.FLOAT_TIMEOUT_ACTION -> PrefManager.floatTimeoutAction
            Setting.FLOAT_CLICK -> PrefManager.floatClick
            Setting.FLOAT_LONG_CLICK -> PrefManager.floatLongClick
            else -> PrefManager.floatClick
        }

        val action = runCatching { FloatEvent.valueOf(actionStr) }.getOrElse {
            Logger.w("Invalid float event: $configKey=$actionStr")
            FloatEvent.POP_EDIT_WINDOW
        }

        when (action) {
            FloatEvent.AUTO_ACCOUNT -> {
                val bill = currentBill ?: return processNextBill()
                BillTool.saveBill(bill) { processNextBill() }
            }
            FloatEvent.POP_EDIT_WINDOW -> currentBill?.let { showEditDialog() }
            FloatEvent.NO_ACCOUNT -> currentBill?.let { deleteBill() }
        }
    }

    /**
     * 显示编辑对话框
     */
    private fun showEditDialog() {
        currentDialog?.dismiss()

        val bill = currentBill
        if (bill == null) {
            Logger.w("showEditDialog: currentBill is null")
            processNextBill()
            return
        }

        showOrContinue {
            val dialog = BaseSheetDialog.create<BillEditorDialog>(host.hostContext)
            currentDialog = dialog
            dialog.setBillInfo(bill)
                .setOnCancel { if (!destroyed && currentDialog === dialog) deleteBill() }
                .setOnConfirm { if (currentDialog === dialog) processNextBill() }
            dialog
        }
    }

    private inline fun showOrContinue(create: () -> BaseSheetDialog) {
        if (destroyed) return
        val shown = runCatching {
            val dialog = create()
            dialog.show(false)
            dialog.isShowing
        }.getOrDefault(false)
        if (!shown) {
            Logger.w("账单窗口未显示，保留待编辑状态")
            processNextBill()
        }
    }

    private fun deleteBill() {
        val billId = currentBill?.id ?: 0
        if (billId == 0L) {
            Logger.w("deleteBill: currentBill is null")
            processNextBill()
            return
        }

        if (!PrefManager.confirmDeleteBill) {
            launch { if (!BillAPI.removeConfirmed(billId)) ToastUtils.error(R.string.yimu_delete_failed) }
            processNextBill()
            return
        }

        showOrContinue {
            val dialog = BaseSheetDialog.create<BottomSheetDialogBuilder>(host.hostContext)
            deleteDialog = dialog
            dialog.setTitleInt(R.string.delete_title)
            dialog.setMessage(R.string.delete_bill_message)
                .setPositiveButton(R.string.sure_msg) { _, _ ->
                    if (!destroyed && deleteDialog === dialog) {
                        launch { if (!BillAPI.removeConfirmed(billId)) ToastUtils.error(R.string.yimu_delete_failed) }
                        processNextBill()
                    }
                }
                .setNegativeButton(R.string.cancel_msg) { _, _ ->
                    if (deleteDialog === dialog) processNextBill()
                }
            dialog
        }
    }


}