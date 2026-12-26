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

package net.ankio.auto.ui.page

import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.http.api.AppDataAPI
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.dialog.BillEditorDialog
import net.ankio.auto.ui.screen.bill.BillBufferScreen
import net.ankio.auto.ui.screen.bill.BillBufferViewModel
import net.ankio.auto.ui.screen.bill.BufferActions
import net.ankio.auto.ui.screen.bill.BufferEntry
import net.ankio.auto.ui.screen.bill.BufferFilter
import net.ankio.auto.ui.screen.bill.bufferSummary
import net.ankio.auto.ui.utils.ToastUtils
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.db.model.BillInfoModel

class BillBufferPage : ComposePage(), BufferActions {
    companion object {
        const val ARG_FILTER = "filter"
        const val FILTER_PENDING_REVIEW = "pending_review"
        fun filterArgs(filter: BufferFilter) = Bundle().apply { putString(ARG_FILTER, filter.name.lowercase()) }
        fun pendingArgs() = filterArgs(BufferFilter.PENDING_REVIEW)
    }

    private val dialogs = DataDialogs(this)
    private var model: BillBufferViewModel? = null

    override fun onResume() {
        super.onResume()
        model?.reload()
    }

    @Composable
    override fun Content() {
        val vm = viewModel<BillBufferViewModel>(factory = viewModelFactory {
            initializer {
                val requested = arguments?.getString(ARG_FILTER)
                val filter = BufferFilter.entries.firstOrNull { it.name.equals(requested, ignoreCase = true) }
                BillBufferViewModel(filter ?: BufferFilter.ALL)
            }
        })
        model = vm
        BillBufferScreen(vm, this, ::navigateUp)
    }

    override fun data() = appNav().navigate(R.id.dataPage)
    override fun mapping() = appNav().navigate(R.id.mappingPage)
    override fun assistant() = appNav().navigate(R.id.aiAssistantChatPage)

    override fun edit(bill: BillInfoModel) = editPendingBill(bill) { model?.reload() }

    override fun source(entry: BufferEntry) {
        when (entry) {
            is BufferEntry.Local -> lifecycleScope.launch {
                val item = if (entry.appDataId > 0) AppDataAPI.get(entry.appDataId) else null
                when {
                    item == null -> dialogs.summary(entry.bill.bufferSummary())
                    item.image.isNotBlank() -> dialogs.image(item)
                    else -> dialogs.content(item)
                }
            }
            is BufferEntry.CategoryReview -> dialogs.summary(entry.external.bufferSummary())
            is BufferEntry.DuplicateReview -> dialogs.summary(entry.external.bufferSummary())
        }
    }

    private fun withData(entry: BufferEntry, action: (AppDataModel) -> Unit) {
        lifecycleScope.launch {
            val item = AppDataAPI.get(entry.appDataId)
            if (item != null) action(item) else ToastUtils.warn(R.string.buffer_missing_source)
        }
    }

    override fun test(entry: BufferEntry) = withData(entry) { dialogs.testRule(it, readOnly = true) }
    override fun create(entry: BufferEntry) = withData(entry, dialogs::createRule)
}

/** 缓冲区和账单页的同一张草稿可能刚刚由后台队列提交。 */
internal fun ComposePage.editPendingBill(bill: BillInfoModel, reload: () -> Unit) {
    lifecycleScope.launch {
        if (bill.state == BillState.Synced || BillAPI.get(bill.id) != bill) {
            ToastUtils.warn(R.string.sync_changed)
            reload()
        } else BillEditorDialog.showLedgerBill(requireContext(), bill, null) { reload() }
    }
}
