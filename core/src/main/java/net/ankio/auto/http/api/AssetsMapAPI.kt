/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.auto.http.api

import androidx.room.withTransaction
import org.ezbook.server.analysis.reapplyAssetMappingToHistoryData
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.AssetsMapModel

object AssetsMapAPI {
    suspend fun swapOrder(firstId: Long, secondId: Long): Boolean = coreCall(false) {
        Db.get().assetsMapDao().swapOrder(firstId, secondId)
    }

    private val dao get() = Db.get().assetsMapDao()

    suspend fun list(page: Int, pageSize: Int, searchKeyword: String = ""): List<AssetsMapModel> =
        coreCall(emptyList()) {
            val offset = (page - 1) * pageSize
            when {
                pageSize == 0 -> dao.list()
                searchKeyword.isEmpty() -> dao.load(pageSize, offset)
                else -> dao.list().filter {
                    it.name.contains(searchKeyword, true) || it.mapName.contains(searchKeyword, true)
                }.drop(offset).take(pageSize)
            }
        }

    suspend fun empty(): List<AssetsMapModel> = coreCall(emptyList()) { dao.empty() }
    suspend fun put(model: AssetsMapModel, keepOrder: Boolean = false): Long = coreCall(0L) {
        dao.put(model, keepOrder)
    }
    suspend fun remove(id: Long) = coreCall(Unit) { dao.delete(id) }
    suspend fun getByName(account: String): AssetsMapModel? = coreCall(null) { dao.query(account) }

    suspend fun reapply(): Boolean = coreCall(false) {
        reapplyAssetMappingToHistoryData()
    }

    suspend fun updateSort(items: List<SortItem>): Boolean = coreCall(false) {
        Db.get().withTransaction {
            items.forEach { item ->
                dao.query(item.name)?.let { model ->
                    model.sort = item.sort
                    dao.update(model)
                }
            }
        }
        true
    }

    data class SortItem(val name: String, val sort: Int)
}
