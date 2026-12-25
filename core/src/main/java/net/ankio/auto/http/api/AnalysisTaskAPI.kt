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
 *  limitations under the License.
 */

package net.ankio.auto.http.api

import org.ezbook.server.analysis.AnalysisTaskService
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.AnalysisTaskModel

object AnalysisTaskAPI {
    data class PageResponse<T>(
        val tasks: List<T>, val total: Int, val page: Int, val size: Int, val totalPages: Int
    )

    suspend fun getPage(page: Int, size: Int): PageResponse<AnalysisTaskModel>? = coreCall(null) {
        val result = AnalysisTaskService.page(page, size)
        PageResponse(result.tasks, result.total, result.page, result.size, result.totalPages)
    }

    suspend fun getAllTasks(): List<AnalysisTaskModel> = getTasksPage(1, 1000)

    suspend fun getTasksPage(page: Int, size: Int): List<AnalysisTaskModel> =
        getPage(page, size)?.tasks.orEmpty()

    suspend fun createTask(title: String, startTime: Long, endTime: Long): Long? =
        coreCall(null) { AnalysisTaskService.create(title, startTime, endTime) }

    suspend fun getTaskById(id: Long): AnalysisTaskModel? =
        coreCall(null) { Db.get().analysisTaskDao().getById(id) }

    suspend fun deleteTask(id: Long): Boolean = coreCall(false) {
        Db.get().analysisTaskDao().deleteById(id)
        true
    }

    suspend fun clearAllTasks(): Boolean = coreCall(false) {
        Db.get().analysisTaskDao().deleteAll()
        true
    }
}
