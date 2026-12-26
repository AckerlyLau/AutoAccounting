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

package net.ankio.auto.adapter

import android.content.Intent
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.ankio.auto.BuildConfig
import net.ankio.auto.R
import net.ankio.auto.autoApp
import net.ankio.auto.http.api.AssetsAPI
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.BookNameAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.service.PendingSyncNotification
import net.ankio.auto.utils.AppForegroundTracker
import net.ankio.auto.utils.PrefManager
import net.ankio.auto.utils.SystemUtils
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.constant.BillAction
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.ExternalLedger
import org.ezbook.server.ledger.LedgerChannel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.LedgerSyncResult
import org.ezbook.server.ledger.ReceiptIdFilter
import org.ezbook.server.ledger.UriLauncher
import org.ezbook.server.ledger.local.AutoAdapter
import org.ezbook.server.ledger.qianji.QianJiAdapter
import org.ezbook.server.ledger.xiaoxin.XiaoXinAdapter
import org.ezbook.server.ledger.yimu.YiMuAdapter
import org.ezbook.server.ledger.yiyu.YiYuAdapter

object AppAdapterManager {
    // 批次快照可能包含正在实时同步的账单。远端写入与本地状态提交必须在同一临界区内。
    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()

    private val adapters = listOf(
        AutoAdapter(BuildConfig.APPLICATION_ID), QianJiAdapter(), YiYuAdapter(), YiMuAdapter(PrefManager::yimuConfig), XiaoXinAdapter()
    ).map(::Bridge)

    fun adapterList(): List<IAppAdapter> = adapters

    fun adapter(): IAppAdapter = adapters.firstOrNull { it.pkg == PrefManager.bookApp } ?: adapters.first()

    /** 同步批次不能在远端删除成功和本地删除之间把这笔账再次新增。 */
    suspend fun deleteLinkedBill(bill: BillInfoModel, writeLogId: String) = syncMutex.withLock {
        val expected = BillAPI.snapshot(bill)
        check(BillAPI.get(bill.id) == expected)
        withContext(NonCancellable) {
            YiMuMcpAPI.deleteRemoteBill(PrefManager.yimuConfig(), bill.id, writeLogId) {
                BillAPI.get(bill.id) == expected
            }
            check(BillAPI.removeIfCurrent(expected))
        }
    }

    private class Bridge(private val ledger: ExternalLedger) : IAppAdapter {
        override val pkg get() = ledger.pkg
        override val name get() = ledger.name
        override val icon get() = ledger.icon
        override val link get() = ledger.link
        override val desc get() = ledger.desc
        override fun sleep() = ledger.sleepMs
        override fun features() = ledger.features
        override fun supportSyncAssets() = ledger.capabilities.supportsCatalogSync

        override suspend fun syncAssets() = ledger.syncCatalog().also { result ->
            if (result.success && result.defaultBook.isNotBlank()) PrefManager.defaultBook = result.defaultBook
        }

        override suspend fun syncWaitBills(billAction: BillAction, bookName: String) =
            ledger.queryPendingBills(billAction, bookName)

        // 同一笔、同一版本的实时保存和批量同步共享一次写入结果。完成后移除，允许用户再次保存。
        private val pending = ConcurrentHashMap<BillInfoModel, Deferred<LedgerSyncResult>>()

        override suspend fun syncBill(
            billInfoModel: BillInfoModel,
            prepare: (BillInfoModel) -> BillInfoModel,
        ): LedgerSyncResult {
            val source = BillAPI.snapshot(billInfoModel)
            if (source.id <= 0L || ledger !is YiMuAdapter) return submit(billInfoModel, source, prepare)
            // 入队可能会把 Wait2Edit 改为 Edited，键必须是独立且不再变动的快照。
            val key = source.copy(state = BillState.Edited)
            currentCoroutineContext().ensureActive()
            // 请求归同步器所有。各入口只取消自己的等待，仍共享本批的解绑和镜像变更保护。
            val attempt = syncScope.async(YiMuMcpAPI.syncBatchContext(), start = CoroutineStart.LAZY) {
                YiMuMcpAPI.withSyncBatch { submit(billInfoModel, source, prepare) }
            }
            val running = pending.putIfAbsent(key, attempt)
            if (running != null) {
                attempt.cancel()
                return running.await().also { if (it.success) billInfoModel.state = BillState.Synced }
            }
            attempt.invokeOnCompletion { pending.remove(key, attempt) }
            attempt.start()
            return attempt.await()
        }

        private suspend fun submit(
            billInfoModel: BillInfoModel, source: BillInfoModel, prepare: (BillInfoModel) -> BillInfoModel,
        ): LedgerSyncResult {
            return syncMutex.withLock {
                if (source.id > 0) {
                    val current = BillAPI.get(source.id) ?: return@withLock staleBill()
                    if (current.state == BillState.Synced && current == source.copy(state = BillState.Synced)) {
                        billInfoModel.state = BillState.Synced
                        return@withLock LedgerSyncResult(success = true)
                    }
                    // 队列可能在等待另一笔写入。已删除、合并或编辑的旧版本不能再发出。
                    if (current != source || current.groupId != -1L) return@withLock staleBill()
                    if (current.state == BillState.Wait2Edit) {
                        if (!BillAPI.queueForSync(source)) return@withLock staleBill()
                        source.state = BillState.Edited
                        billInfoModel.state = BillState.Edited
                    }
                    if (ledger is YiMuAdapter) {
                        val receipt = YiMuMcpAPI.activeWrite(source.id)
                        // 必须检查原始类型，关闭资产时转账会被裁剪为普通支出。
                        if (YiMuMcpAPI.hasUnconfirmedAdd(source.id) ||
                            receipt != null && (source.type !in listOf(BillType.Expend, BillType.Income) ||
                                !PrefManager.yimuMcpEnabled || !PrefManager.yimuMcpSilentWrite)) {
                            return@withLock LedgerSyncResult(
                                success = false, channel = LedgerChannel.MCP,
                                writeLogId = receipt?.writeLogId.orEmpty(), needsReview = true,
                                reason = autoApp.getString(R.string.sync_review_receipt),
                            )
                        }
                    }
                }

                val result = sendBill(prepare(source), source)
                if (!result.success) {
                    if (source.id == 0L && result.channel == LedgerChannel.URI) billInfoModel.state = BillState.Edited
                    return@withLock when {
                        result.remoteMissing -> result.copy(reason = autoApp.getString(R.string.yimu_remote_missing))
                        result.needsReview -> result.copy(reason = autoApp.getString(R.string.sync_review_receipt))
                        else -> result
                    }
                }
                if (source.id > 0 && !BillAPI.confirmSync(source)) {
                    // 外部写入已发出，不能把旧回执套到新版本上，也不能自动再发一笔。
                    val reason = if (result.channel == LedgerChannel.MCP) R.string.sync_review_receipt
                        else R.string.sync_changed
                    return@withLock result.copy(success = false, reason = autoApp.getString(reason))
                }
                billInfoModel.state = BillState.Synced
                result
            }
        }

        private fun staleBill() = LedgerSyncResult.failed(autoApp.getString(R.string.sync_changed))

        private suspend fun sendBill(billInfoModel: BillInfoModel, source: BillInfoModel): LedgerSyncResult {
            val options = LedgerSyncOptions(
                featureMultiBook = PrefManager.featureMultiBook,
                featureAssetManage = PrefManager.featureAssetManage,
                featureFee = PrefManager.featureFee,
                featureMultiCurrency = PrefManager.featureMultiCurrency,
                featureTag = PrefManager.featureTag,
                billFlagNotCount = PrefManager.billFlagNotCount,
                billFlagNotBudget = PrefManager.billFlagNotBudget,
                showSuccessPopup = PrefManager.showSuccessPopup,
                bookCount = ::bookSize,
                isCreditAccount = ::isCreditAccount,
                receiptIdFilter = ReceiptIdFilter(source),
                isCurrent = if (source.id > 0) suspend { BillAPI.get(source.id) == source } else null,
            )
            var rejected: LedgerSyncResult? = null
            val launch = UriLauncher { uri ->
                // 只在实际走 URI 时检查，包括 MCP 失败后的降级。与 Activity 生命周期在同一线程判断并调起。
                withContext(Dispatchers.Main.immediate) {
                    if (options.isCurrent?.invoke() == false) {
                        rejected = staleBill()
                        false
                    } else if (!AppForegroundTracker.isForeground() && !PrefManager.allowBackgroundUriLaunch) {
                        PendingSyncNotification.show(autoApp)
                        rejected = LedgerSyncResult.failed(autoApp.getString(R.string.pending_sync_reason), LedgerChannel.URI)
                        false
                    } else {
                        SystemUtils.startActivityIfResolvable(Intent(Intent.ACTION_VIEW, uri).setPackage(ledger.pkg), name)
                    }
                }
            }
            val result = if (ledger is YiMuAdapter && billInfoModel.type == BillType.IncomeRefund) {
                YiMuMcpAPI.executeRefund(billInfoModel, PrefManager.yimuConfig(), options, launch)
            } else ledger.syncBill(billInfoModel, options, launch)
            return rejected ?: result
        }
    }

    fun isCreditAccount(accountName: String): Boolean = runBlocking {
        val asset = AssetsAPI.getByName(accountName)
        return@runBlocking asset?.type == AssetsType.CREDIT
    }

    fun bookSize(): Int = runBlocking {
        return@runBlocking BookNameAPI.list().size
    }
}
