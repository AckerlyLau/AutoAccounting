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
    suspend fun remove(id: Long)
    suspend fun linkedReceipt(id: Long): String? = null
    suspend fun removeLinked(bill: BillInfoModel, receipt: String) { error("No remote bill") }
    suspend fun clear()

    object Default : BillRepository {
        override suspend fun grouped(states: List<String>, year: Int?, month: Int?, keyword: String) =
            BillAPI.listGrouped(states.toMutableList(), year, month, keyword)
        override suspend fun linkedReceipt(id: Long) =
            if (PrefManager.yimuMcpEnabled) YiMuMcpAPI.deletableWrite(id)?.writeLogId else null
        override suspend fun removeLinked(bill: BillInfoModel, receipt: String) =
            AppAdapterManager.deleteLinkedBill(bill, receipt)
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
    var groups by mutableStateOf<List<OrderGroup>>(emptyList()); private set
    var loaded by mutableStateOf(false); private set
    /** null 表示全部时间 */
    var month by mutableStateOf<Pair<Int, Int>?>(now.get(Calendar.YEAR) to now.get(Calendar.MONTH) + 1); private set
    var state by mutableStateOf<BillState?>(null); private set
    var keyword by mutableStateOf(""); private set
    var searching by mutableStateOf(false); private set
    var pendingDelete by mutableStateOf<BillInfoModel?>(null); private set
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
            groups = runCatching { repo.grouped(billStates(state), m?.first, m?.second, keyword) }.getOrDefault(emptyList())
            loaded = true
        }
    }

    fun selectMonth(year: Int, month: Int) { this.month = year to month; reload() }
    fun selectAllTime() { month = null; reload() }
    fun selectState(s: BillState?) { state = s; reload() }

    fun openSearch() { searching = true }
    fun closeSearch() { searching = false; keyword = ""; reload() }
    fun search(text: String) { keyword = text; reload(debounce = true) }

    fun updated(bill: BillInfoModel) { groups = replaceBill(groups, bill) }

    fun requestDelete(bill: BillInfoModel) {
        if (deleting || pendingDelete != null) return
        val expected = bill.copy()
        deleting = true
        viewModelScope.launch {
            try {
                val receipt = repo.linkedReceipt(expected.id)
                // 即使普通删单免确认，有远端关联时也让用户选择，默认只删本地。
                if (receipt != null || confirmDelete()) {
                    deleteReceipt = receipt
                    deleteRemote = false
                    pendingDelete = expected
                } else {
                    repo.remove(expected.id)
                    groups = removeBill(groups, expected.id)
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
        deleteReceipt = null
        deleteRemote = false
    }

    fun confirmDeletePending() {
        val bill = pendingDelete ?: return
        val receipt = deleteReceipt.takeIf { deleteRemote }
        cancelDelete()
        deleting = true
        viewModelScope.launch {
            try {
                if (receipt != null) repo.removeLinked(bill, receipt) else repo.remove(bill.id)
                groups = removeBill(groups, bill.id)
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
