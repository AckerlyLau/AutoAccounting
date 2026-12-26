package net.ankio.auto.update

import androidx.activity.ComponentActivity
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import net.ankio.auto.storage.ZipUtils
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.ezbook.server.constant.DataType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.CategoryMapModel
import org.ezbook.server.db.model.RuleModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class RuleUpdateHelperTest : AppServerTestBase() {

    private fun buildZip(token: String?, customize: (File) -> Unit = {}): ByteArray {
        val dist = File(app.cacheDir, "src-dist").apply { deleteRecursively(); mkdirs() }
        dist.resolve("common.js").writeText("var common=1;")
        dist.resolve("category.js").writeText("var cat=1;")
        dist.resolve("rules.json").writeText(
            """[{"ruleType":"notice","ruleName":"wx_pay","ruleChineseName":"微信支付","ruleApp":"com.tencent.mm","path":"wx.js"},
                {"ruleType":"app","ruleName":"ali_pay","ruleChineseName":"支付宝","ruleApp":"com.eg.android.AlipayGphone","path":"ali.js"}]"""
        )
        dist.resolve("wx.js").writeText("return 'wx';")
        dist.resolve("ali.js").writeText("return 'ali';")
        dist.resolve("category.json").writeText("""["餐饮","交通"]""")
        customize(dist)
        val zip = File(app.cacheDir, "out.zip").apply { delete() }
        ZipUtils.zipAll(dist, zip.absolutePath, token, excludeRootDir = true)
        return zip.readBytes()
    }

    private fun serve(version: String, zip: ByteArray) {
        license.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path!!.startsWith("/rule/latest") ->
                    MockResponse().setBody("""{"version":"$version","log":"更新","date":"2026-10-16"}""")
                request.path!!.startsWith("/rule/download") ->
                    MockResponse().setBody(Buffer().write(zip))
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    @Test fun checkReturnsNewerOnlyAndClearsCacheOnFailure() = runBlocking {
        serve("v1.0.0", ByteArray(0))
        PrefManager.ruleVersion = "v0.9.0"
        assertEquals("v1.0.0", RuleUpdateHelper.check()!!.version)
        PrefManager.ruleVersion = "v1.0.0"
        assertNull("same version is not an update", RuleUpdateHelper.check())
        val req = license.takeRequest()
        assertTrue(req.getHeader("X-Signature")!!.matches(Regex("[0-9a-f]{64}")))
    }

    @Test fun updateRuleWritesRulesCategoriesAndVersion() = runBlocking {
        PrefManager.token = "secret-token"
        serve("v1.2.0", buildZip("secret-token"))
        // 现存：一条系统规则（保留开关）、一个过期映射
        val existing = RuleModel().apply {
            name = "微信支付"; systemRuleName = "wx_pay"; app = "com.tencent.mm"; creator = "system"
            type = DataType.NOTICE.name; js = "old"; enabled = false; autoRecord = true
        }
        existing.id = db.ruleDao().insert(existing).toInt()
        db.categoryMapDao().insert(CategoryMapModel().apply { name = "过期"; mapName = "过期" })

        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val job = kotlinx.coroutines.GlobalScope.async(kotlinx.coroutines.Dispatchers.IO) {
            RuleUpdateHelper.updateRule(activity, UpdateModel("log", "2026-10-16", "v1.2.0"))
        }
        drive { kotlinx.coroutines.withTimeout(10_000) { job.join() } }
        job.await()

        assertEquals("v1.2.0", PrefManager.ruleVersion)
        assertEquals("2026-10-16", PrefManager.ruleUpdate)
        val rules = db.ruleDao().loadAllSystem().associateBy { it.systemRuleName }
        assertEquals(setOf("wx_pay", "ali_pay"), rules.keys)
        val wx = rules.getValue("wx_pay")
        assertEquals(existing.id, wx.id)
        assertEquals("return 'wx';", wx.js)
        assertFalse("user's enabled flag kept", wx.enabled)
        // #1396: 规则更新遵循全局 autoRecordBill 开关（默认 false）
        assertFalse(wx.autoRecord)
        assertFalse(rules.getValue("ali_pay").autoRecord)
        assertEquals(DataType.DATA.name, rules.getValue("ali_pay").type)
        assertEquals("var common=1;", db.settingDao().query(Setting.JS_COMMON)?.value)
        assertEquals(listOf("交通", "过期", "餐饮"), db.categoryMapDao().loadWithoutLimit().map { it.name }.sorted())
    }

    @Test fun malformedCommonRejectsTheWholeDownload() = installCloudPack("common.js")

    @Test fun malformedCategoryRejectsTheWholeDownload() = installCloudPack("category.js")

    @Test fun malformedItemRejectsTheWholeDownload() = installCloudPack("ali.js")

    @Test fun validPackWithTrailingCommentAdvancesBothVersions() = installCloudPack()

    @Test fun downloadedPackRollsBackWhenAMappingWriteFails() = installCloudPack(abort = true)

    private fun installCloudPack(invalid: String? = null, abort: Boolean = false) {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        PrefManager.token = "rule-test-zip"
        fun download(version: String, date: String, customize: (File) -> Unit): Boolean {
            serve(version, buildZip(PrefManager.token, customize))
            return drive { RuleUpdateHelper.updateRule(activity.get(), UpdateModel("test", date, version)) }
        }
        fun scripts(dist: File, value: Int) {
            dist.resolve("common.js").writeText("var common=$value; // no trailing newline")
            dist.resolve("category.js").writeText("var category={get:function(){return {category:'food'};}};")
            dist.resolve("wx.js").writeText("var wx_pay={get:function(){return {money:$value};}}; // end")
            dist.resolve("ali.js").writeText("var ali_pay={get:function(){return {money:$value};}};")
        }
        try {
            assertTrue(download("v1.4.0", "2026-10-16") { scripts(it, 41) })
            if (abort) db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER reject_category BEFORE INSERT ON CategoryMapModel BEGIN SELECT RAISE(ABORT,'test'); END")
            val applied = download("v1.5.0", "2026-10-17") { dist ->
                scripts(dist, 42)
                dist.resolve("category.json").writeText("""["交通","购物"]""")
                invalid?.let { dist.resolve(it).writeText("const incomplete = ; // invalid-marker") }
            }
            val expected = invalid == null && !abort
            assertEquals(expected, applied)
            val version = if (expected) "v1.5.0" else "v1.4.0"
            val value = if (expected) 42 else 41
            assertEquals(version, PrefManager.ruleVersion)
            assertEquals(if (expected) "2026-10-17" else "2026-10-16", PrefManager.ruleUpdate)
            drive {
                PrefManager.drainForTest()
                assertEquals(version, db.settingDao().query(Setting.RULE_VERSION)?.value)
                assertEquals("var common=$value; // no trailing newline", db.settingDao().query(Setting.JS_COMMON)?.value)
                assertEquals("var category={get:function(){return {category:'food'};}};",
                    db.settingDao().query(Setting.JS_CATEGORY)?.value)
                val rows = db.ruleDao().loadAllSystem()
                assertEquals(2, rows.size)
                assertTrue(rows.all { "money:$value" in it.js })
                assertEquals(if (expected) setOf("交通", "购物") else setOf("餐饮", "交通"),
                    db.categoryMapDao().loadWithoutLimit().map { it.name }.toSet())
                assertFalse("invalid-marker" in net.ankio.auto.storage.Logger.packageLogs(app).readText())
            }
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test fun failedDownloadKeepsVersion() = runBlocking {
        license.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(500)
        }
        PrefManager.ruleVersion = "v1.0.0"
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val job = kotlinx.coroutines.GlobalScope.async(kotlinx.coroutines.Dispatchers.IO) {
            RuleUpdateHelper.updateRule(activity, UpdateModel("log", "d", "v2.0.0"))
        }
        drive { kotlinx.coroutines.withTimeout(10_000) { job.join() } }
        assertEquals("v1.0.0", PrefManager.ruleVersion)
    }

    @Test fun corruptDownloadCannotReusePreviousFilesOrLeaveAStaleVersion() {
        val cache = net.ankio.auto.storage.CacheManager
        cache.putStringForever("rule_version", "stale")
        val folder = app.cacheDir.resolve("rule")
        folder.mkdirs()
        folder.resolve("leftover").writeText("stale")
        serve("v1.1.0", "broken".toByteArray())
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            assertFalse(drive { RuleUpdateHelper.updateRule(activity.get(), UpdateModel("log", "d", "v1.1.0")) })
            assertNull(cache.getString("rule_version"))
            assertFalse(folder.exists())
            assertFalse(app.cacheDir.resolve("rule.zip").exists())
            assertTrue(drive { db.ruleDao().loadAllSystem().isEmpty() })
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test fun replacementDeletesRecentObsoleteRulesAndOnlyUnchangedManagedMaps() = drive {
        buildZip(null)
        val dist = File(app.cacheDir, "src-dist")
        val dao = db.categoryMapDao()
        dao.insert(CategoryMapModel().apply { name = "餐饮"; mapName = "餐饮" })
        dao.insert(CategoryMapModel().apply { name = "个人"; mapName = "自定" })
        db.ruleDao().insert(RuleModel().apply {
            creator = "system"; app = "demo"; name = "旧"; type = "NOTICE"
            systemRuleName = "removed"; updateAt = System.currentTimeMillis()
        })
        RuleUpdateHelper.applyPack(dist, "v1")
        assertFalse(db.ruleDao().loadAllSystem().any { it.systemRuleName == "removed" })
        dist.resolve("category.json").writeText("""["购物"]""")
        RuleUpdateHelper.applyPack(dist, "v2")
        assertEquals("自定", dao.query("个人")?.mapName)
        assertEquals("餐饮", dao.query("餐饮")?.mapName)
        assertNull(dao.query("交通"))
    }

    @Test fun incompleteOrInvalidRulePackAndSqlAbortNeverCommitPartially() = drive {
        buildZip(null)
        val dist = File(app.cacheDir, "src-dist")
        val index = dist.resolve("rules.json")
        val valid = index.readText()
        suspend fun reject() {
            assertTrue(runCatching { RuleUpdateHelper.applyPack(dist, "v2") }.isFailure)
            assertTrue(db.ruleDao().loadAllSystem().isEmpty())
            assertNull(db.settingDao().query(Setting.JS_COMMON))
            assertNull(db.settingDao().query(Setting.RULE_VERSION))
            assertTrue(db.categoryMapDao().loadWithoutLimit().isEmpty())
        }
        for (invalid in listOf("[]", valid.replace("ali.js", "../ali.js"),
            valid.replace("ali.js", "wx.js"), valid.replace("ali_pay", "wx_pay"))) {
            index.writeText(invalid)
            reject()
        }
        index.writeText(valid)
        dist.resolve("category.json").delete()
        reject()
        dist.resolve("category.json").writeText("""["餐饮"]""")
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER no_rule BEFORE INSERT ON RuleModel BEGIN SELECT RAISE(ABORT,'test'); END")
        reject()
    }
}
