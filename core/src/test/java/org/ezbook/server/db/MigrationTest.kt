package org.ezbook.server.db

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.After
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

    @Test fun migratesActual21WithoutChangingOldTables() = migrateTo23(21)
    @Test fun migratesActual22WithoutChangingOldTables() = migrateTo23(22)

    private fun migrateTo23(version: Int) {
        val file = app.getDatabasePath("autoAccount.db").apply { parentFile!!.mkdirs(); delete() }
        val old = JsonParser.parseString(File("schemas/org.ezbook.server.db.AppDatabase/${maxOf(version, 21)}.json").readText())
            .asJsonObject.getAsJsonObject("database")
        val current = JsonParser.parseString(File("schemas/org.ezbook.server.db.AppDatabase/23.json").readText())
            .asJsonObject.getAsJsonObject("database")
        assertEquals(old.getAsJsonArray("entities").toList(), current.getAsJsonArray("entities").take(old.getAsJsonArray("entities").size()))
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            statements(version).forEach { db.execSQL(it) }
            old.getAsJsonArray("setupQueries").forEach { db.execSQL(it.asString) }
            db.execSQL("INSERT INTO SettingModel(`key`, value) VALUES('legacy', '账本')")
            db.version = version
        }
        Db.init(app)
        runBlocking {
            val db = Db.get()
            assertEquals("账本", db.settingDao().query("legacy")!!.value)
            assertEquals(23, db.openHelper.readableDatabase.version)
            assertEquals(0, db.ruleChangeAuditDao().list().size)
            assertEquals(0, db.externalBillDao().count())
            assertEquals(null, db.ledgerSyncStateDao().get())
            assertEquals(0, db.mcpWriteAuditDao().list().size)
            assertEquals(0, db.refundMatchDao().byLocalBill(1).size)
        }
    }

    @Test fun migrates18To23PreservingData() {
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
        Db.get().openHelper.readableDatabase.query("PRAGMA user_version").use { c -> c.moveToFirst(); assertEquals(23, c.getInt(0)) }
        Db.get().openHelper.readableDatabase.query("SELECT image FROM AppDataModel").close()
    }
}
