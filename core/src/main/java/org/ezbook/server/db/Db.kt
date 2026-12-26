/*
 * Copyright (C) 2023 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * You may not use this file except in compliance with the License.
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

package org.ezbook.server.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.AtomicFile
import androidx.room.Room.databaseBuilder
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.ezbook.server.constant.Setting
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException

object Db {
    private const val DATABASE_NAME = "autoAccount.db"
    private const val STAGING_NAME = "db_backup.db"
    private const val SNAPSHOT_NAME = "db_export.db"
    private const val ROLLBACK_NAME = "$DATABASE_NAME.backup"
    private val dbMutex = Mutex()

    @Volatile private lateinit var db: AppDatabase

    private fun build(context: Context, name: String = DATABASE_NAME): AppDatabase =
        databaseBuilder(context, AppDatabase::class.java, name)
            .apply {
                // 老版本的破坏性重建只适用于原有安装，不能把不可迁移的备份恢复为空库。
                if (name == DATABASE_NAME) fallbackToDestructiveMigrationFrom(false, 1)
            }
            .addMigrations(MIGRATION_2_3)
            .addMigrations(MIGRATION_3_4) // 注册迁移
            .addMigrations(MIGRATION_4_5)
            .addMigrations(MIGRATION_5_6)
            .addMigrations(MIGRATION_6_7)
            .addMigrations(MIGRATION_7_8)
            .addMigrations(MIGRATION_8_9)
            .addMigrations(MIGRATION_9_10)
            .addMigrations(MIGRATION_10_11)
            .addMigrations(MIGRATION_11_12)
            .addMigrations(MIGRATION_12_13)
            .addMigrations(MIGRATION_13_14)
            .addMigrations(MIGRATION_14_15)
            .addMigrations(MIGRATION_15_16)
            .addMigrations(MIGRATION_16_17)
            .addMigrations(MIGRATION_17_18)
            .addMigrations(MIGRATION_18_19)
            .addMigrations(MIGRATION_19_20)
            .addMigrations(MIGRATION_20_21)
            .addMigrations(MIGRATION_21_22)
            .addMigrations(MIGRATION_22_23)
            .addMigrations(MIGRATION_23_24)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(db: SupportSQLiteDatabase) {
                    db.execSQL("DELETE FROM SettingModel WHERE `key`=?", arrayOf(Setting.API_KEY))
                }
            })
            .build()

    @Synchronized
    fun initIfNeeded(context: Context) {
        // Room 延迟打开，isOpen == false 不代表未初始化，尤其不能覆盖注入的内存库。
        if (!::db.isInitialized) db = build(context)
    }

    @Synchronized
    fun init(context: Context) {
        db = build(context)
    }

    @Synchronized
    @androidx.annotation.VisibleForTesting
    fun useForTest(database: AppDatabase) {
        db = database
    }

    internal fun currentOrNull(): AppDatabase? = if (::db.isInitialized) db else null

    fun get(): AppDatabase = checkNotNull(currentOrNull()) { "CoreRuntime.init must run first" }

    fun isAvailable(): Boolean = ::db.isInitialized && db.isOpen

    suspend fun cleanupResidualBackups(context: Context) = dbMutex.withLock {
        cleanup(context)
    }

    private fun cleanup(context: Context) {
        // 只清理由本模块保留的确切路径。filesDir 下任何命名的文件都可能是用户的备份。
        context.deleteDatabase(SNAPSHOT_NAME)
        context.deleteDatabase(STAGING_NAME)
    }

    private fun requireExternalFile(context: Context, file: File) {
        val path = file.canonicalFile
        for (name in listOf(DATABASE_NAME, ROLLBACK_NAME, STAGING_NAME, SNAPSHOT_NAME)) {
            val reserved = context.getDatabasePath(name).canonicalFile
            require(path != reserved && !path.path.startsWith("${reserved.path}-")) {
                "Reserved database path"
            }
        }
    }

    private fun compact(file: File) {
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { copy ->
            check(copy.version > 0 && copy.isDatabaseIntegrityOk) { "Invalid database" }
            copy.execSQL("DELETE FROM LogModel")
            // Only the detached snapshot is compacted. Never export or import device credentials.
            val keys = Setting.credentialKeys.toTypedArray()
            copy.delete("SettingModel", "`key` IN (${keys.joinToString { "?" }})", keys)
            copy.execSQL("VACUUM")
        }
    }

    /** 只在快照上清日志。导出失败时不覆盖调用方已有的备份。 */
    suspend fun export(context: Context, target: File) = dbMutex.withLock {
        requireExternalFile(context, target)
        cleanup(context)
        val snapshot = context.getDatabasePath(SNAPSHOT_NAME)
        try {
            db.openHelper.writableDatabase.execSQL("VACUUM INTO ?", arrayOf(snapshot.path))
            compact(snapshot)
            target.parentFile?.mkdirs()
            val destination = AtomicFile(target)
            val output = destination.startWrite()
            try {
                snapshot.inputStream().use { it.copyTo(output) }
                destination.finishWrite(output)
            } catch (error: Throwable) {
                destination.failWrite(output)
                throw error
            }
        } finally {
            SQLiteDatabase.deleteDatabase(snapshot)
        }
        Unit
    }

    /** 始终先处理独立副本。新库经 Room 实际打开、校验及迁移后才丢弃原库。 */
    suspend fun import(context: Context, file: File, installPreferences: () -> Unit = {}) =
        withContext(Dispatchers.IO) {
            dbMutex.withLock { install(context, file, installPreferences) }
        }

    private fun install(context: Context, file: File, installPreferences: () -> Unit) {
        if (!file.isFile || file.length() == 0L) throw IOException("Missing or empty database")
        val current = context.getDatabasePath(DATABASE_NAME)
        val stage = context.getDatabasePath(STAGING_NAME)
        requireExternalFile(context, file)
        cleanup(context)
        try {
            file.copyTo(stage, overwrite = true)
            compact(stage)
            validateStaging(context)
            replace(context, current, stage, installPreferences)
        } finally {
            context.deleteDatabase(STAGING_NAME)
        }
    }

    /**
     * 第一次打开保留 Room 身份检查与迁移。身份哈希可能在删表或删列后仍然有效，
     * 因此只在暂存副本中移除身份表，重新打开时由 Room 生成的校验器逐表检查
     * 列、主键、外键和索引并重建身份表。两个步骤都通过之前不关闭当前数据库。
     */
    private fun validateStaging(context: Context) {
        fun openStagedCopy(resetIdentity: Boolean) {
            val staging = build(context, STAGING_NAME)
            try {
                val connection = staging.openHelper.writableDatabase
                if (resetIdentity) connection.execSQL("DROP TABLE IF EXISTS room_master_table")
            } finally {
                staging.close()
            }
        }
        openStagedCopy(resetIdentity = true)
        openStagedCopy(resetIdentity = false)
    }

    private fun replace(context: Context, current: File, stage: File, installPreferences: () -> Unit) {
        val backup = context.getDatabasePath(ROLLBACK_NAME)
        db.close() // 最后一个连接关闭时 SQLite 合并 WAL。
        var moved = false
        var installed = false
        try {
            if (current.exists()) {
                check(current.renameTo(backup)) { "Cannot preserve current database" }
                moved = true
            }
            check(stage.renameTo(current)) { "Cannot install database" }
            installed = true
            val replacement = build(context)
            try {
                replacement.openHelper.writableDatabase
                // 两个存储都安装成功后才发布句柄，偏好失败仍能恢复完整的旧库。
                installPreferences()
                db = replacement
            } catch (error: Throwable) {
                replacement.close()
                throw error
            }
        } catch (error: Throwable) {
            if (installed) context.deleteDatabase(DATABASE_NAME)
            if (moved) check(backup.renameTo(current)) { "Cannot restore original database" }
            init(context)
            throw error
        }
        if (moved) runCatching { backup.delete() }
    }

    suspend fun clear(context: Context) = dbMutex.withLock {
        db.close()
        try {
            context.deleteDatabase(DATABASE_NAME)
        } finally {
            init(context)
        }
        Unit
    }
}
