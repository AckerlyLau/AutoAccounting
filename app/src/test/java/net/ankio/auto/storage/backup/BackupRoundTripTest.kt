package net.ankio.auto.storage.backup

import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test fun deviceMigrationScrubsPreferencesRoomAndExportWithoutBreakingTheLiveProfile() {
        val prefs = app.getSharedPreferences("it", 0)
        prefs.edit().putString(Setting.BILL_EXPORT_TOKEN, "private-old-export").commit()
        drive { db.settingDao().set(Setting.BILL_EXPORT_TOKEN, "private-old-export") }
        assertEquals("private-old-export", PrefManager.billExportToken)
        assertTrue(!prefs.contains(Setting.BILL_EXPORT_TOKEN))
        PrefManager.billExportToken = "private-new-export"
        PrefManager.yimuMcpToken = "private-mcp"
        PrefManager.token = "private-license"
        PrefManager.webdavPassword = "private-dav"
        PrefManager.apiKey = "private-api"
        PrefManager.agentApiKey = "private-agent"
        drive { PrefManager.syncAllToBackend() }
        val out = File(app.cacheDir, "secure.pk")
        drive { BackupFileManager(app).packData(out.absolutePath) }
        assertEquals("private-api", setting(Setting.API_KEY))
        for (key in listOf(Setting.TOKEN, Setting.WEBDAV_PASSWORD, Setting.BILL_EXPORT_TOKEN,
            Setting.YIMU_MCP_TOKEN, Setting.AGENT_API_KEY)) assertEquals(null, setting(key))
        val target = app.cacheDir.resolve("opened")
        ZipUtils.unzip(out.path, target.path)
        for (file in target.walk().filter { it.isFile }) {
            assertTrue(file.name, !file.readBytes().toString(Charsets.ISO_8859_1).contains("private-"))
        }
        assertEquals("private-new-export", PrefManager.billExportToken)
    }

    @Test fun backupNeedsTheSeparateRecoveryCodeAndFailurePreservesLiveData() {
        val out = File(app.cacheDir, "portable.pk")
        val manager = BackupFileManager(app)
        val key = BackupKey.current()
        drive {
            db.settingDao().set("marker", "old")
            manager.packData(out.path)
            db.settingDao().set("marker", "live")
        }
        net.lingala.zip4j.ZipFile(out).use { zip ->
            assertTrue(zip.fileHeaders.filterNot { it.isDirectory }.all { it.isEncrypted })
        }
        assertTrue(BackupKey.useOnce("a".repeat(32)))
        assertTrue(runCatching { drive { manager.unpackData(out) } }.isFailure)
        assertEquals("live", setting("marker"))
        assertEquals(key, BackupKey.current())
        assertTrue(BackupKey.useOnce(key))
        drive { manager.unpackData(out) }
        assertEquals("old", setting("marker"))
    }

    @Test fun backupGateSerializesOwnersAndRemovesEveryPrivateWorkspace() {
        var concurrent = 0
        val directories = mutableSetOf<File>()
        drive {
            kotlinx.coroutines.coroutineScope { (1..5).map {
                async(kotlinx.coroutines.Dispatchers.IO) {
                    BackupGate.run(app) { dir ->
                        assertEquals(1, ++concurrent)
                        assertTrue(directories.add(dir))
                        dir.resolve("copy.pk").writeText("copy")
                        delay(15)
                        concurrent--
                    }
                }
            }.awaitAll() }
        }
        assertEquals(5, directories.size)
        assertTrue(directories.none(File::exists))
    }

    @Test fun localRestoreFailureAndBadArchivesLeaveNoTemporaryFiles() {
        val bad = File(app.cacheDir, "damaged.pk").apply { writeText("broken") }
        val target = File(app.cacheDir, "extract")
        assertTrue(runCatching { ZipUtils.unzip(bad.path, target.path) }.isFailure)
        assertTrue(runCatching { ZipUtils.zipAll(target.resolve("absent"), bad.path) }.isFailure)
        val failure = drive { RestoreManager(app).restoreFromLocal(android.net.Uri.fromFile(bad)) }
        assertTrue(failure.isFailure)
        assertEquals("broken", bad.readText())
        assertTrue(app.cacheDir.listFiles().orEmpty().none { it.name.startsWith("backup-") })
    }

    @Test fun legacyMcpAliasNeverTravelsInXmlOrRoomSnapshot() {
        val key = "yimu_mcp_token"
        val value = "old-device-credential"
        val settings = app.getSharedPreferences("settings", 0)
        settings.edit().putString(key, value).putString("keep", "yes").commit()
        val prefs = app.getSharedPreferences("it", 0)
        prefs.edit().putString(key, value).commit()
        val archive = app.cacheDir.resolve("legacy-token.pk")
        drive {
            db.settingDao().set(key, value)
            BackupFileManager(app).packData(archive.path)
            assertNull(db.settingDao().query(key))
        }
        assertFalse(settings.contains(key) || prefs.contains(key))
        assertEquals("yes", settings.getString("keep", ""))
        val output = app.cacheDir.resolve("legacy-open")
        ZipUtils.unzip(archive.path, output.path)
        output.walk().filter { it.isFile }.forEach {
            assertFalse(it.readBytes().toString(Charsets.ISO_8859_1).contains(value))
        }
    }
}
