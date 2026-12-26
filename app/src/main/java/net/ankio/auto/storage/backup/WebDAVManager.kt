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

package net.ankio.auto.storage.backup

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.http.RequestsUtils
import net.ankio.auto.storage.Logger
import net.ankio.auto.utils.PrefManager
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.ezbook.server.tools.runCatchingExceptCancel
import java.io.File

class WebDAVManager {

    private val requestUtils = RequestsUtils()
    private val backupUrl: String

    init {
        val (url, user, password) = synchronized(PrefManager) {
            Triple(PrefManager.webdavUrl.trim(), PrefManager.webdavUser, PrefManager.webdavPassword)
        }
        require(validWebDAVUrl(url)) { "Invalid WebDAV URL" }
        backupUrl = "${url.trimEnd('/')}/AutoAccounting"

        // 设置认证
        requestUtils.addHeader(
            "Authorization",
            Credentials.basic(user, password)
        )
    }

    /**
     * 上传文件，上传成功后自动清理旧备份
     */
    private fun fileUrl(filename: String): String {
        require(filename.endsWith(".pk") && '/' !in filename && '\\' !in filename)
        return backupUrl.toHttpUrl().newBuilder().addPathSegment(filename).build().toString()
    }

    suspend fun upload(file: File, filename: String): Result<Unit> = withContext(Dispatchers.IO) {

        runCatchingExceptCancel {
            requestUtils.mkcol(backupUrl).getOrNull()
            requestUtils.put(fileUrl(filename), file).getOrThrow()
            Logger.d("上传成功")
            // 上传成功后自动清理旧备份，保持用户配置的文件数量
            cleanupOldBackups(filename)
            Unit
        }.onFailure {
            Logger.e("上传失败")
        }
    }

    /**
     * 下载文件，只管下载，不管其他
     * @return Result<Unit> 成功或失败
     */
    suspend fun download(filename: String, targetFile: File): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatchingExceptCancel {
                requestUtils.download(fileUrl(filename), targetFile).getOrThrow()
                Logger.d("下载成功")
            }.onFailure { Logger.e("下载失败") }
        }

    /**
     * 列举最近一个备份文件
     * @return 最新的备份文件名，没有则返回null
     */
    suspend fun listLatest(): Result<String?> = withContext(Dispatchers.IO) {
        runCatchingExceptCancel {
            val files = requestUtils.dir(backupUrl).getOrThrow()
            files.distinct().filter(::isBackup)
                .maxWithOrNull(backupOrder)
        }.onFailure { Logger.w("获取最新备份失败") }
    }

    /**
     * 清理旧备份，只保留用户配置数量的文件
     */
    private suspend fun cleanupOldBackups(created: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatchingExceptCancel {
            val keepCount = PrefManager.backupKeepCount.coerceAtLeast(1)
            val files = requestUtils.dir(backupUrl).getOrThrow()
            val backupFiles = files.distinct().filter(::isBackup)
                .sortedWith(backupOrder.reversed())
            if (created in backupFiles.take(keepCount) && backupFiles.size > keepCount) {
                val filesToDelete = backupFiles.drop(keepCount)
                Logger.d("清理WebDAV备份: 保留${keepCount}个，删除${filesToDelete.size}个旧文件")
                var deletedCount = 0
                filesToDelete.forEach { filename -> if (deleteFile(filename).isSuccess) deletedCount++ }
                Logger.d("清理完成: 成功删除${deletedCount}个文件")
            }
            Unit
        }.onFailure { Logger.w("清理旧备份失败") }
    }

    /**
     * 删除单个文件
     * @return 是否删除成功
     */
    private suspend fun deleteFile(filename: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatchingExceptCancel {
            requestUtils.delete(fileUrl(filename)).getOrThrow()
            Unit
        }.onFailure { Logger.w("删除文件失败") }
    }
}
