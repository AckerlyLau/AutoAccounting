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
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.CategoryModel

object CategoryAPI {
    suspend fun list(bookID: String, type: BillType, parent: String): List<CategoryModel> =
        coreCall(emptyList()) { Db.get().categoryDao().load(bookID, type.name, parent) }

    suspend fun getByName(name: String, bookID: String = "", type: String = ""): CategoryModel? =
        coreCall(null) {
            if (name.isEmpty()) null else Db.get().categoryDao()
                .getByName(bookID.ifEmpty { null }, type.ifEmpty { null }, name)
        }

    suspend fun put(data: List<CategoryModel>, md5: String) = coreCall(Unit) {
        Db.get().categoryDao().put(data.toTypedArray())
        SettingAPI.set(Setting.HASH_CATEGORY, md5)
    }

    suspend fun save(category: CategoryModel): Long = coreCall(0L) {
        val db = Db.get()
        val dao = db.categoryDao()
        if (category.id == 0L) db.withTransaction {
            val id = dao.insert(category)
            val saved = checkNotNull(dao.getById(id))
            saved.remoteId = id.toString()
            dao.update(saved)
            id
        } else if (dao.update(category) > 0) category.id else 0L
    }

    suspend fun delete(categoryId: Long): Long = coreCall(0L) {
        if (categoryId > 0 && Db.get().categoryDao().delete(categoryId) > 0) categoryId else 0L
    }

    suspend fun getById(categoryId: Long): CategoryModel? = coreCall(null) {
        if (categoryId > 0) Db.get().categoryDao().getById(categoryId) else null
    }
}
