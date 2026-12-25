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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.ezbook.server.analysis.AnalysisParams
import org.ezbook.server.analysis.BillService
import org.ezbook.server.constant.DataType
import org.ezbook.server.models.BillResultModel
import org.ezbook.server.models.ResultModel
import org.ezbook.server.runtime.CoreRuntime
import org.ezbook.server.tools.isBase64Image
import org.ezbook.server.tools.runCatchingExceptCancel

object JsAPI {
    suspend fun analysis(
        type: DataType,
        data: String,
        appPackage: String,
        fromAppData: Boolean = false,
        manual: Boolean = false,
    ): ResultModel<BillResultModel> = withContext(Dispatchers.IO) {
        runCatchingExceptCancel {
            val image = data.isBase64Image()
            val params = AnalysisParams(
                appPackage, type.name, fromAppData,
                data = if (image) "" else data,
                image = if (image) data else "",
                manual = manual,
            )
            BillService().use { it.analyze(params, CoreRuntime.application) }
        }.getOrElse { ResultModel<BillResultModel>(500, it.message ?: "未知错误", null) }
    }

    suspend fun run(js: String): String = coreCall("") {
        CoreRuntime.ensureJsLoaded()
        BillService().use { it.executeJs(js) }
    }
}
