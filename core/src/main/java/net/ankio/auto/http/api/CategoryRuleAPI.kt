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
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.CategoryRuleModel

object CategoryRuleAPI {
    suspend fun list(page: Int = 1, limit: Int = 10): List<CategoryRuleModel> =
        coreCall(emptyList()) { Db.get().categoryRuleDao().load(limit, (page - 1) * limit) }

    suspend fun put(model: CategoryRuleModel): Long = coreCall(0L) {
        val db = Db.get()
        db.withTransaction {
            val dao = db.categoryRuleDao()
            val rule = CategoryRuleModel().apply {
                id = model.id
                creator = model.creator
                element = model.element
                enabled = model.enabled
                js = model.js
                sort = model.sort
            }
            if (rule.id == 0L && rule.creator == "system") {
                val (item, name) = extractShopKeys(rule.element)
                if (item.isEmpty() && name.isEmpty()) return@withTransaction 0L
                dao.loadByCreator(rule.creator).firstOrNull { sameShopKeys(it.element, item, name) }
                    ?.let { rule.id = it.id }
            }
            if (rule.id == 0L) dao.insert(rule) else {
                dao.update(rule)
                rule.id
            }
        }
    }

    suspend fun remove(id: Long) = coreCall(Unit) { Db.get().categoryRuleDao().delete(id) }

    suspend fun updateSort(rows: List<CategoryRuleModel>): Boolean = coreCall(false) {
        val db = Db.get()
        db.withTransaction {
            rows.forEach { check(db.categoryRuleDao().updateSort(it.id, it.sort) == 1) }
        }
        true
    }
}

private fun extractShopKeys(elementJson: String): Pair<String, String> {
    return try {
        val listType = object : TypeToken<MutableList<HashMap<String, Any>>>() {}.type
        val list: MutableList<HashMap<String, Any>> =
            Gson().fromJson(elementJson, listType) ?: mutableListOf()
        if (list.isNotEmpty()) list.removeAt(list.lastIndex)
        var item = ""
        var name = ""
        for (m in list) {
            val type = m["type"]?.toString() ?: continue
            val content = m["content"]?.toString() ?: ""
            if (type == "shopItem") item = content
            if (type == "shopName") name = content
        }
        item to name
    } catch (e: Exception) {
        "" to ""
    }
}

/**
 * 判断 element 是否与指定 shopItem/shopName 键相同
 */
private fun sameShopKeys(elementJson: String, shopItem: String, shopName: String): Boolean {
    val (item, name) = extractShopKeys(elementJson)
    return item == shopItem && name == shopName
}
