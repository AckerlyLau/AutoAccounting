package net.ankio.auto.http.api

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.LogModel
import org.ezbook.server.runtime.CoreRuntime
import org.ezbook.server.testing.checkRuleScript
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DatabaseApiTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val exported = File(app.cacheDir, "exp.db")

    @Before fun init() {
        Db.init(app)
        // 文件恢复用例主动关闭并重新打开活库。与 CoreTestBase 相同，避免异步恢复队列争用旧文件。
        CoreRuntime.init(app, resumePending = false)
    }

    @After fun close() = Db.get().close()

    @Test fun exportImportClearRoundTrip() = runBlocking<Unit> {
        SettingAPI.set("k", "exported")
        val source = Db.get().dataDao().insert(AppDataModel().apply { image = "image" })
        val id = BillAPI.put(BillInfoModel(money = 2.5, appDataId = source, syncError = "网络不可达"))
        Db.get().logDao().insert(LogModel(message = "noise"))
        assertTrue(DatabaseAPI.export(exported))
        SQLiteDatabase.openDatabase(exported.path, null, SQLiteDatabase.OPEN_READWRITE).use { copy ->
            assertEquals(24, copy.version)
            copy.rawQuery("SELECT value FROM SettingModel WHERE `key`='k'", null).use {
                assertTrue(it.moveToFirst())
                assertEquals("exported", it.getString(0))
            }
            copy.rawQuery("SELECT count(*) FROM LogModel", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(0, it.getInt(0))
            }
            copy.execSQL("INSERT INTO LogModel (level, app, location, message, time) VALUES ('DEBUG', 'x', '', 'noise', 1)")
        }
        val live = Db.get().openHelper.writableDatabase
        live.query("SELECT count(*) FROM LogModel").use {
            assertTrue(it.moveToFirst())
            assertEquals(1, it.getInt(0))
        }
        SettingAPI.set("k", "changed")
        BillAPI.clear()
        AppDataAPI.clear()
        assertTrue(DatabaseAPI.import(exported))
        val restored = BillAPI.get(id)!!
        assertEquals("网络不可达", restored.syncError)
        assertEquals(source, restored.appDataId)
        assertEquals("image", AppDataAPI.get(restored.appDataId)?.image)
        assertEquals("exported", SettingAPI.get("k", ""))
        Db.get().openHelper.writableDatabase.query("SELECT count(*) FROM LogModel").use {
            assertTrue(it.moveToFirst())
            assertEquals(0, it.getInt(0))
        }
        DatabaseAPI.clear()
        assertNull(Db.get().settingDao().query("k"))
    }

    @Test fun invalidAndEmptyFilesLeaveLiveDatabaseIntact() = runBlocking<Unit> {
        SettingAPI.set("keep", "v")
        assertFalse(DatabaseAPI.import(exported))
        exported.writeBytes(byteArrayOf())
        assertFalse(DatabaseAPI.import(exported))
        exported.writeText("not sqlite")
        assertFalse(DatabaseAPI.import(exported))
        assertEquals("v", SettingAPI.get("keep", ""))
        assertFalse(app.getDatabasePath("db_backup.db").exists())
    }

    @Test fun incompatibleRoomIdentityIsRejectedBeforeReplacingLiveDatabase() = runBlocking<Unit> {
        SettingAPI.set("k", "old")
        assertTrue(DatabaseAPI.export(exported))
        SQLiteDatabase.openDatabase(exported.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("UPDATE room_master_table SET identity_hash='incompatible' WHERE id=42")
        }
        SettingAPI.set("k", "live")
        val previous = Db.get()
        assertFalse(DatabaseAPI.import(exported))
        assertSame(previous, Db.get())
        assertEquals("live", SettingAPI.get("k", ""))
        assertFalse(app.getDatabasePath("autoAccount.db.backup").exists())
        assertFalse(app.getDatabasePath("db_backup.db").exists())
    }

    @Test fun authenticIdentityCannotMaskMissingTablesColumnsOrIndices() = runBlocking<Unit> {
        SettingAPI.set("k", "live")
        val id = BillAPI.put(BillInfoModel(money = 88.0))
        val original = Db.get()
        for (sql in listOf(
            "DROP TABLE BillInfoModel",
            "ALTER TABLE AppDataModel RENAME COLUMN image TO damaged",
            "DROP INDEX index_SettingModel_key",
        )) {
            assertTrue(DatabaseAPI.export(exported))
            SQLiteDatabase.openDatabase(exported.path, null, SQLiteDatabase.OPEN_READWRITE).use {
                it.execSQL(sql)
                assertTrue(it.isDatabaseIntegrityOk)
            }
            val source = exported.readBytes()
            assertFalse(sql, DatabaseAPI.import(exported))
            assertSame(original, Db.get())
            assertEquals("live", SettingAPI.get("k", ""))
            assertEquals(88.0, BillAPI.get(id)!!.money, 0.0)
            assertTrue(SettingAPI.setBatch(mapOf("writable" to sql)))
            assertArrayEquals(source, exported.readBytes())
            assertFalse(app.getDatabasePath("db_backup.db").exists())
        }
    }

    @Test fun failedFileSwapReopensOriginalDatabase() = runBlocking<Unit> {
        SettingAPI.set("k", "archive")
        assertTrue(DatabaseAPI.export(exported))
        SettingAPI.set("k", "live")
        val previous = Db.get()
        // 在已通过暂存校验、需要重命名原库时模拟文件系统拒绝替换。
        val obstacle = app.getDatabasePath("autoAccount.db.backup")
        assertTrue(obstacle.mkdir())
        try {
            assertFalse(DatabaseAPI.import(exported))
            assertNotSame(previous, Db.get())
            assertEquals("live", SettingAPI.get("k", ""))
            assertTrue(SettingAPI.setBatch(mapOf("writable" to "ok")))
        } finally {
            obstacle.delete()
        }
    }

    @Test fun callerOwnedBackupsSurviveLaterTransfersAndCleanup() = runBlocking<Unit> {
        SettingAPI.set("k", "archive")
        val first = File(app.filesDir, "autoAccount_backup_1234567890000.db")
        val next = File(app.filesDir, "autoAccount_backup_user.db")
        assertTrue(DatabaseAPI.export(first))
        val saved = first.readBytes()
        assertTrue(DatabaseAPI.export(next))
        val second = next.readBytes()
        SettingAPI.set("k", "changed")
        assertTrue(DatabaseAPI.import(first))
        assertEquals("archive", SettingAPI.get("k", ""))
        Db.cleanupResidualBackups(app)
        assertArrayEquals(saved, first.readBytes())
        assertArrayEquals(second, next.readBytes())
    }

    @Test fun cleanupRemovesOnlyReservedResidualFiles() = runBlocking<Unit> {
        for (name in listOf("db_export.db", "db_backup.db")) {
            val temp = app.getDatabasePath(name).apply { parentFile!!.mkdirs(); writeText("x") }
            assertFalse(DatabaseAPI.export(temp))
            assertFalse(DatabaseAPI.import(temp))
            Db.cleanupResidualBackups(app)
            assertFalse(temp.exists())
        }
    }
    @Test fun preferenceFailureAndCancellationRestoreLiveDatabaseBeforeReturning() = runBlocking<Unit> {
        SettingAPI.set("owner", "backup")
        assertTrue(DatabaseAPI.export(exported))
        SettingAPI.set("owner", "live")
        val liveId = BillAPI.put(BillInfoModel(money = 15.0))
        var calls = 0
        val backup = app.getDatabasePath("autoAccount.db.backup")
        assertFalse(DatabaseAPI.import(exported) {
            calls++
            assertTrue(backup.isFile)
            error("preference failure")
        })
        assertEquals(1, calls)
        assertFalse(backup.exists())
        assertEquals("live", SettingAPI.get("owner", ""))
        assertEquals(15.0, BillAPI.get(liveId)!!.money, 0.0)
        val cancelled = runCatching {
            DatabaseAPI.import(exported) { calls++; throw kotlinx.coroutines.CancellationException() }
        }.exceptionOrNull()
        assertTrue(cancelled is kotlinx.coroutines.CancellationException)
        assertEquals("live", SettingAPI.get("owner", ""))
        assertTrue(DatabaseAPI.import(exported) { calls++; assertTrue(backup.isFile) })
        assertEquals(3, calls)
        assertEquals("backup", SettingAPI.get("owner", ""))
        assertFalse(backup.exists())
        exported.writeText("invalid")
        assertFalse(DatabaseAPI.import(exported) { calls++ })
        assertEquals(3, calls)
    }

    @Test fun openingAnExistingDatabasePurgesLegacyProviderCredentials() = runBlocking<Unit> {
        val key = org.ezbook.server.constant.Setting.API_KEY
        Db.get().openHelper.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO SettingModel (`key`, value) VALUES (?, ?)", arrayOf(key, "fixture")
        )
        assertNotNull(Db.get().settingDao().query(key))
        Db.get().close()
        Db.init(app)
        assertNull(Db.get().settingDao().query(key))
    }

    @Test fun productionDatabaseRejectsCompilerOverride() {
        try {
            assertThrows(IllegalStateException::class.java) {
                RuleManageAPI.setRuleCompilerForTest(::checkRuleScript)
            }
        } finally {
            RuleManageAPI.setRuleCompilerForTest(null)
        }
    }
}
