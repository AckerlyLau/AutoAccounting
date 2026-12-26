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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import net.ankio.auto.http.api.SettingAPI
import kotlinx.coroutines.withContext
import net.ankio.auto.BuildConfig
import net.ankio.auto.R
import net.ankio.auto.exceptions.RestoreBackupException
import net.ankio.auto.http.api.DatabaseAPI
import net.ankio.auto.storage.CacheManager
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

    suspend fun packData(filename: String) = BackupGate.run(context) { workspace ->
        pack(workspace, filename)
    }

    suspend fun unpackData(file: File, recoveryCode: String? = null) = BackupGate.run(context) { workspace ->
        unpack(workspace, file, recoveryCode = recoveryCode)
    }

    internal suspend fun pack(workspace: File, filename: String, loading: LoadingUtils? = null) {
        val data = File(workspace, "snapshot").apply { check(mkdir()) }
        PrefManager.migrateCredentials()
        SettingAPI.clearLocalSecrets()
        loading?.setText(R.string.backup_database)
        exportDatabase(data)
        loading?.setText(R.string.backup_preferences)
        PrefManager.flushForBackup()
        PreferencesSnapshot.backup(File(context.applicationInfo.dataDir), data)
        createIndexFile(data)
        currentCoroutineContext().ensureActive()
        loading?.setText(R.string.backup_compressing)
        // Refuse stale bytes from legacy MMKV, database pages or copied preferences.
        val secrets = PrefManager.credentialsForBackup()
        if (secrets.isNotEmpty()) verifySnapshot(data, secrets)
        val password = if (PrefManager.backupEncrypt) BackupKey.current() else null
        ZipUtils.zipAll(data, filename, password, excludeRootDir = true,
            comment = password?.let { BackupKey.ARCHIVE_TAG })
    }

    private fun verifySnapshot(data: File, secrets: List<String>) {
        val buffer = CharArray(65536)
        val overlap = secrets.maxOf { it.length }
        for (file in data.walkTopDown().filter { it.isFile }) {
            file.reader().use { reader ->
                var tail = ""
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    val value = tail + String(buffer, 0, count)
                    check(secrets.none { value.contains(it) })
                    tail = value.takeLast(overlap)
                }
            }
        }
    }

    internal suspend fun unpack(
        workspace: File, file: File, loading: LoadingUtils? = null, recoveryCode: String? = null,
    ) {
        val data = File(workspace, "snapshot").apply { check(mkdir()) }
        try {
            loading?.setText(R.string.restore_extracting)
            ZipUtils.unzip(file.absolutePath, data.absolutePath, recoveryCode?.trim()?.ifEmpty { null })
            loading?.setText(R.string.restore_validating)
            validateBackup(data)
            val staged = PreferencesSnapshot.stage(data, File(context.applicationInfo.dataDir), workspace)
            val marker = PrefManager.restoreMarker()
            currentCoroutineContext().ensureActive()
            loading?.setText(R.string.restore_database)
            withContext(Dispatchers.Main.immediate) { loading?.close() }
            withContext(NonCancellable) {
                var committed = false
                var marked = false
                try {
                    CacheManager.clear()
                    committed = DatabaseAPI.import(data.resolve("auto.db")) {
                        // 在目录切换前写标记，即使在重启窗口被系统终止，也不能复用旧端点的密钥。
                        check(marker.createNewFile())
                        marked = true
                        PrefManager.closeForRestore()
                        staged.install()
                    }
                    check(committed)
                    file.delete()
                    if (!BackupGate.closed) PrefManager.migrateCredentials()
                } finally {
                    try {
                        if (!committed) {
                            staged.rollback()
                            if (marked) marker.delete()
                        }
                        workspace.deleteRecursively()
                    } finally {
                        if (BackupGate.closed) SystemUtils.restart()
                    }
                }
            }
        } catch (_: ZipUtils.WrongPassword) {
            throw RestoreBackupException(context.getString(R.string.restore_password_error))
        } catch (e: CancellationException) {
            throw e
        } catch (e: RestoreBackupException) {
            throw e
        } catch (_: Exception) {
            throw RestoreBackupException(context.getString(R.string.restore_archive_failed))
        }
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
        require(indexFile.isFile && indexFile.length() in 1..65536)
        for (name in listOf(PreferencesSnapshot.SNAPSHOT_PREFS_PATH, PreferencesSnapshot.SNAPSHOT_MMKV_PATH)) {
            val directory = backupDir.resolve(name)
            require(!directory.exists() || directory.isDirectory)
        }
        val json = indexFile.readText()
        indexFile.delete()

        val backupInfo = Gson().fromJson(json, JsonObject::class.java)

        // 检查版本兼容性
        val version = backupInfo.getAsJsonPrimitive("version")
        require(version.isNumber && version.asString.matches(Regex("[0-9]{1,9}")))
        if (version.asInt != SUPPORT_VERSION) {
            throw RestoreBackupException(
                context.getString(
                    R.string.unsupport_backup,
                    backupInfo["versionName"]?.asString?.takeIf { it.matches(Regex("[0-9.]{1,24}")) }.orEmpty(),
                )
            )
        }
        fun optionalString(field: String, vararg expected: String) {
            if (backupInfo.has(field)) {
                val value = backupInfo.getAsJsonPrimitive(field)
                require(value.isString && value.asString in expected)
            }
        }
        optionalString("packageName", BuildConfig.APPLICATION_ID, PrefManager.LEGACY_PACKAGE_NAME)
        optionalString("backupType", "fullDataDir")
        require(backupDir.resolve("auto.db").isFile)
    }
}
