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

package net.ankio.auto.ui.screen.asset

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.ezbook.server.tools.runCatchingExceptCancel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.http.api.AssetsAPI
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.db.model.AssetsModel

interface AssetRepository {
    suspend fun list(): List<AssetsModel>
    suspend fun save(asset: AssetsModel)
    suspend fun updateOrder(rows: List<AssetsModel>) { rows.forEach { save(it) } }
    suspend fun delete(id: Long)

    object Default : AssetRepository {
        override suspend fun list() = AssetsAPI.list()
        override suspend fun save(asset: AssetsModel) { check(AssetsAPI.save(asset, keepOrder = true) > 0) }
        override suspend fun updateOrder(rows: List<AssetsModel>) { check(AssetsAPI.swapOrder(rows.first().id, rows.last().id)) }
        override suspend fun delete(id: Long) { check(AssetsAPI.delete(id) == id) }
    }
}

fun assetTypeName(t: AssetsType) = when (t) {
    AssetsType.NORMAL -> R.string.type_normal
    AssetsType.CREDIT -> R.string.type_credit
    AssetsType.BORROWER -> R.string.type_borrower
    AssetsType.CREDITOR -> R.string.type_creditor
}

/** 按类型筛选（null = 全部），类型分组、组内按 sort */
fun arrangeAssets(all: List<AssetsModel>, type: AssetsType?) =
    all.filter { type == null || it.type == type }.sortedWith(compareBy<AssetsModel> { it.type.ordinal }.thenBy { it.sort })

/** 只允许同类型相邻项交换 */
fun canMove(list: List<AssetsModel>, from: Int, to: Int) =
    from in list.indices && to in list.indices && list[from].type == list[to].type

class AssetViewModel(
    private val repo: AssetRepository = AssetRepository.Default,
    private val notify: (Int) -> Unit = {},
) : ViewModel() {
    var type by mutableStateOf<AssetsType?>(null); private set
    var items by mutableStateOf<List<AssetsModel>>(emptyList()); private set
    var loaded by mutableStateOf(false); private set
    var pendingDelete by mutableStateOf<AssetsModel?>(null); private set

    private val writes = Mutex()
    private var loading: kotlinx.coroutines.Job? = null

    fun reload() {
        loading?.cancel()
        loading = viewModelScope.launch {
            runCatchingExceptCancel { writes.withLock { repo.list() } }
                .onSuccess { items = arrangeAssets(it, type) }
                .onFailure { notify(R.string.update_error) }
            loaded = true
        }
    }

    fun filter(t: AssetsType?) { type = t; reload() }

    /** 移动后按当前顺序重写同类型资产的 sort 并保存 */
    fun move(index: Int, delta: Int) {
        val to = index + delta
        if (delta !in listOf(-1, 1) || !canMove(items, index, to)) return
        fun AssetsModel.withOrder(order: Int) = AssetsModel().also {
            it.id = id
            it.name = name
            it.icon = icon
            it.sort = order
            it.type = type
            it.extras = extras
            it.currency = currency
        }
        val left = minOf(index, to)
        val right = maxOf(index, to)
        val a = items[left]
        val b = items[right]
        val changed = listOf(b.withOrder(a.sort), a.withOrder(b.sort))
        items = items.toMutableList().apply { set(left, changed[0]); set(right, changed[1]) }
        viewModelScope.launch {
            runCatchingExceptCancel { writes.withLock { repo.updateOrder(changed) } }
                .onSuccess { if (a.sort == b.sort) reload() }
                .onFailure { reload(); notify(R.string.update_error) }
        }
    }

    fun requestDelete(a: AssetsModel) { pendingDelete = a }
    fun cancelDelete() { pendingDelete = null }
    fun confirmDelete() {
        val a = pendingDelete ?: return
        pendingDelete = null
        viewModelScope.launch {
            runCatchingExceptCancel { writes.withLock { repo.delete(a.id) } }
                .onSuccess { notify(R.string.delete_asset_success) }
                .onFailure { notify(R.string.update_error) }
            reload()
        }
    }
}
