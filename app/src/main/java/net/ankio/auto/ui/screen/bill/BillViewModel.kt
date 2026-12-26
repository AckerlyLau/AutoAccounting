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

package net.ankio.auto.ui.screen.bill

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.Calendar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.adapter.AppAdapterManager
import net.ankio.auto.autoApp
import net.ankio.auto.service.BillNotification
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.ui.models.OrderGroup
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.LedgerCapabilities
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.yimu.LedgerBillView
import org.ezbook.server.ledger.yimu.RemoteBillRef
import org.ezbook.server.ledger.yimu.YiMuLedgerReader
import org.ezbook.server.tools.runCatchingExceptCancel

data class PendingBill(val bill: BillInfoModel, val duplicate: Boolean)

interface BillRepository {
    val capabilities: LedgerCapabilities get() = LedgerCapabilities()
    suspend fun uncommitted(): List<PendingBill> = emptyList()
    /** year/month 为空表示全部时间 */
    suspend fun grouped(states: List<String>, year: Int?, month: Int?, keyword: String): List<OrderGroup>
    suspend fun ledgerView(states: List<String>, year: Int?, month: Int?, keyword: String) =
        LedgerBillView(grouped(states, year, month, keyword))
    suspend fun removeRemote(link: RemoteBillRef): Boolean = false
    suspend fun remove(id: Long)
    suspend fun clear()

    object Default : BillRepository {
        override val capabilities get() = AppAdapterManager.adapter().capabilities

        override suspend fun uncommitted(): List<PendingBill> {
            val bills = BillAPI.uncommitted()
            if (bills.isEmpty()) return emptyList()
            val duplicates = YiMuMcpAPI.pendingReviews().filter { it.reviewState == "duplicate_suspected" }
                .mapNotNull { it.reviewPatch()?.localBillId }.toSet()
            return bills.map { PendingBill(it, it.id in duplicates) }
        }

        override suspend fun grouped(states: List<String>, year: Int?, month: Int?, keyword: String) =
            ledgerView(states, year, month, keyword).groups

        override suspend fun ledgerView(states: List<String>, year: Int?, month: Int?, keyword: String) =
            if (capabilities.isBidirectionalMcp) {
                YiMuLedgerReader(PrefManager.yimuConfig()).listGrouped(states, year, month, keyword)
            } else LedgerBillView(BillAPI.listGrouped(states.toMutableList(), year, month, keyword))

        suspend fun recent(): LedgerBillView {
            if (capabilities.isBidirectionalMcp) return YiMuLedgerReader(PrefManager.yimuConfig()).recent()
            val cal = Calendar.getInstance()
            return ledgerView(billStates(null), cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, "")
        }

        override suspend fun removeRemote(link: RemoteBillRef): Boolean {
            if (!capabilities.supportsDirectRemoteEdit) return false
            val deleted = YiMuMcpAPI.deleteRemoteBill(PrefManager.yimuConfig(), link.remoteId, link.localBillId).success
            if (deleted && runCatchingExceptCancel { YiMuMcpAPI.pendingReviews().isEmpty() }.getOrDefault(false)) {
                BillNotification.cancelReview(autoApp)
            }
            return deleted
        }

        override suspend fun remove(id: Long) {
            check(BillAPI.removeConfirmed(id))
            BillNotification.cancelPendingSyncIfEmpty(autoApp)
        }

        override suspend fun clear() {
            BillAPI.clear()
            BillNotification.cancelPendingSyncIfEmpty(autoApp)
        }
    }
}

/** null = 全部状态 */
fun billStates(state: BillState?): List<String> =
    state?.let { listOf(it.name) } ?: listOf(BillState.Synced.name, BillState.Edited.name, BillState.Wait2Edit.name)

fun monthLabel(year: Int, month: Int) = "%d-%02d".format(year, month)

/** 本地删除一条账单，空分组一并移除 */
fun removeBill(groups: List<OrderGroup>, id: Long): List<OrderGroup> =
    groups.map { it.copy(bills = it.bills.filterNot { b -> b.id == id }) }.filter { it.bills.isNotEmpty() }

fun replaceBill(groups: List<OrderGroup>, bill: BillInfoModel): List<OrderGroup> =
    groups.map { g -> g.copy(bills = g.bills.map { if (it.id == bill.id) bill else it }) }

class BillViewModel(
    private val repo: BillRepository = BillRepository.Default,
    private val confirmDelete: () -> Boolean = { true },
    now: Calendar = Calendar.getInstance(),
    private val searchDebounceMs: Long = 300,
    private val onError: (Int) -> Unit = {},
) : ViewModel() {
    private var ledger by mutableStateOf(LedgerBillView(emptyList()))
    val groups get() = ledger.groups
    val degraded get() = ledger.degraded
    var bidirectional by mutableStateOf(repo.capabilities.isBidirectionalMcp); private set
    val boundedWindow get() = bidirectional && month == null
    var pending by mutableStateOf(emptyList<PendingBill>()); private set
    var submitting by mutableStateOf<Long?>(null); private set

    fun canEdit(bill: BillInfoModel): Boolean {
        val current = repo.capabilities
        if (current.isBidirectionalMcp != bidirectional) return false
        return if (bidirectional) !degraded && current.supportsDirectRemoteEdit && linkFor(bill) != null
        else bill.id > 0
    }
    fun linkFor(bill: BillInfoModel) = ledger.remoteLinks[bill.id]
    var loaded by mutableStateOf(false); private set
    /** null 表示全部时间 */
    var month by mutableStateOf<Pair<Int, Int>?>(now.get(Calendar.YEAR) to now.get(Calendar.MONTH) + 1); private set
    var state by mutableStateOf<BillState?>(null); private set
    var keyword by mutableStateOf(""); private set
    var searching by mutableStateOf(false); private set
    var pendingDelete by mutableStateOf<BillInfoModel?>(null); private set
    private var deleteLink: RemoteBillRef? = null
    val deletingRemote get() = pendingDelete != null && deleteLink != null
    private var deleting = false
    var confirmClear by mutableStateOf(false); private set

    private var loadJob: Job? = null
    private var pendingJob: Job? = null

    fun submit(bill: BillInfoModel) {
        if (submitting != null || bill.state == BillState.Synced) return
        submitting = bill.id
        viewModelScope.launch {
            try {
                runCatchingExceptCancel { BillTool.syncBill(bill.copy()) }
                    .onFailure { onError(R.string.buffer_submit_failed) }
                reload()
            } finally {
                submitting = null
            }
        }
    }

    fun reload(debounce: Boolean = false) {
        loadJob?.cancel()
        if (bidirectional != repo.capabilities.isBidirectionalMcp) {
            bidirectional = repo.capabilities.isBidirectionalMcp
            ledger = LedgerBillView(emptyList())
            state = null
            loaded = false
            cancelDelete()
            cancelClear()
        }
        if (!debounce) {
            pendingJob?.cancel()
            pendingJob = viewModelScope.launch {
                val rows = runCatchingExceptCancel { repo.uncommitted() }.getOrDefault(emptyList())
                ensureActive()
                pending = rows
            }
        }
        loadJob = viewModelScope.launch {
            if (debounce) delay(searchDebounceMs)
            val m = month
            val result = runCatchingExceptCancel {
                repo.ledgerView(billStates(if (bidirectional) BillState.Synced else state), m?.first, m?.second, keyword)
            }.getOrDefault(LedgerBillView(emptyList(), degraded = bidirectional))
            ensureActive()
            ledger = result
            loaded = true
        }
    }

    fun selectMonth(year: Int, month: Int) { this.month = year to month; reload() }
    fun selectAllTime() { month = null; reload() }
    fun selectState(s: BillState?) { state = s; reload() }

    fun openSearch() { searching = true }
    fun closeSearch() { searching = false; keyword = ""; reload() }
    fun search(text: String) { keyword = text; reload(debounce = true) }

    // 草稿保存后，重新按当前筛选查询才能重算所属日、顺序和可见性。
    fun updated(@Suppress("UNUSED_PARAMETER") bill: BillInfoModel) = reload()

    private fun removed(id: Long) {
        ledger = ledger.copy(groups = removeBill(groups, id), remoteLinks = ledger.remoteLinks - id)
    }

    fun requestDelete(bill: BillInfoModel) {
        if (deleting || pendingDelete != null || !canEdit(bill)) return
        deleteLink = linkFor(bill)
        pendingDelete = bill.copy()
        if (!bidirectional && !confirmDelete()) confirmDeletePending()
    }

    fun cancelDelete() {
        pendingDelete = null
        deleteLink = null
    }

    fun confirmDeletePending() {
        val bill = pendingDelete ?: return
        val link = deleteLink
        cancelDelete()
        if (!canEdit(bill) || link != linkFor(bill)) return
        deleting = true
        viewModelScope.launch {
            try {
                if (link != null) {
                    if (!repo.removeRemote(link)) {
                        onError(R.string.yimu_delete_failed)
                        return@launch
                    }
                } else repo.remove(bill.id)
                removed(bill.id)
                if (link != null) reload() else pending = pending.filterNot { it.bill.id == bill.id }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError(when ((e as? McpException)?.kind) {
                    McpException.Kind.TOOL -> R.string.yimu_delete_denied
                    McpException.Kind.AUTH, McpException.Kind.CONNECTION -> R.string.yimu_delete_unavailable
                    else -> R.string.yimu_delete_failed
                })
            } finally {
                deleting = false
            }
        }
    }

    fun requestClear() { if (!bidirectional) confirmClear = true }
    fun cancelClear() { confirmClear = false }
    fun clearAll() {
        confirmClear = false
        if (!bidirectional && !repo.capabilities.isBidirectionalMcp) viewModelScope.launch { repo.clear(); reload() }
    }
}
