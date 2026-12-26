package net.ankio.auto.http.api

import kotlinx.coroutines.runBlocking
import org.ezbook.server.testing.CoreTestBase
import org.ezbook.server.constant.*
import org.ezbook.server.db.model.*
import org.junit.Assert.*
import org.junit.Test

class CatalogOperationsTest : CoreTestBase() {
    @Test fun logPagesClampBoundsBeforeComputingOffsets() = runBlocking {
        db.logDao().insert((1..1001).map { LogModel(message = it.toString(), time = it.toLong()) })
        val first = LogAPI.list(page = 1, limit = 1000)
        assertEquals(1000, first.size)
        assertEquals(first, LogAPI.list(page = 0, limit = Int.MAX_VALUE))
        assertEquals(first.take(1), LogAPI.list(page = Int.MIN_VALUE, limit = 0))
        assertEquals(first[1], LogAPI.list(page = 2, limit = -1).single())
        assertEquals("1", LogAPI.list(page = 2, limit = 1001).single().message)
        assertTrue(LogAPI.list(page = Int.MAX_VALUE, limit = 1000).isEmpty())
    }

    @Test fun exportSnapshotExcludesLogsInsertedBetweenPages() = runBlocking {
        db.logDao().insert((1..1001).map { LogModel(message = it.toString(), time = 1000L) })
        val exported = LogAPI.withExportSnapshot { maxId ->
            val first = LogAPI.list(1, 1000, maxId = maxId)
            db.logDao().insert(LogModel(message = "new", time = 2000L))
            first + LogAPI.list(2, 1000, maxId = maxId)
        }
        assertEquals((1001 downTo 1).map { it.toString() }, exported.map { it.message })
        assertEquals("new", LogAPI.list(1, 1).single().message)
    }

    @Test fun nestedCategoriesAndUpdatesById() = runBlocking<Unit> {
        fun category(label: String, remote: String, parent: String, kind: BillType = BillType.Expend) =
            CategoryModel().apply {
                name = label
                remoteId = remote
                remoteBookId = "b"
                remoteParentId = parent
                type = kind
            }
        CategoryAPI.put(listOf(category("餐饮", "1", "-1"), category("午餐", "2", "1"),
            category("工资", "3", "-1", BillType.Income)), "h")
        assertEquals("餐饮", CategoryAPI.list("b", BillType.Expend, "-1").single().name)
        assertEquals("午餐", CategoryAPI.list("b", BillType.Expend, "1").single().name)
        val lunch = CategoryAPI.getByName("午餐", "b", "Expend")!!
        assertEquals("午餐", CategoryAPI.getById(lunch.id)!!.name)
        CategoryAPI.save(lunch.apply { name = "早餐" })
        assertEquals("早餐", CategoryAPI.getById(lunch.id)!!.name)
        val newId = CategoryAPI.save(category("夜宵", "4", "1"))
        assertTrue(newId > lunch.id)
        CategoryAPI.delete(newId)
        assertEquals("早餐", CategoryAPI.list("b", BillType.Expend, "1").single().name)
    }

    @Test fun updateAssetAndMappingOrder() = runBlocking<Unit> {
        AssetsAPI.put(arrayListOf(AssetsModel().apply { name = "微信" }, AssetsModel().apply { name = "工商银行" }), "a")
        val asset = AssetsAPI.getByName("微信")!!
        assertEquals("微信", AssetsAPI.getById(asset.id)!!.name)
        AssetsAPI.save(asset.apply { name = "微信零钱" })
        assertEquals("微信零钱", AssetsAPI.getById(asset.id)!!.name)
        AssetsAPI.delete(asset.id)
        assertEquals("工商银行", AssetsAPI.list().single().name)

        val id = AssetsMapAPI.put(AssetsMapModel().apply { name = "工商银行(1234)"; mapName = "" })
        AssetsMapAPI.put(AssetsMapModel().apply { name = "财付通"; mapName = "微信" })
        assertEquals("工商银行(1234)", AssetsMapAPI.empty().single().name)
        assertEquals("微信", AssetsMapAPI.getByName("财付通")!!.mapName)
        assertEquals(2, AssetsMapAPI.list(1, 0).size)
        assertEquals(1, AssetsMapAPI.list(2, 1).size)
        assertEquals("财付通", AssetsMapAPI.list(1, 10, "微信").single().name)
        assertTrue(AssetsMapAPI.updateSort(listOf(AssetsMapAPI.SortItem("财付通", 0),
            AssetsMapAPI.SortItem("工商银行(1234)", 1))))
        assertEquals(1, AssetsMapAPI.getByName("工商银行(1234)")!!.sort)
        AssetsMapAPI.remove(id)
        assertEquals("财付通", AssetsMapAPI.list(1, 0).single().name)
        assertTrue(AssetsMapAPI.reapply())
    }

    @Test fun mappingUpsertSearchAndCategoryRuleCrud() = runBlocking<Unit> {
        fun mapping(to: String) = CategoryMapModel().apply { name = "美食"; mapName = to }
        val id = CategoryMapAPI.put(mapping("餐饮"))
        assertEquals(id, CategoryMapAPI.put(mapping("吃饭")))
        assertEquals("吃饭", CategoryMapAPI.list(1, 0).single().mapName)
        assertTrue(CategoryMapAPI.list(1, 10, "x").isEmpty())
        assertEquals(id, CategoryMapAPI.list(1, 10, "美食").single().id)
        CategoryMapAPI.remove(id)
        assertTrue(CategoryMapAPI.list(1, 0).isEmpty())

        val rule = CategoryRuleModel().apply { js = "x"; element = "[]"; creator = "user" }
        rule.id = CategoryRuleAPI.put(rule)
        assertEquals(1, CategoryRuleAPI.list(1, 10).size)
        CategoryRuleAPI.put(rule.apply { js = "y" })
        assertEquals("y", CategoryRuleAPI.list().single().js)
        CategoryRuleAPI.remove(rule.id)
        assertTrue(CategoryRuleAPI.list().isEmpty())
    }

    @Test fun sourceDataFiltersAndCleanup() = runBlocking<Unit> {
        AppDataAPI.put(AppDataModel().apply {
            data = "微信支付 23.4"; type = DataType.NOTICE; app = "com.tencent.mm"; time = 1; match = true
        })
        AppDataAPI.put(AppDataModel().apply {
            data = "短信 50"; type = DataType.DATA; app = "com.android.phone"; time = 2; match = false
        })
        suspend fun records(pkg: String = "", kind: String = "", match: Boolean? = null, search: String = "") =
            AppDataAPI.list(pkg, kind, match, 1, 10, search)
        assertEquals(2, records().size)
        assertEquals("短信 50", records(match = false).single().data)
        assertEquals("短信 50", records(kind = "DATA").single().data)
        assertEquals("短信 50", records(search = "50").single().data)
        assertEquals(1, AppDataAPI.apps()["com.tencent.mm"].asInt)
        AppDataAPI.delete(records("com.tencent.mm").single().id)
        AppDataAPI.clearOld()
        assertEquals(1, records().size)
        AppDataAPI.clear()
        assertTrue(records().isEmpty())
    }

    @Test fun logBatchFiltersAndClear() = runBlocking<Unit> {
        LogAPI.add(LogLevel.ERROR, "a", "", "boom")
        LogAPI.add(LogLevel.DEBUG, "b", "", "d1")
        LogAPI.add(LogLevel.INFO, "b", "", "i1")
        LogAPI.flush()
        assertEquals(3, LogAPI.list().size)
        assertEquals("boom", LogAPI.list(levelFilter = listOf("ERROR")).single().message)
        assertEquals(2, LogAPI.list(appFilter = "b").size)
        assertEquals(1, LogAPI.list(page = 2, limit = 2).size)
        assertEquals(listOf("a", "b"), LogAPI.getApps().sorted())
        LogAPI.clear()
        assertTrue(LogAPI.list().isEmpty())
    }

    @Test fun multipleLogLevelsFilterBeforePagination() = runBlocking<Unit> {
        val now = System.currentTimeMillis()
        listOf(LogLevel.INFO, LogLevel.DEBUG, LogLevel.ERROR).forEachIndexed { i, level ->
            LogAPI.add(LogModel(level = level, app = "p", message = level.name, time = now + i))
        }
        LogAPI.add(LogModel(level = LogLevel.ERROR, app = "other", time = now + 4))
        LogAPI.flush()
        val levels = listOf("INFO", "ERROR")
        assertEquals(listOf("ERROR", "INFO"), LogAPI.list(1, 10, "p", levels).map { it.message })
        assertEquals("INFO", LogAPI.list(2, 1, "p", levels).single().message)
        assertEquals(3, db.logDao().loadPage(10, 0, "p", emptyList()).size)
    }

    @Test fun ruleFiltersAndBulkAutoRecord() = runBlocking<Unit> {
        RuleManageAPI.add(RuleModel().apply {
            app = "com.tencent.mm"; type = "NOTICE"; name = "微信支付"; systemRuleName = "wx"; creator = "system"
        })
        val user = RuleManageAPI.put(RuleModel().apply {
            app = "com.android.phone"; type = "DATA"; name = "短信工行"; systemRuleName = "icbc"; creator = "user"
        })
        assertEquals("微信支付", RuleManageAPI.list("com.tencent.mm", "", "", 1, 10).single().name)
        assertEquals("短信工行", RuleManageAPI.list("", "", "user", 1, 10).single().name)
        assertEquals(user, RuleManageAPI.list("", "DATA", "", 1, 10).single().id)
        assertEquals(user, RuleManageAPI.list("", "", "", 1, 10, "工行").single().id)
        assertTrue(RuleManageAPI.apps().has("com.android.phone"))
        assertEquals("微信支付", RuleManageAPI.system("微信支付")!!.name)
        for (value in listOf(true, false)) {
            RuleManageAPI.updateAllAutoRecord(value)
            assertTrue(RuleManageAPI.list("", "", "", 1, 10).all { it.autoRecord == value })
        }
        RuleManageAPI.delete(user)
        assertEquals(1, RuleManageAPI.list("", "", "", 1, 10).size)
        RuleManageAPI.applyRulePack(listOf(RuleModel().apply {
            creator = "system"
            name = "新规则"
            systemRuleName = "new_rule"
            type = "NOTICE"
            app = "example"
            js = "void 0"
        }), "void 0", "void 0", listOf("日常"), "2")
        assertEquals("新规则", RuleManageAPI.list("", "", "system", 1, 10).single().name)
    }

    @Test fun failedIndividualHistoryUpdateDoesNotReportReapplySuccess() = runBlocking {
        db.billInfoDao().insert(BillInfoModel(time = System.currentTimeMillis(), money = 1.0))
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER reject_reapply BEFORE UPDATE ON BillInfoModel BEGIN SELECT RAISE(ABORT,'failure'); END")
        // 无变化的历史行不触发 UPDATE，有变化的行仍必须把 SQL 失败返回给调用方。
        assertTrue(AssetsMapAPI.reapply())
        SettingAPI.set(Setting.SETTING_ASSET_MANAGER, "true")
        AssetsMapAPI.put(AssetsMapModel().apply { name = "旧账户"; mapName = "新账户" })
        val id = db.billInfoDao().insert(BillInfoModel(time = System.currentTimeMillis(), money = 2.0,
            accountNameFrom = "旧账户", rawAccountNameFrom = "旧账户"))
        assertFalse(AssetsMapAPI.reapply())
        assertEquals("旧账户", BillAPI.get(id)!!.accountNameFrom)
        sql.execSQL("DROP TRIGGER reject_reapply")
        assertTrue(AssetsMapAPI.reapply())
    }

    @Test fun sortingTwoRowsLeavesOtherPagesIntactAndRollsBackMissingTarget() = runBlocking {
        val first = CategoryRuleModel().apply { sort = 40 }
        val second = CategoryRuleModel().apply { sort = 90 }
        val third = CategoryRuleModel().apply { sort = 500 }
        for (row in listOf(first, second, third)) row.id = CategoryRuleAPI.put(row)
        first.sort = 90
        second.sort = 40
        assertTrue(CategoryRuleAPI.updateSort(listOf(first, second)))
        first.sort = 140
        assertFalse(CategoryRuleAPI.updateSort(listOf(first, CategoryRuleModel().apply { id = Long.MAX_VALUE })))
        assertEquals(listOf(40, 90, 500), CategoryRuleAPI.list().map { it.sort })
        assertEquals(listOf(second.id, first.id, third.id), CategoryRuleAPI.list().map { it.id })
    }
}
