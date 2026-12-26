/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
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

package org.ezbook.server.log

import org.ezbook.server.platform.CoreProcess
import org.ezbook.server.constant.LogLevel
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.LogModel
import org.ezbook.server.tools.runCatchingExceptCancel

object ServerLog : BaseLogger() {
    @Volatile var debugMode: Boolean = false
    override fun isDebugMode() = debugMode

    override fun logcatFormater(
        priority: LogLevel, file: String, line: Int, msg: String, tr: Throwable?
    ): String? {
        if (Db.currentOrNull() == null && extendLoggerPrinter == null) return null
        var prefix = "[ 烽火识账S ]"
        if (line != -1) prefix = "$prefix($file:$line) "

        return prefix + "$msg\n${tr?.stackTrace?.joinToString("\n") ?: ""}".trimEnd()
    }

    override fun logModelFormater(
        priority: LogLevel, className: String, file: String, line: Int, msg: String, tr: Throwable?
    ): LogModel = LogModel(
        level = priority,
        app = "AutoServer",
        // location 统一为 "类名(File.kt:行号)"
        location = className + if (line != -1) "($file:$line)" else "",
        message = "$msg\n${tr?.stackTrace?.joinToString("\n") ?: ""}".trimEnd()
    )

    override fun onLogModel(model: LogModel) {
        // 捕获当次数据库，避免在测试退出或备份恢复期间把旧消息写入新库。
        val database = Db.currentOrNull() ?: return
        CoreProcess.withIO {
            runCatchingExceptCancel { database.logDao().insert(model) }
        }
    }
}
