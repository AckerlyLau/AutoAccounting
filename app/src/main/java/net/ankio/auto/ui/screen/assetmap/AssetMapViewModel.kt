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

package net.ankio.auto.ui.screen.assetmap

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
import net.ankio.auto.http.api.AssetsMapAPI
import net.ankio.auto.ui.screen.common.PagedList
import org.ezbook.server.db.model.AssetsMapModel

interface AssetMapRepository {
    suspend fun list(page: Int, pageSize: Int): List<AssetsMapModel>
    suspend fun put(model: AssetsMapModel)
    suspend fun remove(id: Long)
    suspend fun updateSort(items: List<AssetsMapAPI.SortItem>)
    suspend fun swapOrder(first: Long, second: Long, order: List<AssetsMapAPI.SortItem>) = updateSort(order)
    suspend fun reapply()

    object Default : AssetMapRepository {
        override suspend fun list(page: Int, pageSize: Int) = AssetsMapAPI.list(page, pageSize)
        override suspend fun put(model: AssetsMapModel) { check(AssetsMapAPI.put(model, keepOrder = true) > 0) }
        override suspend fun remove(id: Long) { AssetsMapAPI.remove(id) }
        override suspend fun updateSort(items: List<AssetsMapAPI.SortItem>) {
            check(AssetsMapAPI.updateSort(items))
        }
        override suspend fun swapOrder(first: Long, second: Long, order: List<AssetsMapAPI.SortItem>) {
            check(AssetsMapAPI.swapOrder(first, second))
        }
        override suspend fun reapply() { check(AssetsMapAPI.reapply()) }
    }
}

class AssetMapViewModel(
    private val repo: AssetMapRepository = AssetMapRepository.Default,
    private val notify: (Int) -> Unit = {},
) : ViewModel() {
    private val writes = Mutex()
    private var pendingChanges = 0
    private var changed = false
    val dirty get() = changed || pendingChanges > 0
    val list = PagedList(viewModelScope) { page, size -> writes.withLock { repo.list(page, size) } }

    var pendingDelete by mutableStateOf<AssetsMapModel?>(null); private set
    var confirmReapply by mutableStateOf(false); private set
    var reapplying by mutableStateOf(false); private set

    init { list.reload() }

    private fun change(block: suspend () -> Unit) {
        pendingChanges++
        viewModelScope.launch {
            try {
                runCatchingExceptCancel {
                    writes.withLock { block(); changed = true }
                }.onFailure { list.reload(); notify(R.string.update_error) }
            } finally {
                pendingChanges--
            }
        }
    }

    fun save(model: AssetsMapModel) = change { repo.put(model); list.reload() }

    fun move(index: Int, delta: Int) {
        val to = index + delta
        if (delta !in listOf(-1, 1) || index !in list.items.indices || to !in list.items.indices) return
        val a = list.items[index]
        val b = list.items[to]
        val sort = a.sort
        a.sort = b.sort
        b.sort = sort
        list.move(index, to)
        val changed = list.items.subList(minOf(index, to), maxOf(index, to) + 1)
            .map { AssetsMapAPI.SortItem(it.name, it.sort) }
        change {
            repo.swapOrder(a.id, b.id, changed)
            if (a.sort == b.sort) list.reload()
        }
    }

    fun requestDelete(m: AssetsMapModel) { pendingDelete = m }
    fun cancelDelete() { pendingDelete = null }
    fun confirmDelete() {
        val m = pendingDelete ?: return
        pendingDelete = null
        list.removeWhere { it.id == m.id }
        change { repo.remove(m.id) }
    }

    fun requestReapply() { confirmReapply = true }
    fun cancelReapply() { confirmReapply = false }
    fun reapply() {
        confirmReapply = false
        if (reapplying) return
        reapplying = true
        viewModelScope.launch {
            try {
                val result = applyChanges(manual = true)
                notify(if (result) R.string.reapply_success else R.string.reapply_failed)
            } finally {
                reapplying = false
            }
        }
    }

    suspend fun applyChanges(manual: Boolean = false): Boolean = writes.withLock {
        if (!manual && !changed) return@withLock true
        runCatchingExceptCancel {
            repo.reapply()
            changed = false
        }.isSuccess
    }
}
