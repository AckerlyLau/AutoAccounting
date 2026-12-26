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

package net.ankio.auto.http.api

import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.CategoryMapModel

object CategoryMapAPI {
    suspend fun list(page: Int, pageSize: Int, search: String = ""): List<CategoryMapModel> =
        coreCall(emptyList()) {
            val dao = Db.get().categoryMapDao()
            if (pageSize == 0) dao.loadWithoutLimit()
            else dao.loadWithLimit(pageSize, (page - 1) * pageSize, search.ifEmpty { null })
        }

    /** 订阅时取得当前库。Room 先发初始事件，此后只在映射表提交变更时重新读取。 */
    fun observeAll(): Flow<List<CategoryMapModel>> = flow {
        val db = Db.currentOrNull() ?: return@flow emit(emptyList())
        db.invalidationTracker.createFlow("CategoryMapModel").collect {
            emit(if (db.isOpen && db === Db.currentOrNull()) list(1, 0) else emptyList())
        }
    }.catch { emit(emptyList()) } // 恢复备份期间连接可能已关闭。

    suspend fun put(model: CategoryMapModel): Long = coreCall(0L) {
        val db = Db.get()
        db.withTransaction {
            val dao = db.categoryMapDao()
            val existing = dao.query(model.name)
            if (existing == null) dao.insert(model) else {
                existing.mapName = model.mapName
                dao.update(existing)
                existing.id
            }
        }
    }

    suspend fun remove(id: Long) = coreCall(Unit) { Db.get().categoryMapDao().delete(id) }
}
