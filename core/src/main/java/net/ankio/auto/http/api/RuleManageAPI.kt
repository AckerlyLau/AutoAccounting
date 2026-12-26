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

import androidx.annotation.VisibleForTesting
import androidx.room.withTransaction
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.CategoryMapModel
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.engine.JsExecutor
import org.ezbook.server.engine.RuleGenerator

object RuleManageAPI {
    @Volatile private var testCompiler: Pair<AppDatabase, (String) -> Unit>? = null

    /** 仅允许 Db.useForTest 注入的内存库，切换数据库后替身自动失效。 */
    @VisibleForTesting
    fun setRuleCompilerForTest(compiler: ((String) -> Unit)?) {
        testCompiler = compiler?.let {
            val db = Db.get()
            check(db.openHelper.databaseName == null)
            db to it
        }
    }

    suspend fun list(
        app: String, type: String, creator: String, page: Int, limit: Int, search: String = ""
    ): List<RuleModel> = coreCall(emptyList()) {
        Db.get().ruleDao().loadByAppAndFilters(
            limit, (page - 1) * limit, app.ifEmpty { null }, type.ifEmpty { null },
            search.ifEmpty { null }, creator
        )
    }

    suspend fun system(name: String): RuleModel? = coreCall(null) { Db.get().ruleDao().loadSystemRule(name) }

    /** 文件读取和解析由宿主完成。这里只提交完整的一批，任何失败均回滚。 */
    suspend fun applyRulePack(
        rules: List<RuleModel>, commonJs: String, categoryJs: String, categories: List<String>, version: String,
    ) {
        require(commonJs.isNotBlank() && categoryJs.isNotBlank() && version.isNotBlank())
        val names = categories.toSet()
        require(names.isNotEmpty() && names.size == categories.size && names.all { it.isNotBlank() && it == it.trim() })
        val incoming = rules.map { item ->
            RuleModel().apply {
                creator = item.creator
                systemRuleName = item.systemRuleName
                name = item.name
                app = item.app
                type = item.type
                js = item.js
                struct = item.struct
                enabled = item.enabled
                autoRecord = item.autoRecord
                updateAt = item.updateAt
            }
        }
        require(incoming.isNotEmpty() && incoming.distinctBy { it.name }.size == incoming.size)
        val incomingKeys = incoming.mapTo(hashSetOf()) { it.systemRuleName }
        require(incomingKeys.size == incoming.size)
        require(incoming.all {
            it.creator == "system" && RuleGenerator.validIdentifier(it.systemRuleName) && it.name.isNotBlank() &&
                it.js.isNotBlank() && it.app.isNotBlank() && it.type.isNotBlank()
        })
        try {
            val db = Db.get()
            val dao = db.ruleDao()
            val old = dao.systemSlots()
            val byName = old.asReversed().associateBy { it.systemRuleName }
            // 旧版按中文名识别。脚本改名时仍保留用户开关，但不能抢占本批其他规则的标识。
            val legacy = old.asReversed().filterNot { it.systemRuleName in incomingKeys }
                .associateBy { Triple(it.app, it.type, it.name) }
            val retained = mutableSetOf<Int>()
            for (rule in incoming) {
                val existing = byName[rule.systemRuleName] ?: legacy[Triple(rule.app, rule.type, rule.name)] ?: continue
                check(retained.add(existing.id))
                rule.id = existing.id
                rule.enabled = existing.enabled
            }
            val custom = db.categoryRuleDao().loadEnabled().map { it.js }
            preflight(db, commonJs, categoryJs, custom, incoming)
            db.withTransaction {
                // 预检不持有写锁。若期间优先级、开关或分类脚本发生变化，拒绝提交过期预检。
                check(Db.get() === db && dao.systemSlots() == old)
                check(db.categoryRuleDao().loadEnabled().map { it.js } == custom)
                for (rule in incoming) {
                    if (rule.id == 0) check(dao.insert(rule) > 0)
                    else check(dao.update(rule) == 1)
                }
                old.filterNot { it.id in retained }.forEach { check(dao.delete(it.id) == 1) }
                db.installCloudCategories(names)
                db.settingDao().apply {
                    set(Setting.JS_COMMON, commonJs)
                    set(Setting.JS_CATEGORY, categoryJs)
                    set(Setting.RULE_VERSION, version)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LinkageError) {
            throw IllegalStateException("Rule compiler unavailable")
        } catch (_: Exception) {
            throw IllegalStateException("Rule pack installation failed")
        }
    }

    private suspend fun preflight(
        db: AppDatabase, common: String, category: String, custom: List<String>, incoming: List<RuleModel>,
    ) = withContext(Dispatchers.Default) {
        val fixture = testCompiler?.takeIf { it.first === db }?.second
        JsExecutor().use { js ->
            suspend fun compile(code: String) {
                currentCoroutineContext().ensureActive()
                if (fixture == null) js.compileOnly(code) else fixture(code)
            }
            compile(common)
            compile(category)
            compile(RuleGenerator.buildCategoryJs(common, category, custom))
            // DAO 按 id 降序加载，新插入的行排在旧行之前。同一来源的启用和禁用规则分开运行。
            val ordered = incoming.filter { it.id == 0 }.asReversed() +
                incoming.filter { it.id != 0 }.sortedByDescending { it.id }
            for (group in ordered.groupBy { Triple(it.app, it.type, it.enabled) }.values) {
                for (rule in group) compile(RuleGenerator.buildRuleJs(common, listOf(rule)))
                if (group.size > 1) compile(RuleGenerator.buildRuleJs(common, group))
            }
            currentCoroutineContext().ensureActive()
        }
    }

    private suspend fun AppDatabase.installCloudCategories(names: Set<String>) {
        val gson = Gson()
        val json = settingDao().query(Setting.MANAGED_CATEGORIES)?.value
        val managed: Map<String, Long> = if (json == null) emptyMap() else
            gson.fromJson(json, object : TypeToken<Map<String, Long>>() {}.type)
        val next = mutableMapOf<String, Long>()
        val dao = categoryMapDao()
        val existing = dao.loadWithoutLimit().groupBy { it.name }
        // 从未接管无归属的同名项。用户删除重建或改写之后，原 ID 也不再由云端管理。
        for ((name, id) in managed) {
            val row = existing[name]?.singleOrNull() ?: continue
            if (row.id != id || row.mapName != name) continue
            if (name in names) next[name] = id else check(dao.delete(id) == 1)
        }
        for (name in names) {
            if (name in existing) continue
            val id = dao.insert(CategoryMapModel().also { it.name = name; it.mapName = name })
            check(id > 0)
            next[name] = id
        }
        settingDao().set(Setting.MANAGED_CATEGORIES, gson.toJson(next))
    }

    suspend fun put(rule: RuleModel): Int = coreCall(0) {
        if (rule.id == 0) Db.get().ruleDao().insert(rule).toInt() else {
            Db.get().ruleDao().update(rule)
            rule.id
        }
    }

    suspend fun add(rule: RuleModel): Int = coreCall(0) { Db.get().ruleDao().insert(rule).toInt() }
    suspend fun update(rule: RuleModel) = coreCall(Unit) { Db.get().ruleDao().update(rule) }
    suspend fun delete(id: Int) = coreCall(Unit) { Db.get().ruleDao().delete(id) }

    suspend fun updateAllAutoRecord(autoRecord: Boolean) = coreCall(Unit) {
        Db.get().ruleDao().updateAllAutoRecord(autoRecord)
    }

    suspend fun apps(): JsonObject = coreCall(JsonObject()) { Db.get().ruleDao().queryApps().counts() }
}
