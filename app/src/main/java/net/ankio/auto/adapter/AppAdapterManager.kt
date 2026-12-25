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
import kotlinx.coroutines.runBlocking
import net.ankio.auto.BuildConfig
import net.ankio.auto.http.api.AssetsAPI
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.BookNameAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.utils.PrefManager
import net.ankio.auto.utils.SystemUtils
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.constant.BillAction
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.ExternalLedger
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.LedgerSyncResult
import org.ezbook.server.ledger.UriLauncher
import org.ezbook.server.ledger.local.AutoAdapter
import org.ezbook.server.ledger.qianji.QianJiAdapter
import org.ezbook.server.ledger.xiaoxin.XiaoXinAdapter
import org.ezbook.server.ledger.yimu.YiMuAdapter
import org.ezbook.server.ledger.yiyu.YiYuAdapter

object AppAdapterManager {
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

        override suspend fun syncBill(billInfoModel: BillInfoModel): LedgerSyncResult {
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
            )
            val launch = UriLauncher { uri ->
                SystemUtils.startActivityIfResolvable(Intent(Intent.ACTION_VIEW, uri), name)
            }
            val result = if (ledger is YiMuAdapter && billInfoModel.type == BillType.IncomeRefund) {
                YiMuMcpAPI.executeRefund(billInfoModel, PrefManager.yimuConfig(), options, launch)
            } else ledger.syncBill(billInfoModel, options, launch)
            if (result.success) markSynced(billInfoModel)
            return result
        }
    }

    private suspend fun markSynced(billInfoModel: BillInfoModel) {
        billInfoModel.state = BillState.Synced
        BillAPI.status(billInfoModel.id, true)
    }

    fun isCreditAccount(accountName: String): Boolean = runBlocking {
        val asset = AssetsAPI.getByName(accountName)
        return@runBlocking asset?.type == AssetsType.CREDIT
    }

    fun bookSize(): Int = runBlocking {
        return@runBlocking BookNameAPI.list().size
    }
}
