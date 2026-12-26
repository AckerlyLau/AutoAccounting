/*
 * Copyright (C) 2024 ankio(ankio@ankio.net)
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
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.TagModel

object TagAPI {
    private val dao get() = Db.get().tagDao()

    suspend fun list(page: Int, pageSize: Int, searchKeyword: String = ""): List<TagModel> =
        coreCall(emptyList()) {
            val offset = (page - 1) * pageSize
            when {
                pageSize == 0 -> dao.list()
                searchKeyword.isNotEmpty() -> dao.search(searchKeyword, pageSize, offset)
                else -> dao.load(pageSize, offset)
            }
        }

    suspend fun all(): List<TagModel> = list(1, 0)

    private fun response(code: Int, message: String) = JsonObject().apply {
        addProperty("code", code)
        addProperty("msg", message)
    }

    suspend fun put(model: TagModel): JsonObject = coreCall(response(500, "标签保存失败")) {
        Db.get().withTransaction {
            val existing = dao.queryByName(model.name)
            if (existing != null && existing.id != model.id) {
                return@withTransaction response(400, "标签名称已存在")
            }
            val id = if (model.id == 0L) dao.insert(model) else {
                dao.update(model)
                model.id
            }
            response(200, "OK").apply { addProperty("data", id) }
        }
    }

    suspend fun remove(id: Long) = coreCall(Unit) { dao.delete(id) }
    suspend fun getById(id: Long): TagModel? = coreCall(null) { dao.query(id) }
    suspend fun count(): Int = coreCall(0) { dao.count() }

    suspend fun checkNameAvailable(name: String, excludeId: Long = 0): Boolean = coreCall(false) {
        val existing = dao.queryByName(name)
        existing == null || existing.id == excludeId
    }

    suspend fun getGroups(): List<String> = all().map { it.group.ifEmpty { "其他" } }
        .distinct().sortedBy { it != "其他" }

    suspend fun batchInsert(tags: List<TagModel>, md5: String = ""): JsonObject =
        coreCall(response(500, "标签批量导入失败")) {
            if (tags.isEmpty()) return@coreCall response(400, "标签列表不能为空")
            val db = Db.get()
            val ids = db.withTransaction {
                val names = dao.list().mapTo(mutableSetOf()) { it.name }
                val rows = tags.filter { names.add(it.name) }.map { tag ->
                    TagModel().apply { name = tag.name; group = tag.group }
                }
                val inserted = dao.batchInsert(rows)
                if (md5.isNotEmpty()) db.settingDao().set(Setting.HASH_TAG, md5)
                inserted
            }
            response(200, "OK").apply {
                add("insertedIds", JsonArray().apply { ids.forEach { add(it) } })
                addProperty("count", ids.size)
            }
        }
}
