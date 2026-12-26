package org.ezbook.server.db

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * 迁移测试：以导出的 v21 schema 为基准，去掉 18→21 新增的列得到 v18 结构，
 * 写入旧数据后用生产 Db.init（含全部迁移）打开；Room 会在迁移后按实体校验表结构，
 * 不一致即抛出异常。同时校验旧数据保留、新列默认值正确。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MigrationTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    /** 18→19 flag；19→20 rawAccountNameFrom/To；20→21 AppDataModel.image */
    private val addedAfter18 = mapOf(
        "BillInfoModel" to listOf("flag", "rawAccountNameFrom", "rawAccountNameTo"),
        "AppDataModel" to listOf("image"),
    )

    private fun statements(version: Int): List<String> {
        val json = JsonParser.parseString(File("schemas/org.ezbook.server.db.AppDatabase/${maxOf(version, 21)}.json").readText()).asJsonObject
        return json.getAsJsonObject("database").getAsJsonArray("entities").flatMap { e ->
            val o = e.asJsonObject
            val table = o.get("tableName").asString
            var sql = o.get("createSql").asString.replace("\${TABLE_NAME}", table)
            if (version == 18) addedAfter18[table].orEmpty().forEach { col ->
                val before = sql
                sql = sql.replace(Regex(""",\s*`$col`[^,)]*"""), "")
                check(sql != before) { "column $col not found in $table" }
            }
            listOf(sql) + (o.getAsJsonArray("indices")?.map { it.asJsonObject.get("createSql").asString.replace("\${TABLE_NAME}", table) } ?: emptyList())
        }
    }

    @After fun close() { runCatching { Db.get().close() } }

    @Test fun migratesActual21WithoutChangingOldTables() = migrateTo24(21)
    @Test fun migratesActual22WithoutChangingOldTables() = migrateTo24(22)
    @Test fun migratesActual23WithoutChangingOldTables() = migrateTo24(23)

    private fun migrateTo24(version: Int) {
        val file = app.getDatabasePath("autoAccount.db").apply { parentFile!!.mkdirs(); delete() }
        val old = JsonParser.parseString(File("schemas/org.ezbook.server.db.AppDatabase/${maxOf(version, 21)}.json").readText())
            .asJsonObject.getAsJsonObject("database")
        val current = JsonParser.parseString(File("schemas/org.ezbook.server.db.AppDatabase/24.json").readText())
            .asJsonObject.getAsJsonObject("database")
        val tables = current.getAsJsonArray("entities").associateBy { it.asJsonObject["tableName"].asString }
        for (entry in old.getAsJsonArray("entities")) {
            val name = entry.asJsonObject["tableName"].asString
            val latest = tables.getValue(name).asJsonObject
            if (name == "BillInfoModel") {
                val fields = entry.asJsonObject.getAsJsonArray("fields").toList()
                assertEquals(fields, latest.getAsJsonArray("fields").take(fields.size))
                assertEquals(listOf("appDataId", "syncError"),
                    latest.getAsJsonArray("fields").drop(fields.size).map { it.asJsonObject["columnName"].asString })
            } else assertEquals(entry, latest)
        }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            statements(version).forEach { db.execSQL(it) }
            old.getAsJsonArray("setupQueries").forEach { db.execSQL(it.asString) }
            db.execSQL("INSERT INTO SettingModel(`key`, value) VALUES('legacy', '账本')")
            db.execSQL("""
                INSERT INTO BillInfoModel VALUES (
                    41,'Expend','CNY',19.8,-0.1,100,'商户','商品','餐饮','补充','日常','现金','',
                    'demo',-1,'短信','Edited','备注',0,'规则','标签',1,'原账户',''
                )
            """)
            if (version >= 22) {
                db.execSQL("INSERT INTO mcp_write_audit(writeLogId,action,localBillId,remoteBillId,summary,createdAt) VALUES ('w','add_bill',41,'R','old',10)")
            }
            if (version >= 23) {
                db.execSQL("INSERT INTO rule_change_audit VALUES (1,'历史','[]','[]','[]',11,0)")
            }
            db.version = version
        }
        val archived = file.copyTo(File(app.cacheDir, "legacy-$version.db"))
        val original = archived.readBytes()
        Db.init(app)
        runBlocking {
            val db = Db.get()
            assertEquals("账本", db.settingDao().query("legacy")!!.value)
            assertEquals(24, db.openHelper.readableDatabase.version)
            val bill = db.billInfoDao().queryId(41)!!
            assertEquals(0L, bill.appDataId)
            assertEquals("", bill.syncError)
            assertEquals(BillInfoModel(
                id = 41L, type = BillType.Expend, currency = "CNY", money = 19.8, fee = -0.1,
                time = 100L, shopName = "商户", shopItem = "商品", cateName = "餐饮", extendData = "补充",
                bookName = "日常", accountNameFrom = "现金", app = "demo", channel = "短信", state = BillState.Edited,
                remark = "备注", ruleName = "规则", tags = "标签", flag = 1, rawAccountNameFrom = "原账户",
            ), bill)
            val expected = if (version >= 23) listOf("历史") else emptyList()
            assertEquals(expected, db.ruleChangeAuditDao().list().map { it.summary })
            assertEquals(0, db.externalBillDao().count())
            assertEquals(null, db.ledgerSyncStateDao().get())
            val links = db.mcpWriteAuditDao().list()
            if (version >= 22) {
                assertEquals("R", links.single().remoteBillId)
                assertEquals("old", links.single().summary)
                assertEquals(bill, db.mcpWriteAuditDao().contexts(listOf("R")).single().local)
            } else assertEquals(0, links.size)
            assertEquals(0, db.refundMatchDao().byLocalBill(1).size)

            // 用迁移前的原文件走真实暂存、校验和替换流程，恢复后旧备份仍可再次使用。
            db.billInfoDao().clear()
            Db.import(app, archived)
            val restored = Db.get()
            assertEquals(24, restored.openHelper.readableDatabase.version)
            assertEquals(bill, restored.billInfoDao().queryId(41))
            assertEquals(links, restored.mcpWriteAuditDao().list())
            assertEquals(expected, restored.ruleChangeAuditDao().list().map { it.summary })
            assertArrayEquals(original, archived.readBytes())
        }
    }

    @Test fun migrates18To24PreservingData() {
        val file = app.getDatabasePath("autoAccount.db").apply { parentFile!!.mkdirs(); delete() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            statements(18).forEach { db.execSQL(it) }
            val billCols = db.rawQuery("PRAGMA table_info(BillInfoModel)", null).use { c ->
                generateSequence { if (c.moveToNext()) c.getString(1) else null }.toList()
            }
            check("flag" !in billCols)
            db.execSQL("INSERT INTO SettingModel(`key`, value) VALUES('legacy', 'kept')")
            db.version = 18
        }

        Db.init(app)
        runBlocking {
            assertEquals("kept", Db.get().settingDao().query("legacy")?.value)
            val id = Db.get().billInfoDao().insert(org.ezbook.server.db.model.BillInfoModel().apply { money = 1.5 })
            val bill = Db.get().billInfoDao().queryId(id)!!
            assertEquals(0, bill.flag)
            assertEquals("", bill.rawAccountNameFrom)
        }
        Db.get().openHelper.readableDatabase.query("PRAGMA user_version").use { c -> c.moveToFirst(); assertEquals(24, c.getInt(0)) }
        Db.get().openHelper.readableDatabase.query("SELECT image FROM AppDataModel").close()
    }
}
