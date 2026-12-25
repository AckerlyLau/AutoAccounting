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

import com.google.gson.JsonObject
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.RuleModel

object RuleManageAPI {
    suspend fun list(
        app: String, type: String, creator: String, page: Int, limit: Int, search: String = ""
    ): List<RuleModel> = coreCall(emptyList()) {
        Db.get().ruleDao().loadByAppAndFilters(
            limit, (page - 1) * limit, app.ifEmpty { null }, type.ifEmpty { null },
            search.ifEmpty { null }, creator
        )
    }

    suspend fun system(name: String): RuleModel? = coreCall(null) { Db.get().ruleDao().loadSystemRule(name) }

    suspend fun deleteSystemRule() = coreCall(Unit) {
        Db.get().ruleDao().deleteSystemRule(System.currentTimeMillis() - 5 * 60_000L)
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
