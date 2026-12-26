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
import org.ezbook.server.db.model.AppDataModel

object AppDataAPI {
    suspend fun get(id: Long): AppDataModel? = coreCall(null) { Db.get().dataDao().byId(id) }

    suspend fun list(
        app: String, type: String, match: Boolean?, page: Int, limit: Int, search: String
    ): List<AppDataModel> = coreCall(emptyList()) {
        Db.get().dataDao().load(limit, (page - 1) * limit, app, match, type.ifEmpty { null }, search.ifEmpty { null })
    }

    suspend fun clear() = coreCall(Unit) { Db.get().dataDao().clear() }
    suspend fun clearOld() = coreCall(Unit) { Db.get().dataDao().clearOld() }

    suspend fun put(data: AppDataModel) = coreCall(Unit) {
        val dao = Db.get().dataDao()
        if (data.id == 0L) dao.insert(data) else dao.update(data)
        Unit
    }

    suspend fun delete(id: Long) = coreCall(Unit) { Db.get().dataDao().delete(id) }

    suspend fun apps(): JsonObject = coreCall(JsonObject()) { Db.get().dataDao().queryApps().counts() }
}

internal fun List<String>.counts(): JsonObject {
    val result = JsonObject()
    groupingBy { it }.eachCount().forEach { (name, count) -> result.addProperty(name, count) }
    return result
}
