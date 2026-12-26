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

package net.ankio.auto.ui.screen.category

import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import org.ezbook.server.tools.runCatchingExceptCancel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import net.ankio.auto.R
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.db.model.CategoryModel

interface CategoryRepository {
    suspend fun list(bookRemoteId: String, type: BillType, parentRemoteId: String): List<CategoryModel>
    /** 返回被删除的 id，<=0 表示失败 */
    suspend fun delete(id: Long): Long
    suspend fun restoreDefaults(book: BookNameModel)
}

sealed interface CategoryMessage {
    data class Info(val res: Int) : CategoryMessage
    data class Error(val res: Int) : CategoryMessage
}

/** 跳转编辑页所需参数（与 CategoryEditPage 的 Bundle 键一一对应） */
data class CategoryEditTarget(val categoryId: Long, val parentId: String, val parentName: String)

class CategoryViewModel(
    initialBook: BookNameModel,
    private val repo: CategoryRepository,
    private val notify: (CategoryMessage) -> Unit = {},
) : ViewModel() {
    var book by mutableStateOf(initialBook); private set
    var type by mutableStateOf(BillType.Expend); private set
    var parents by mutableStateOf<List<CategoryModel>>(emptyList()); private set
    var loaded by mutableStateOf(false); private set
    /** 已展开的一级分类 remoteId -> 二级分类 */
    var children by mutableStateOf<Map<String, List<CategoryModel>>>(emptyMap()); private set
    var pendingDelete by mutableStateOf<CategoryModel?>(null); private set
    var confirmRestore by mutableStateOf(false); private set

    private var refreshJob: Job? = null
    private val childJobs = mutableMapOf<String, Job>()

    fun refresh() {
        refreshJob?.cancel()
        childJobs.values.forEach { it.cancel() }
        childJobs.clear()
        val bookId = book.remoteId
        val direction = type
        refreshJob = viewModelScope.launch {
            val rows = runCatchingExceptCancel { repo.list(bookId, direction, "-1") }.getOrDefault(emptyList())
            ensureActive()
            if (bookId != book.remoteId || direction != type) return@launch
            parents = rows
            loaded = true
            children = children.filterKeys { k -> rows.any { it.remoteId == k } }
            children.keys.forEach { loadChildren(it) }
        }
    }

    private fun loadChildren(key: String) {
        childJobs.remove(key)?.cancel()
        val bookId = book.remoteId
        val direction = type
        childJobs[key] = viewModelScope.launch {
            val rows = runCatchingExceptCancel { repo.list(bookId, direction, key) }.getOrDefault(emptyList())
            ensureActive()
            if (bookId == book.remoteId && direction == type && key in children) {
                children = children + (key to rows)
            }
        }
    }

    private fun reset() {
        parents = emptyList()
        children = emptyMap()
        loaded = false
        refresh()
    }

    fun switchBook(b: BookNameModel) { book = b; reset() }
    fun selectType(t: BillType) { if (t != type) { type = t; reset() } }

    fun toggle(parent: CategoryModel) {
        val key = parent.remoteId
        if (key in children) {
            childJobs.remove(key)?.cancel()
            children = children - key
        } else if (parents.any { it.remoteId == key }) {
            children = children + (key to emptyList())
            loadChildren(key)
        }
    }

    fun editTarget(c: CategoryModel?, parent: CategoryModel? = null) = when {
        c != null -> CategoryEditTarget(c.id, c.remoteParentId, parent?.name.orEmpty())
        parent != null -> CategoryEditTarget(0, parent.remoteId, parent.name.orEmpty())
        else -> CategoryEditTarget(0, "-1", "")
    }

    fun requestDelete(c: CategoryModel) { pendingDelete = c }
    fun cancelDelete() { pendingDelete = null }
    fun confirmDelete() {
        val c = pendingDelete ?: return
        pendingDelete = null
        viewModelScope.launch {
            val id = runCatching { repo.delete(c.id) }.getOrDefault(0L)
            if (id > 0) { notify(CategoryMessage.Info(R.string.delete_category_success)); refresh() }
            else notify(CategoryMessage.Error(R.string.delete_failed))
        }
    }

    fun requestRestore() { confirmRestore = true }
    fun cancelRestore() { confirmRestore = false }
    fun restoreDefaults() {
        confirmRestore = false
        viewModelScope.launch {
            repo.restoreDefaults(book)
            notify(CategoryMessage.Info(R.string.restore_default_categories_success))
            children = emptyMap()
            refresh()
        }
    }
}
