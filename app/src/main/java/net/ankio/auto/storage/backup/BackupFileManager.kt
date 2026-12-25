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
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.BuildConfig
import net.ankio.auto.R
import net.ankio.auto.exceptions.RestoreBackupException
import kotlinx.coroutines.delay
import net.ankio.auto.http.api.DatabaseAPI
import net.ankio.auto.storage.CacheManager
import net.ankio.auto.storage.Logger
import net.ankio.auto.storage.ZipUtils
import net.ankio.auto.ui.utils.LoadingUtils
import net.ankio.auto.utils.PrefManager
import net.ankio.auto.utils.SystemUtils
import java.io.File
import java.io.FileOutputStream

/**
 * 备份文件管理器，负责打包和解包备份数据
 */
class BackupFileManager(private val context: Context) {

    companion object {
        const val SUFFIX = "pk"
        const val SUPPORT_VERSION = 203
    }

    private var loading = runCatching {
        LoadingUtils(context)
    }.getOrNull()

    /**
     * 打包数据文件
     * @param filename 目标文件名
     */
    suspend fun packData(filename: String) = withContext(Dispatchers.IO) {
        try {
            loading?.show(context.getString(R.string.backup_preparing))
            val backupDir = prepareBackupDirectory()

            // 下载数据库文件
            loading?.setText(context.getString(R.string.backup_database))
            exportDatabase(backupDir)

            // 备份配置文件
            loading?.setText(context.getString(R.string.backup_preferences))
            backupDataDirectory(backupDir)

            // 创建索引文件
            loading?.setText(context.getString(R.string.backup_creating_index))
            createIndexFile(backupDir)

            // 压缩所有文件
            loading?.setText(context.getString(R.string.backup_compressing))
            ZipUtils.zipAll(backupDir, filename, excludeRootDir = true)

            loading?.close()
        } catch (e: Exception) {
            loading?.close()
            throw e
        }
    }

    /**
     * 解压备份文件
     * @param file 备份文件
     */
    suspend fun unpackData(file: File) = withContext(Dispatchers.IO) {
        try {
            loading?.show(context.getString(R.string.restore_preparing))
            val backupDir = prepareBackupDirectory()

            // 解压文件
            loading?.setText(context.getString(R.string.restore_extracting))
            ZipUtils.unzip(file.absolutePath, backupDir.absolutePath) {
                Logger.d("解压进度: $it")
            }

            // 验证备份文件
            loading?.setText(context.getString(R.string.restore_validating))
            validateBackup(backupDir)

            // 恢复数据库
            loading?.setText(context.getString(R.string.restore_database))
            restoreDatabase(backupDir)
            file.delete() // 验证或数据库替换失败时保留原始归档

            // 清空缓存，确保恢复的数据生效
            loading?.setText(context.getString(R.string.restore_clearing_cache))
            CacheManager.clear()

            // 准备重启应用：先关闭 UI 再落盘替换配置并立即重启，避免 MMKV 关闭后再被读写
            loading?.setText(context.getString(R.string.restore_restarting))
            loading?.close()
            delay(300)

            // 恢复配置文件（含 MMKV / shared_prefs）
            PrefManager.closeForRestore()
            restoreDataDirectory(backupDir)

            SystemUtils.restart()
        } catch (e: Exception) {
            loading?.close()
            throw e
        }
    }

    /**
     * 准备备份目录
     */
    private fun prepareBackupDirectory(): File {
        val backupDir = File(context.cacheDir, "backup")
        if (backupDir.exists()) {
            backupDir.deleteRecursively()
        }
        backupDir.mkdirs()
        return backupDir
    }

    private suspend fun exportDatabase(backupDir: File) {
        if (!DatabaseAPI.export(File(backupDir, "auto.db"))) {
            throw RestoreBackupException(context.getString(R.string.backup_error))
        }
    }

    /**
     * 创建索引文件
     */
    private fun createIndexFile(backupDir: File) {
        val indexData = mapOf(
            "version" to SUPPORT_VERSION,
            "versionName" to BuildConfig.VERSION_NAME,
            "packageName" to BuildConfig.APPLICATION_ID,
            "packageVersion" to BuildConfig.VERSION_CODE,
            "backupType" to "fullDataDir",
        )

        val json = Gson().toJson(indexData)
        val indexFile = File(backupDir, "auto.index")
        FileOutputStream(indexFile).use { outputStream ->
            outputStream.write(json.toByteArray())
        }
    }

    /**
     * 验证备份文件
     */
    private fun validateBackup(backupDir: File) {
        val indexFile = File(backupDir, "auto.index")
        val json = indexFile.readText()
        indexFile.delete()

        val backupInfo = Gson().fromJson(json, JsonObject::class.java)
        Logger.d("备份文件信息: $backupInfo")

        // 检查版本兼容性
        val version = backupInfo.get("version").asInt
        if (version < SUPPORT_VERSION) {
            throw RestoreBackupException(
                context.getString(
                    R.string.unsupport_backup,
                    backupInfo["versionName"],
                )
            )
        }


    }

    /**
     * 恢复数据库
     */
    private suspend fun restoreDatabase(backupDir: File) {
        if (!DatabaseAPI.import(File(backupDir, "auto.db"))) {
            throw RestoreBackupException(
                context.getString(R.string.restore_error_unknown, context.getString(R.string.unknown_error))
            )
        }
    }

    /**
     * 备份用户配置（shared_prefs）
     *
     * 只备份用户不可再生的配置数据。cache、app_webview、日志等运行时数据由 App 自动重建，
     * 一并打包只会让备份文件无限膨胀，故不再全量快照 dataDir。
     */
    private fun backupDataDirectory(backupDir: File) {
        try {
            PrefManager.flushForBackup()
            val copied = PreferencesSnapshot.backup(File(context.applicationInfo.dataDir), backupDir)
            if (copied) Logger.d("配置备份完成") else Logger.w("配置目录不存在，跳过配置备份")
        } catch (e: Exception) {
            Logger.w("配置备份失败: ${e.message}")
        }
    }

    /**
     * 恢复用户配置（shared_prefs）
     *
     * 只覆盖 shared_prefs，不再清空并重建整个 dataDir——那样会删除 App 当前的运行时目录，
     * 既危险又无必要。旧备份的 data_dir 里也含 shared_prefs，同样能正确恢复。
     */
    private fun restoreDataDirectory(backupDir: File) {
        try {
            val result = PreferencesSnapshot.restore(backupDir, File(context.applicationInfo.dataDir))
            Logger.d("配置恢复结果: $result")
        } catch (e: Exception) {
            Logger.w("配置恢复失败: ${e.message}")
        }
    }
}
