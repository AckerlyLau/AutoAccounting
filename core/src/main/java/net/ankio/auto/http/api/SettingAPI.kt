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

import org.ezbook.server.constant.Setting
import org.ezbook.server.db.Db
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.db.model.SettingModel

object SettingAPI {
    private val deviceKeys = Setting.localOnlyKeys
    private val reserved = Setting.reservedKeys

    suspend fun clearLocalSecrets() = coreCall(Unit) {
        Db.get().settingDao().deleteKeys(deviceKeys)
    }

    suspend fun get(key: String, default: String): String = coreCall(default) {
        if (key in reserved) default else Db.get().settingDao().query(key)?.value ?: default
    }

    suspend fun set(key: String, value: String) = coreCall(Unit) {
        require(key.isNotEmpty() && key !in reserved)
        Db.get().settingDao().insert(SettingModel().apply {
            this.key = key
            this.value = value
        })
        if (key == Setting.DEBUG_MODE) SettingUtils.refreshDebugMode()
    }

    suspend fun setBatch(settings: Map<String, String>): Boolean = coreCall(false) {
        // 先校验整个快照，兼容来自 Java 或反序列化的非类型安全 Map。
        val raw: Map<*, *> = settings
        val rows = raw.map { (name, item) ->
            require(name is String && name.isNotBlank() && name !in reserved && item is String)
            SettingModel().apply {
                key = name
                value = item
            }
        }
        Db.get().settingDao().insertAll(rows)
        if (Setting.DEBUG_MODE in settings) SettingUtils.refreshDebugMode()
        true
    }

    suspend fun clearDatabase() = DatabaseAPI.clear()

    suspend fun list(): List<SettingModel> = coreCall(emptyList()) { Db.get().settingDao().load().filterNot { it.key in reserved } }
}
