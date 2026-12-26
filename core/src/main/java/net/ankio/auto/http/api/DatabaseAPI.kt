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

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.ezbook.server.db.Db
import org.ezbook.server.runtime.CoreRuntime

object DatabaseAPI {
    suspend fun export(targetFile: File): Boolean = coreCall(false) {
        Db.export(CoreRuntime.application, targetFile)
        true
    }

    suspend fun import(sourceFile: File): Boolean = import(sourceFile) {}

    // 安装偏好期间设备存储可能已关闭，禁止走依赖宿主日志的 coreCall。
    suspend fun import(sourceFile: File, installPreferences: () -> Unit): Boolean = try {
        Db.import(CoreRuntime.application, sourceFile, installPreferences)
        true
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        Db.clear(CoreRuntime.application)
    }
}
