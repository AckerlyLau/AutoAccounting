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

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.App
import net.ankio.auto.BuildConfig
import net.ankio.auto.R
import net.ankio.auto.autoApp
import net.ankio.auto.http.RequestsUtils
import net.ankio.auto.storage.Logger
import net.ankio.auto.ui.utils.LoadingUtils
import net.ankio.auto.utils.CoroutineUtils.withIO
import net.ankio.auto.utils.PrefManager
import net.ankio.auto.utils.Throttle
import java.io.File
import java.io.FileInputStream

class BackupManager(private val context: Context) {
    private fun generateBackupFilename(): String =
        "backup_${BuildConfig.VERSION_NAME}(${BackupFileManager.SUPPORT_VERSION})_${System.currentTimeMillis()}.${BackupFileManager.SUFFIX}"

    suspend fun createLocalBackup() = create(webdav = false)
    suspend fun createWebDAVBackup() = create(webdav = true)

    private suspend fun create(webdav: Boolean? = null): BackupResult<String> = try {
        BackupGate.run(context) { workspace ->
            val remote = webdav ?: PrefManager.useWebdav
            if (!remote && !hasValidBackupPath()) {
                return@run BackupResult.Failure(context.getString(R.string.backup_error_select_path))
            }
            val loading = withContext(Dispatchers.Main.immediate) {
                runCatching { LoadingUtils(context) }.getOrNull()
            }
            try {
                loading?.show(R.string.backup_preparing)
                val name = generateBackupFilename()
                val file = File(workspace, name)
                BackupFileManager(context).pack(workspace, file.absolutePath, loading)
                if (remote) {
                    loading?.setText(R.string.backup_webdav)
                    WebDAVManager().upload(file, name).getOrThrow()
                } else {
                    val folder = PrefManager.localBackupPath.toUri()
                    saveToUserDirectory(file, name, folder)
                    cleanupLocalBackups(folder, name)
                }
                PrefManager.lastBackupTime = System.currentTimeMillis()
                BackupResult.Success(name)
            } finally {
                loading?.close()
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: RequestsUtils.HttpException) {
        BackupResult.Failure(when (e.code) {
            401, 403 -> context.getString(R.string.webdav_error_auth, e.code)
            404 -> context.getString(R.string.webdav_error_path_not_found, e.code)
            else -> context.getString(R.string.webdav_error_request_failed, e.code, "")
        })
    } catch (_: SecurityException) {
        BackupResult.Failure(context.getString(R.string.backup_error_permission))
    } catch (_: Exception) {
        BackupResult.Failure(context.getString(R.string.backup_error_unknown, context.getString(R.string.unknown_error)))
    }

    private fun hasValidBackupPath(): Boolean {
        val backupPath = PrefManager.localBackupPath
        if (backupPath.isEmpty()) return false

        return try {
            val uri = backupPath.toUri()
            val permissions = context.contentResolver.persistedUriPermissions
            permissions.any { permission ->
                permission.uri == uri &&
                        permission.isReadPermission &&
                        permission.isWritePermission
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 保存备份文件到用户选择的目录
     */
    private fun saveToUserDirectory(backupFile: File, filename: String, uri: Uri) {
        
        val documentUri = DocumentsContract.buildDocumentUriUsingTree(
            uri,
            DocumentsContract.getTreeDocumentId(uri)
        )

        val newFileUri = DocumentsContract.createDocument(
            context.contentResolver,
            documentUri,
            "application/${BackupFileManager.SUFFIX}",
            filename
        ) ?: throw RuntimeException(context.getString(R.string.backup_error_create_file))

        // 写入文件内容
        context.contentResolver.openOutputStream(newFileUri)?.use { outputStream ->
            FileInputStream(backupFile).use { inputStream ->
                inputStream.copyTo(outputStream)
            }
        } ?: throw RuntimeException(context.getString(R.string.backup_error_write_file))
    }

    /**
     * 清理本地旧备份，只保留用户配置数量的文件
     */
    private suspend fun cleanupLocalBackups(uri: Uri, created: String) = withIO {
        try {
            val keepCount = PrefManager.backupKeepCount.coerceAtLeast(1)
            // 列出所有备份文件
            val backupFiles = mutableListOf<Pair<String, Uri>>()
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                uri,
                DocumentsContract.getTreeDocumentId(uri)
            )

            val cursor = context.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID
                ),
                null,
                null,
                null
            )
            try {
                if (cursor == null || cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                    cursor.extras.containsKey(DocumentsContract.EXTRA_ERROR)) return@withIO
                val nameIndex =
                    cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val idIndex =
                    cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)

                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameIndex)
                    if (isBackup(name)) {
                        val docId = cursor.getString(idIndex)
                        val fileUri = DocumentsContract.buildDocumentUriUsingTree(uri, docId)
                        backupFiles.add(Pair(name, fileUri))
                    }
                }
            } finally {
                cursor?.close()
            }

            // 按文件名排序（文件名包含时间戳，降序排列）
            backupFiles.sortWith { first, second -> backupOrder.compare(second.first, first.first) }

            // 删除超出保留数量的旧文件
            if (backupFiles.take(keepCount).any { it.first == created } && backupFiles.size > keepCount) {
                val filesToDelete = backupFiles.drop(keepCount)
                Logger.d("清理本地备份: 保留${keepCount}个，删除${filesToDelete.size}个旧文件")
                var deletedCount = 0
                filesToDelete.forEach { (_, fileUri) ->
                    try {
                        if (DocumentsContract.deleteDocument(context.contentResolver, fileUri)) {
                            deletedCount++
                        }
                    } catch (e: Exception) {
                        Logger.w("删除本地备份文件失败")
                    }
                }
                Logger.d("清理完成: 成功删除${deletedCount}个文件")
            }
        } catch (e: Exception) {
            Logger.w("清理本地备份失败")
        }
    }

    companion object {
        private val autoBackupThrottle = Throttle.asFunction(
            intervalMs = 5 * 60 * 1000L, persistKey = "auto_backup"
        ) {
            if (!BackupGate.closed && PrefManager.autoBackup) App.launch {
                val result = BackupManager(autoApp).create()
                if (!BackupGate.closed && result.isFailure) Logger.w("自动备份失败")
            }
        }

        fun autoBackup() {
            if (!BackupGate.closed) autoBackupThrottle()
        }
    }
}
