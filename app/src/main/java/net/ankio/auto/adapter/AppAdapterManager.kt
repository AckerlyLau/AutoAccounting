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
import kotlinx.coroutines.Dispatchers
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
    private val syncMutex = Mutex()

    private val adapters = listOf(
        AutoAdapter(BuildConfig.APPLICATION_ID), QianJiAdapter(), YiYuAdapter(), YiMuAdapter(PrefManager::yimuConfig), XiaoXinAdapter()
    ).map(::Bridge)

    fun adapterList(): List<IAppAdapter> = adapters

    fun adapter(): IAppAdapter = adapters.firstOrNull { it.pkg == PrefManager.bookApp } ?: adapters.first()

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

        override suspend fun syncBill(
            billInfoModel: BillInfoModel,
            prepare: (BillInfoModel) -> BillInfoModel,
        ): LedgerSyncResult {
            val source = BillAPI.snapshot(billInfoModel)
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
                        YiMuMcpAPI.activeWrite(source.id)?.let { receipt ->
                            return@withLock LedgerSyncResult(
                                success = false, channel = LedgerChannel.MCP, writeLogId = receipt.writeLogId,
                                reason = autoApp.getString(R.string.sync_review_receipt),
                            )
                        }
                    }
                }

                val result = sendBill(prepare(source), source)
                if (!result.success) {
                    if (source.id == 0L && result.channel == LedgerChannel.URI) billInfoModel.state = BillState.Edited
                    return@withLock result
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
                        SystemUtils.startActivityIfResolvable(Intent(Intent.ACTION_VIEW, uri), name)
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
