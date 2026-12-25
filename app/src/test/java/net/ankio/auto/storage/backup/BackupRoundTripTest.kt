package net.ankio.auto.storage.backup

import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.BillAPI
import org.ezbook.server.db.model.BillInfoModel
import net.ankio.auto.exceptions.RestoreBackupException
import net.ankio.auto.storage.ZipUtils
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.ezbook.server.db.Db
import org.ezbook.server.constant.Setting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class BackupRoundTripTest : AppServerTestBase() {

    private fun setting(k: String) = runBlocking { Db.get().settingDao().query(k)?.value }

    @Test fun recognitionRetentionParticipatesInSettingsBackup() = runBlocking<Unit> {
        PrefManager.localBillCacheDays = 7
        PrefManager.syncAllToBackend()
        val out = File(app.cacheDir, "retention.pk")
        drive { BackupFileManager(app).packData(out.absolutePath) }
        db.settingDao().set(Setting.LOCAL_BILL_CACHE_DAYS, "30")
        drive { BackupFileManager(app).unpackData(out) }
        assertEquals("7", setting(Setting.LOCAL_BILL_CACHE_DAYS))
    }

    @Test fun packThenRestoreBringsDatabaseBack() = runBlocking {
        db.settingDao().set("marker", "before-backup")
        val out = File(app.cacheDir, "b.pk").apply { delete() }
        drive { BackupFileManager(app).packData(out.absolutePath) }

        val unz = File(app.cacheDir, "chk").apply { deleteRecursively() }
        ZipUtils.unzip(out.absolutePath, unz.absolutePath)
        val index = unz.resolve("auto.index").readText()
        assertTrue(index, index.contains("\"version\":${BackupFileManager.SUPPORT_VERSION}"))
        assertTrue(unz.resolve("auto.db").length() > 0)

        db.settingDao().set("marker", "after-backup")
        drive { BackupFileManager(app).unpackData(out) }
        assertEquals("before-backup", setting("marker"))
        assertTrue("source archive consumed", !out.exists())
    }

    @Test fun restoresV203WithRealV21SchemaAndOriginalBill() = restoreLegacy(21)
    @Test fun restoresV203WithRealV22SchemaAndOriginalBill() = restoreLegacy(22)

    @Test fun ruleAuditSurvivesV23Backup() = runBlocking<Unit> {
        val audit = org.ezbook.server.db.model.RuleChangeAuditModel(
            summary = "test", operationsJson = "[]", beforeJson = "{}", afterJson = "{}"
        )
        val id = db.ruleChangeAuditDao().insert(audit)
        val out = File(app.cacheDir, "audit.pk")
        drive { BackupFileManager(app).packData(out.absolutePath) }
        db.ruleChangeAuditDao().markUndone(id)
        drive { BackupFileManager(app).unpackData(out) }
        assertEquals(audit.copy(id = id), Db.get().ruleChangeAuditDao().get(id))
    }

    private fun restoreLegacy(version: Int) = runBlocking<Unit> {
        val manager = BackupFileManager(app)
        val id = BillAPI.put(BillInfoModel(money = 108.75, remark = "旧版账单"))
        val out = File(app.cacheDir, "export.pk")
        drive { manager.packData(out.absolutePath) }
        val temp = File(app.cacheDir, "legacy").apply { mkdirs() }
        ZipUtils.unzip(out.absolutePath, temp.absolutePath)
        val schema = com.google.gson.JsonParser.parseString(
            File("../core/schemas/org.ezbook.server.db.AppDatabase/$version.json").readText()
        ).asJsonObject.getAsJsonObject("database")
        SQLiteDatabase.openDatabase(temp.resolve("auto.db").path, null, SQLiteDatabase.OPEN_READWRITE).use { file ->
            file.execSQL("DROP TABLE rule_change_audit")
            if (version == 21) listOf("external_bill", "refund_match", "mcp_write_audit", "ledger_sync_state").forEach {
                file.execSQL("DROP TABLE $it")
            }
            schema.getAsJsonArray("setupQueries").forEach { file.execSQL(it.asString) }
            file.version = version
        }
        val old = File(app.cacheDir, "old-v203.pk")
        ZipUtils.zipAll(temp, old.absolutePath, excludeRootDir = true)
        db.settingDao().set("marker", "live")
        drive { manager.unpackData(old) }
        assertEquals(null, setting("marker"))
        assertEquals(108.75, BillAPI.get(id)!!.money, 0.0)
        assertEquals("旧版账单", BillAPI.get(id)!!.remark)
        assertEquals(23, Db.get().openHelper.readableDatabase.version)
        assertEquals(0, Db.get().externalBillDao().count())
    }

    @Test fun v203WithMissingBillTableCannotReplaceLiveLedger() = runBlocking<Unit> {
        val manager = BackupFileManager(app)
        db.settingDao().set("marker", "archive")
        val out = File(app.cacheDir, "archive.pk")
        drive { manager.packData(out.absolutePath) }
        val temp = File(app.cacheDir, "broken").apply { mkdirs() }
        ZipUtils.unzip(out.absolutePath, temp.absolutePath)
        SQLiteDatabase.openDatabase(temp.resolve("auto.db").path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("DROP TABLE BillInfoModel")
        }
        val damaged = File(app.cacheDir, "damaged.pk")
        ZipUtils.zipAll(temp, damaged.absolutePath, excludeRootDir = true)
        db.settingDao().set("marker", "live")
        val id = BillAPI.put(BillInfoModel(money = 88.0))
        val error = runCatching { drive { manager.unpackData(damaged) } }.exceptionOrNull()
        assertTrue(error.toString(), error is RestoreBackupException)
        assertTrue(damaged.isFile)
        assertEquals("live", setting("marker"))
        assertEquals(88.0, BillAPI.get(id)!!.money, 0.0)
    }

    @Test fun rejectsTooOldBackup() = runBlocking {
        val dir = File(app.cacheDir, "old").apply { deleteRecursively(); mkdirs() }
        dir.resolve("auto.index").writeText("""{"version":100,"versionName":"1.0"}""")
        val zip = File(app.cacheDir, "old.pk").apply { delete() }
        ZipUtils.zipAll(dir, zip.absolutePath, excludeRootDir = true)
        try {
            drive { BackupFileManager(app).unpackData(zip) }; fail("expected rejection")
        } catch (e: RestoreBackupException) {
            assertTrue(e.message!!, e.message!!.contains("1.0"))
        }
    }

    @Test fun webdavBackupUploadsAndMapsAuthErrors() = runBlocking {
        val puts = mutableListOf<String>()
        var auth = true
        license.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!auth) return MockResponse().setResponseCode(401)
                if (request.method == "PUT") puts += request.path!!
                return MockResponse().setResponseCode(if (request.method == "PROPFIND") 207 else 201)
                    .setBody("<d:multistatus xmlns:d=\"DAV:\"></d:multistatus>")
            }
        }
        PrefManager.lastBackupTime = 0L
        PrefManager.webdavUrl = license.url("/dav").toString()
        PrefManager.webdavUser = "u"; PrefManager.webdavPassword = "p"
        val ok = drive { BackupManager(app).createWebDAVBackup() }
        assertTrue(ok.toString(), ok is BackupResult.Success)
        assertTrue("manual webdav backup should update lastBackupTime", PrefManager.lastBackupTime > 0L)
        assertTrue(puts.toString(), puts.any { it.endsWith(".pk") })

        auth = false
        val bad = drive { BackupManager(app).createWebDAVBackup() }
        assertTrue(bad.toString(), bad is BackupResult.Failure && bad.message.contains("401"))
    }

    @Test fun localBackupWithoutPermissionFailsFast() = runBlocking {
        PrefManager.localBackupPath = "content://x/tree/none"
        val r = drive { BackupManager(app).createLocalBackup() }
        assertTrue(r is BackupResult.Failure)
    }
}
