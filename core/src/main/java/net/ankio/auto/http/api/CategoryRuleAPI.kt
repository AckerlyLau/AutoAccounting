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
    suspend fun swapOrder(firstId: Long, secondId: Long): Boolean = coreCall(false) {
        Db.get().categoryRuleDao().swapOrder(firstId, secondId)
    }

    suspend fun list(page: Int = 1, limit: Int = 10): List<CategoryRuleModel> =
        coreCall(emptyList()) { Db.get().categoryRuleDao().load(limit, (page - 1) * limit) }

    suspend fun put(model: CategoryRuleModel, keepOrder: Boolean = false): Long = coreCall(0L) {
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
                val keys = extractShopKeys(rule.element) ?: return@withTransaction 0L
                dao.loadByCreator(rule.creator).firstOrNull { extractShopKeys(it.element) == keys }
                    ?.let {
                        rule.id = it.id
                        rule.sort = it.sort
                    }
            }
            if (rule.id == 0L) dao.insert(rule) else {
                if (keepOrder) rule.sort = dao.currentSort(rule.id) ?: return@withTransaction 0L
                check(dao.update(rule) == 1)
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

private data class ShopKeys(val item: String, val name: String, val directions: List<String>)

private fun extractShopKeys(elementJson: String): ShopKeys? = runCatching {
    val type = object : TypeToken<List<Map<String, Any>>>() {}.type
    val rows = Gson().fromJson<List<Map<String, Any>>>(elementJson, type).dropLast(1)
    fun content(field: String) = rows.lastOrNull { it["type"] == field }?.get("content") as? String ?: ""
    val item = content("shopItem")
    val name = content("shopName")
    if (item.isBlank() && name.isBlank()) return null
    // 旧版没有方向的记录不能被有方向的新规则替换。旧版显式 JS 只识别固定的两种等式。
    val directions = rows.filter { it["type"] == "type" || it["type"] == "billType" }.map {
        when (it["billType"]) {
            "Income", "Expend" -> it["billType"].toString()
            null -> when (it["js"]) {
                "type === 'Income'" -> "Income"
                "type === 'Expend'" -> "Expend"
                else -> return null
            }
            else -> return null
        }
    }
    ShopKeys(item, name, directions)
}.getOrNull()
