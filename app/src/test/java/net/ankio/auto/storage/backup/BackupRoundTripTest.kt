package net.ankio.auto.storage.backup

import android.database.sqlite.SQLiteDatabase
import com.google.gson.JsonParser
import net.ankio.auto.BuildConfig
import net.ankio.auto.adapter.AppAdapterManager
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
import org.ezbook.server.db.model.AppDataModel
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
        check(app.getSharedPreferences("it", 0).edit().commit())
        PrefManager.syncAllToBackend()
        val out = File(app.cacheDir, "retention.pk")
        drive { BackupFileManager(app).packData(out.absolutePath) }
        val extracted = app.cacheDir.resolve("retention-check")
        ZipUtils.unzip(out.path, extracted.path)
        val stored = extracted.resolve(PreferencesSnapshot.SNAPSHOT_PREFS_PATH).resolve("it.xml")
        assertTrue(stored.readText().contains(Setting.LOCAL_BILL_CACHE_DAYS))
        db.settingDao().set(Setting.LOCAL_BILL_CACHE_DAYS, "30")
        drive { BackupFileManager(app).unpackData(out) }
        assertNull(setting(Setting.LOCAL_BILL_CACHE_DAYS))
        assertEquals(7, PrefManager.localBillCacheDays)
    }

    @Test fun packThenRestoreBringsDatabaseBack() = runBlocking {
        db.settingDao().set("marker", "before-backup")
        val out = File(app.cacheDir, "b.pk").apply { delete() }
        drive { BackupFileManager(app).packData(out.absolutePath) }

        val unz = File(app.cacheDir, "chk").apply { deleteRecursively() }
        ZipUtils.unzip(out.absolutePath, unz.absolutePath)
        val index = unz.resolve("auto.index").readText()
        assertTrue(index, index.contains("\"version\":${BackupFileManager.SUPPORT_VERSION}"))
        val manifest = JsonParser.parseString(index).asJsonObject
        assertEquals("com.ackerly.billbeacon", manifest["packageName"].asString)
        assertEquals(BuildConfig.VERSION_NAME, manifest["versionName"].asString)
        assertTrue(unz.resolve("auto.db").length() > 0)

        db.settingDao().set("marker", "after-backup")
        drive { BackupFileManager(app).unpackData(out) }
        assertEquals("before-backup", setting("marker"))
        assertTrue("source archive consumed", !out.exists())
    }

    @Test fun oldPackagePlainV203RestoresLocalLedger() = restoreOldPackage("net.ankio.auto", false)

    @Test fun oldPackageEncryptedV203RestoresLocalLedger() = restoreOldPackage("net.ankio.auto", true)

    @Test fun oldPackageV203PreservesExternalLedger() = restoreOldPackage("com.wangc.bill", true)

    private fun restoreOldPackage(selected: String, encrypted: Boolean) {
        val manager = BackupFileManager(app)
        val archive = app.cacheDir.resolve("old-package.pk")
        val source = app.cacheDir.resolve("old-unpacked")
        val id = drive {
            val id = BillAPI.put(BillInfoModel(money = 12.5))
            manager.packData(archive.path)
            BillAPI.remove(id)
            id
        }
        ZipUtils.unzip(archive.path, source.path)
        val index = source.resolve("auto.index")
        val manifest = JsonParser.parseString(index.readText()).asJsonObject
        assertEquals(203, manifest["version"].asInt)
        manifest.addProperty("packageName", "net.ankio.auto")
        manifest.addProperty("versionName", "4.0.2-custom.10")
        index.writeText(manifest.toString())
        val settings = source.resolve(PreferencesSnapshot.SNAPSHOT_PREFS_PATH).apply { mkdirs() }
        settings.resolve("settings.xml").writeText(
            """<map><string name="${Setting.BOOK_APP_ID}">$selected</string></map>"""
        )
        val recovery = if (encrypted) "x".repeat(32) else null
        ZipUtils.zipAll(source, archive.path, recovery, excludeRootDir = true,
            comment = recovery?.let { BackupKey.ARCHIVE_TAG })
        net.lingala.zip4j.ZipFile(archive).use { assertEquals(encrypted, it.isEncrypted) }
        assertNull(drive { BillAPI.get(id) })
        drive { manager.unpackData(archive, recovery) }
        assertEquals(12.5, drive { BillAPI.get(id) }!!.money, 0.0)
        // 宿主不启动新进程。用新名称让 Android 重新读取已还原的 XML，绕过旧偏好对象的缓存。
        val installed = File(app.applicationInfo.dataDir, "shared_prefs")
        installed.resolve("settings.xml").copyTo(installed.resolve("reloaded.xml"))
        val restored = app.getSharedPreferences("reloaded", 0)
        assertEquals(selected, restored.getString(Setting.BOOK_APP_ID, null))
        PrefManager.useForTest(restored)
        val expected = if (selected == "net.ankio.auto") BuildConfig.APPLICATION_ID else selected
        assertEquals(expected, PrefManager.bookApp)
        assertEquals(expected, AppAdapterManager.adapter().pkg)
        assertFalse(PrefManager.enableUpstreamRuleReport)
    }

    @Test fun restoresV203WithRealV21SchemaAndOriginalBill() = restoreLegacy(21)
    @Test fun restoresV203WithRealV22SchemaAndOriginalBill() = restoreLegacy(22)

    @Test fun restoresV203WithRealV23SchemaAndOriginalBill() = restoreLegacy(23)

    @Test fun ruleAuditAndBufferSurviveV24Backup() = runBlocking<Unit> {
        val audit = org.ezbook.server.db.model.RuleChangeAuditModel(
            summary = "test", operationsJson = "[]", beforeJson = "{}", afterJson = "{}"
        )
        val id = db.ruleChangeAuditDao().insert(audit)
        val source = db.dataDao().insert(AppDataModel().apply { data = "Synthetic source" })
        val bill = BillInfoModel(money = 32.1, appDataId = source, syncError = "Offline")
        val billId = BillAPI.put(bill)
        val out = File(app.cacheDir, "audit.pk")
        drive { BackupFileManager(app).packData(out.absolutePath) }
        db.ruleChangeAuditDao().markUndone(id)
        BillAPI.remove(billId)
        db.dataDao().delete(source)
        drive { BackupFileManager(app).unpackData(out) }
        assertEquals(audit.copy(id = id), Db.get().ruleChangeAuditDao().get(id))
        assertEquals(source, BillAPI.get(billId)!!.appDataId)
        assertEquals("Synthetic source", Db.get().dataDao().byId(source)?.data)
        assertEquals("Offline", BillAPI.get(billId)!!.syncError)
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
            file.execSQL("ALTER TABLE BillInfoModel DROP COLUMN appDataId")
            file.execSQL("ALTER TABLE BillInfoModel DROP COLUMN syncError")
            if (version < 23) file.execSQL("DROP TABLE rule_change_audit")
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
        assertEquals(0L, BillAPI.get(id)!!.appDataId)
        assertEquals("", BillAPI.get(id)!!.syncError)
        assertEquals(24, Db.get().openHelper.readableDatabase.version)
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
        assertNull(setting(Setting.API_KEY))
        assertEquals("private-api", PrefManager.apiKey)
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
        PrefManager.backupEncrypt = true
        val key = BackupKey.current()
        drive {
            db.settingDao().set("marker", "old")
            manager.packData(out.path)
            db.settingDao().set("marker", "live")
        }
        net.lingala.zip4j.ZipFile(out).use { zip ->
            assertTrue(zip.fileHeaders.filterNot { it.isDirectory }.all { it.isEncrypted })
        }
        val failure = runCatching { drive { manager.unpackData(out, "a".repeat(32)) } }.exceptionOrNull()
        assertEquals(app.getString(net.ankio.auto.R.string.restore_password_error), failure?.message)
        assertEquals("live", setting("marker"))
        assertEquals(key, BackupKey.current())
        drive { manager.unpackData(out, key) }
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

    @Test fun defaultArchiveIsPortableAndRestoreInvalidatesCredentials() {
        val manager = BackupFileManager(app)
        val archive = app.cacheDir.resolve("portable-default.pk")
        assertFalse(PrefManager.backupEncrypt)
        PrefManager.apiUri = "https://a.invalid"
        PrefManager.apiKey = "private-model-key"
        drive { manager.packData(archive.path) }
        net.lingala.zip4j.ZipFile(archive).use { assertFalse(it.isEncrypted) }
        PrefManager.agentApiKey = "private-assistant-key"
        PrefManager.billExportToken = "private-export"
        PrefManager.webdavPassword = "private-dav"
        PrefManager.yimuMcpToken = "private-yimu"
        drive { manager.unpackData(archive) }
        assertTrue(listOf(PrefManager.apiKey, PrefManager.agentApiKey, PrefManager.billExportToken,
            PrefManager.webdavPassword, PrefManager.yimuMcpToken).all(String::isEmpty))
    }

    @Test fun incompatibleManifestAndUnwritablePreferencesNeverReplaceTheLiveDatabase() {
        val manager = BackupFileManager(app)
        val archive = app.cacheDir.resolve("source.pk")
        val unpacked = app.cacheDir.resolve("unpacked")
        drive { manager.packData(archive.path) }
        ZipUtils.unzip(archive.path, unpacked.path)
        val index = unpacked.resolve("auto.index")
        val original = index.readText()
        val id = drive { BillAPI.put(BillInfoModel(money = 327.0)) }
        fun reject(manifest: String) {
            index.writeText(manifest)
            ZipUtils.zipAll(unpacked, archive.path, excludeRootDir = true)
            val error = runCatching { drive { manager.unpackData(archive) } }.exceptionOrNull()
            assertTrue(error is RestoreBackupException)
            assertEquals(327.0, drive { BillAPI.get(id) }!!.money, 0.0)
            assertTrue(archive.isFile)
        }
        reject("""{"version":999}""")
        reject("""{"version":203,"packageName":"other"}""")
        reject("""{"version":203,"packageName":"net.ankio.auto.other"}""")
        reject("""{"version":203,"packageName":null}""")
        reject("""{"version":203,"packageName":"net.ankio.auto","backupType":"bad"}""")
        reject("""{"version":203,"backupType":"bad"}""")
        reject("""{"version":203.5}""")
        val shared = File(app.applicationInfo.dataDir, "shared_prefs").apply { mkdirs() }
        unpacked.resolve(PreferencesSnapshot.SNAPSHOT_PREFS_PATH).mkdirs()
        check(shared.setWritable(false, false))
        try { reject(original) } finally { check(shared.setWritable(true, true)) }
    }

    @Test fun failedPreferenceInstallRollsBackBothDirectoriesAndDatabase() {
        val archive = app.cacheDir.resolve("snapshot.db")
        val local = app.cacheDir.resolve("local")
        val snapshot = app.cacheDir.resolve("candidate")
        val workspace = app.cacheDir.resolve("staging").apply { mkdirs() }
        fun File.write(path: String, value: String) = resolve(path).apply {
            parentFile!!.mkdirs()
            writeText(value)
        }
        val live = local.write("shared_prefs/settings.xml", "old")
        val kv = local.write("files/mmkv/settings", "original")
        snapshot.write("data_dir/shared_prefs/settings.xml", "new")
        snapshot.write("data_dir/files/mmkv/settings", "replacement")
        val replacement = PreferencesSnapshot.stage(snapshot, local, workspace)
        workspace.resolve("old-mmkv").mkdir()
        workspace.resolve("old-mmkv/occupied").writeText("occupied")
        drive {
            // 回滚需要真实的 SQLite 文件，不能让 close() 丢弃内存数据库。
            Db.init(app)
            check(net.ankio.auto.http.api.DatabaseAPI.export(archive))
            val id = BillAPI.put(BillInfoModel(money = 11.25))
            var attempted = false
            val ok = net.ankio.auto.http.api.DatabaseAPI.import(archive) {
                attempted = true
                replacement.install()
            }
            assertTrue(attempted)
            assertFalse(ok)
            assertEquals(11.25, BillAPI.get(id)!!.money, 0.0)
        }
        assertEquals("old", live.readText())
        assertEquals("original", kv.readText())
    }

    @Test fun strictRetentionOnlyDeletesOwnedBackups() {
        assertTrue(isBackup("backup_4.0-custom(203)_1700000000000.pk"))
        listOf("other.pk", "backup_4(203)_999.pk", "backup_4(203)_0000000000.pk",
            "backup_x(203)_1700000000000.pk.tmp", "backup_4(203)_1700000000000.pk/").forEach {
            assertFalse(isBackup(it))
        }
        assertTrue(validWebDAVUrl("http://127.0.0.1/dav"))
        assertTrue(validWebDAVUrl("http://[::1]:8080/dav"))
        assertTrue(validWebDAVUrl("http://172.31.2.1/dav"))
        assertFalse(validWebDAVUrl("http://172.32.2.1/dav"))
        assertFalse(validWebDAVUrl("http://public.invalid/dav"))
        assertFalse(validWebDAVUrl("https://user:pwd@public.invalid/dav"))
        val removed = java.util.concurrent.CopyOnWriteArrayList<String>()
        var uploaded = ""
        license.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                when (request.method) {
                    "PUT" -> uploaded = path.substringAfterLast("/")
                    "DELETE" -> removed.add(path.substringAfterLast("/"))
                    "PROPFIND" -> {
                        val rows = listOf(uploaded, "other.pk", "backup_4(203)_999.pk",
                            "backup_4(203)_1500000000000.pk").joinToString("") {
                            "<d:response><d:href>/dav/AutoAccounting/$it</d:href></d:response>"
                        }
                        return MockResponse().setResponseCode(207)
                            .setBody("""<d:multistatus xmlns:d="DAV:">$rows</d:multistatus>""")
                    }
                }
                return MockResponse().setResponseCode(201)
            }
        }
        PrefManager.webdavUrl = license.url("/dav").toString()
        PrefManager.webdavUser = "tester"
        PrefManager.webdavPassword = "example-secret"
        PrefManager.backupKeepCount = 1
        assertTrue(drive { BackupManager(app).createWebDAVBackup() } is BackupResult.Success)
        assertEquals(listOf("backup_4(203)_1500000000000.pk"), removed.toList())
        assertEquals(uploaded, drive { WebDAVManager().listLatest() }.getOrThrow())
    }
}
