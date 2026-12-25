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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import org.ezbook.server.ledger.yimu.LedgerBillView
import org.ezbook.server.ledger.yimu.RemoteBillRef
import org.ezbook.server.ledger.yimu.YiMuLedgerReader
import org.ezbook.server.tools.runCatchingExceptCancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.adapter.AppAdapterManager
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.ledger.mcp.McpException
import net.ankio.auto.ui.models.OrderGroup
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.BillInfoModel
import java.util.Calendar

interface BillRepository {
    /** year/month 为空表示全部时间 */
    suspend fun grouped(states: List<String>, year: Int?, month: Int?, keyword: String): List<OrderGroup>
    suspend fun ledgerView(states: List<String>, year: Int?, month: Int?, keyword: String) =
        LedgerBillView(grouped(states, year, month, keyword))
    suspend fun removeRemoteOnly(remoteId: String) { error("No remote ledger") }
    suspend fun remove(id: Long)
    suspend fun linkedReceipt(id: Long): String? = null
    suspend fun removeLinked(bill: BillInfoModel, receipt: String) { error("No remote bill") }
    suspend fun clear()

    object Default : BillRepository {
        override suspend fun grouped(states: List<String>, year: Int?, month: Int?, keyword: String) =
            ledgerView(states, year, month, keyword).groups

        override suspend fun ledgerView(states: List<String>, year: Int?, month: Int?, keyword: String) =
            if (PrefManager.usesYiMuLedger()) {
                YiMuLedgerReader(PrefManager.yimuConfig()).listGrouped(states, year, month, keyword)
            } else LedgerBillView(BillAPI.listGrouped(states.toMutableList(), year, month, keyword))

        suspend fun recent(): LedgerBillView {
            if (PrefManager.usesYiMuLedger()) return YiMuLedgerReader(PrefManager.yimuConfig()).recent()
            val cal = Calendar.getInstance()
            return ledgerView(billStates(null), cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, "")
        }

        override suspend fun linkedReceipt(id: Long) =
            if (PrefManager.usesYiMuLedger()) YiMuMcpAPI.deletableWrite(id)?.writeLogId else null
        override suspend fun removeLinked(bill: BillInfoModel, receipt: String) {
            check(PrefManager.usesYiMuLedger())
            AppAdapterManager.deleteLinkedBill(bill, receipt)
        }
        override suspend fun removeRemoteOnly(remoteId: String) {
            check(PrefManager.usesYiMuLedger())
            YiMuMcpAPI.deleteRemoteOnlyBill(PrefManager.yimuConfig(), remoteId)
        }
        override suspend fun remove(id: Long) { BillAPI.remove(id) }
        override suspend fun clear() { BillAPI.clear() }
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
    private val onDeleteFailure: (Int) -> Unit = {},
) : ViewModel() {
    private var ledger by mutableStateOf(LedgerBillView(emptyList()))
    val groups get() = ledger.groups
    val degraded get() = ledger.degraded
    val boundedWindow get() = ledger.fromRemote && month == null
    fun linkFor(bill: BillInfoModel) = ledger.remoteLinks[bill.id]
    var loaded by mutableStateOf(false); private set
    /** null 表示全部时间 */
    var month by mutableStateOf<Pair<Int, Int>?>(now.get(Calendar.YEAR) to now.get(Calendar.MONTH) + 1); private set
    var state by mutableStateOf<BillState?>(null); private set
    var keyword by mutableStateOf(""); private set
    var searching by mutableStateOf(false); private set
    var pendingDelete by mutableStateOf<BillInfoModel?>(null); private set
    private var deleteLink: RemoteBillRef? = null
    val deletingRemoteOnly get() = pendingDelete != null && deleteLink?.remoteOnly == true
    private var deleteReceipt by mutableStateOf<String?>(null)
    val canDeleteRemote get() = deleteReceipt != null
    var deleteRemote by mutableStateOf(false); private set
    private var deleting = false
    var confirmClear by mutableStateOf(false); private set

    private var loadJob: Job? = null

    fun reload(debounce: Boolean = false) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            if (debounce) delay(searchDebounceMs)
            val m = month
            val result = runCatchingExceptCancel {
                repo.ledgerView(billStates(state), m?.first, m?.second, keyword)
            }.getOrDefault(LedgerBillView(emptyList()))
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

    fun updated(bill: BillInfoModel) {
        if (ledger.fromRemote || degraded || bill.id < 0) reload()
        else ledger = ledger.copy(groups = replaceBill(groups, bill))
    }

    private fun removed(id: Long) {
        ledger = ledger.copy(groups = removeBill(groups, id), remoteLinks = ledger.remoteLinks - id)
    }

    fun requestDelete(bill: BillInfoModel) {
        if (deleting || pendingDelete != null) return
        val link = linkFor(bill)
        if (bill.id < 0 && link?.remoteOnly != true) return
        val expected = bill.copy()
        deleting = true
        viewModelScope.launch {
            try {
                val receipt = if (link?.remoteOnly == true) null else repo.linkedReceipt(expected.id)
                if (receipt != null && link != null) check(receipt == link.writeLogId)
                // 即使普通删单免确认，有远端关联时也让用户选择，默认只删本地。
                if (link?.remoteOnly == true || receipt != null || confirmDelete()) {
                    deleteLink = link
                    deleteReceipt = receipt
                    deleteRemote = false
                    pendingDelete = expected
                } else {
                    repo.remove(expected.id)
                    removed(expected.id)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onDeleteFailure(R.string.yimu_delete_failed)
            } finally {
                deleting = false
            }
        }
    }

    fun selectRemoteDelete(selected: Boolean) { deleteRemote = selected && canDeleteRemote }

    fun cancelDelete() {
        pendingDelete = null
        deleteLink = null
        deleteReceipt = null
        deleteRemote = false
    }

    fun confirmDeletePending() {
        val bill = pendingDelete ?: return
        val link = deleteLink
        val receipt = deleteReceipt.takeIf { deleteRemote }
        cancelDelete()
        deleting = true
        viewModelScope.launch {
            try {
                when {
                    link?.remoteOnly == true -> repo.removeRemoteOnly(link.remoteId)
                    receipt != null -> repo.removeLinked(link?.localSnapshot ?: bill, receipt)
                    else -> repo.remove(bill.id)
                }
                removed(bill.id)
                if (link?.remoteOnly == true || receipt != null) reload()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onDeleteFailure(when ((e as? McpException)?.kind) {
                    McpException.Kind.TOOL -> R.string.yimu_delete_denied
                    McpException.Kind.AUTH, McpException.Kind.CONNECTION -> R.string.yimu_delete_unavailable
                    else -> R.string.yimu_delete_failed
                })
            } finally {
                deleting = false
            }
        }
    }
    fun requestClear() { confirmClear = true }
    fun cancelClear() { confirmClear = false }
    fun clearAll() {
        confirmClear = false
        viewModelScope.launch { repo.clear(); reload() }
    }
}
