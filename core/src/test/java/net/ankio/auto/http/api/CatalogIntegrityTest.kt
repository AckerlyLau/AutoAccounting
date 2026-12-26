package net.ankio.auto.http.api

import kotlinx.coroutines.runBlocking
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.AssetsMapModel
import org.ezbook.server.db.model.AssetsModel
import org.ezbook.server.db.model.CategoryMapModel
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.db.model.SettingModel
import org.ezbook.server.log.ServerLog
import org.ezbook.server.runtime.CoreRuntime
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class CatalogIntegrityTest : CoreTestBase() {
    private fun cloud(key: String) = RuleModel().apply {
        creator = "system"
        name = "name_$key"
        systemRuleName = key
        app = "notice"
        type = "NOTICE"
        js = "var $key = {};"
    }

    private suspend fun pack(version: String, rules: List<RuleModel>, names: List<String>) {
        RuleManageAPI.applyRulePack(rules, "common$version", "category$version", names, version)
    }

    @Test fun packOwnsOnlyNewUnchangedMappingsAndRetiresRecentStaleRules() = runBlocking<Unit> {
        suspend fun map(name: String, target: String = name) = CategoryMapAPI.put(CategoryMapModel().also {
            it.name = name
            it.mapName = target
        })
        val manual = map("manual")
        val ai = map("ai", "custom")
        val userRule = cloud("first").apply { creator = "user" }
        val custom = RuleManageAPI.add(userRule)
        val names = listOf("manual", "ai", "stale", "edited", "renewed")
        pack("1", listOf(cloud("first"), cloud("removed")), names)
        val first = RuleManageAPI.system("name_first")!!
        RuleManageAPI.update(first.apply { enabled = false })
        val userEdit = map("edited", "new")
        val original = db.categoryMapDao().query("renewed")!!
        CategoryMapAPI.remove(original.id)
        val renewed = map("renewed")
        assertNotEquals(original.id, renewed)
        pack("2", listOf(cloud("first").apply { autoRecord = true; name = "renamed" }), listOf("fresh"))
        val second = RuleManageAPI.system("renamed")!!
        assertEquals(first.id, second.id)
        assertFalse(second.enabled)
        assertTrue(second.autoRecord)
        assertNull(RuleManageAPI.system("name_removed"))
        assertEquals(custom, RuleManageAPI.list("", "", "user", 1, 10).single().id)
        assertEquals("2", SettingAPI.get(Setting.RULE_VERSION, ""))
        assertEquals("common2", SettingAPI.get(Setting.JS_COMMON, ""))
        assertEquals("category2", SettingAPI.get(Setting.JS_CATEGORY, ""))
        val mappings = db.categoryMapDao().loadWithoutLimit().associateBy { it.name }
        assertEquals(setOf("manual", "ai", "edited", "renewed", "fresh"), mappings.keys)
        assertEquals(listOf(manual, ai, userEdit, renewed), listOf("manual","ai","edited","renewed").map { mappings[it]?.id })
        assertEquals("new", mappings["edited"]?.mapName)
        assertEquals("custom", mappings["ai"]?.mapName)
        pack("3", listOf(cloud("newId").apply { name = "renamed" }), listOf("fresh"))
        val renamed = RuleManageAPI.system("renamed")!!
        assertEquals("newId", renamed.systemRuleName)
        assertEquals(first.id, renamed.id)
        assertFalse(renamed.enabled)
    }

    @Test fun emptyMalformedAndPartiallyFailedPacksAreAtomic() = runBlocking<Unit> {
        pack("1", listOf(cloud("old")), listOf("legacy"))
        val before = SettingAPI.list().associate { it.key to it.value }
        val id = db.categoryMapDao().query("legacy")!!.id
        for (names in listOf(emptyList(), listOf(""), listOf("invalid "), listOf("new", "new"))) {
            assertTrue(runCatching { pack("2", listOf(cloud("new")), names) }.isFailure)
        }
        val malformed = listOf(emptyList(), listOf(cloud("bad key")), listOf(cloud("a"), cloud("a")),
            listOf(cloud("b").apply { js = "" }))
        malformed.forEach {
            assertTrue(runCatching { pack("2", it, listOf("new")) }.isFailure)
        }
        db.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER reject_new_version BEFORE UPDATE ON SettingModel
            WHEN NEW.`key`='${Setting.RULE_VERSION}' BEGIN SELECT RAISE(ABORT,'synthetic-body'); END
        """)
        val error = runCatching { pack("2", listOf(cloud("new")), listOf("new")) }.exceptionOrNull()
        assertNotNull(error)
        assertFalse(error!!.stackTraceToString().contains("synthetic-body"))
        assertEquals(before, SettingAPI.list().associate { it.key to it.value })
        assertEquals(id, db.categoryMapDao().loadWithoutLimit().single().id)
        assertEquals("old", db.ruleDao().loadAllSystem().single().systemRuleName)
    }

    @Test fun swapTiesAndSortBoundsKeepOtherGroupsAndPageOrder() = runBlocking<Unit> {
        val rules = db.categoryRuleDao()
        val first = rules.insert(CategoryRuleModel())
        val second = rules.insert(CategoryRuleModel())
        assertEquals(listOf(first, second), rules.loadAll().map { it.id })
        val old = List(20) { rules.insertExact(CategoryRuleModel().apply { sort = 10 }) }.reversed()
        val last = rules.insertExact(CategoryRuleModel().apply { sort = 1000 })
        assertTrue(CategoryRuleAPI.swapOrder(old[8], old[9]))
        val expected = old.toMutableList().also { java.util.Collections.swap(it, 8, 9) }
        assertEquals(listOf(first, second) + expected + last, rules.loadAll().map { it.id })
        assertEquals(1000, rules.loadAll().last().sort)
        assertFalse(rules.swapOrder(first, -10L))
        // 并列项头部已有空位，只需将第 2 条提前，后续相邻页不可被全部重写。
        val ties = List(15) { rules.insertExact(CategoryRuleModel().apply { sort = 2000 }) }.reversed()
        val before = rules.loadAll().associate { it.id to it.sort }
        assertTrue(rules.swapOrder(ties[0], ties[1]))
        val after = rules.loadAll()
        assertEquals(listOf(ties[1], ties[0]) + ties.drop(2), after.takeLast(15).map { it.id })
        assertEquals(1, after.count { before[it.id] != it.sort })
        val normal = List(3) { AssetsAPI.save(AssetsModel().apply { name = "a$it" }) }.reversed()
        val credit = AssetsAPI.save(AssetsModel().apply { type = AssetsType.CREDIT })
        assertTrue(AssetsAPI.swapOrder(normal[1], normal[2]))
        assertFalse(AssetsAPI.swapOrder(normal[0], credit))
        assertEquals(0, AssetsAPI.getById(credit)?.sort)
        assertEquals(listOf(normal[0], normal[2], normal[1]), AssetsAPI.list().filter { it.type == AssetsType.NORMAL }.map { it.id })
        val a = db.assetsMapDao().insert(AssetsMapModel().apply { name = "a"; sort = Int.MAX_VALUE })
        val b = db.assetsMapDao().insert(AssetsMapModel().apply { name = "b"; sort = Int.MAX_VALUE })
        assertTrue(AssetsMapAPI.swapOrder(a, b))
        assertEquals(listOf(a, b), db.assetsMapDao().list().map { it.id })
    }

    @Test fun deviceKeyNeverReachesRoomAndDebugChangesAreVisibleImmediately() = runBlocking<Unit> {
        CoreRuntime.setApiKeyProvider { "device" }
        assertEquals("device", SettingUtils.apiKey("ignored"))
        CoreRuntime.setBoundApiKeyProvider { provider, uri -> if (provider == "test" && uri == "expected") "bound" else "" }
        assertEquals("bound", SettingUtils.boundApiKey("test", "expected"))
        assertEquals("", SettingUtils.boundApiKey("test", "moved"))
        val key = Setting.API_KEY
        SettingAPI.set(key, "fixture")
        assertFalse(SettingAPI.setBatch(mapOf(key to "fixture", "good" to "rejected")))
        assertNull(db.settingDao().query("good"))
        val item = SettingModel().apply { this.key = key; value = "fixture" }
        assertTrue(runCatching { db.settingDao().insert(item) }.isFailure)
        assertTrue(runCatching { db.settingDao().insertAll(listOf(item)) }.isFailure)
        assertNull(db.settingDao().query(key))
        SettingAPI.set(Setting.DEBUG_MODE, "on")
        assertTrue(ServerLog.isDebugMode())
        assertTrue(SettingAPI.setBatch(mapOf(Setting.DEBUG_MODE to "0")))
        assertFalse(ServerLog.isDebugMode())
        SettingUtils.setBoolean(Setting.DEBUG_MODE, true)
        assertTrue(ServerLog.isDebugMode())
        SettingUtils.setBoolean(Setting.DEBUG_MODE, false)
    }

    @Test fun noPublicWriteCanClaimCloudRowsOrChangeLedgerBinding() = runBlocking<Unit> {
        for (key in listOf(Setting.MANAGED_CATEGORIES, "yimu_active_binding")) {
            db.settingDao().set(key, "managed")
            SettingAPI.set(key, "unexpected")
            assertTrue(runCatching { SettingUtils.setBoolean(key, true) }.isFailure)
            assertTrue(runCatching { SettingUtils.setInt(key, 123) }.isFailure)
            assertFalse(SettingAPI.setBatch(mapOf(key to "unexpected")))
            assertEquals("managed", db.settingDao().query(key)?.value)
            SettingAPI.clearLocalSecrets()
            assertEquals("managed", db.settingDao().query(key)?.value)
        }
    }

    @Test fun systemRuleIdentityIncludesDirectionAndKeepsLegacyUnguardedRows() = runBlocking<Unit> {
        suspend fun remember(kind: String): Long {
            val condition = if (kind == "") "" else """{"type":"type","billType":"$kind"},"""
            return CategoryRuleAPI.put(CategoryRuleModel().apply {
                creator = "system"
                element = """[$condition{"type":"shopName","content":"书店"},{"type":"shopItem","content":"图书"},{}]"""
            })
        }
        val ids = listOf("", "Income", "Expend").map { remember(it) }
        assertTrue(ids.all { it > 0 })
        assertEquals(3, ids.distinct().size)
        assertEquals(ids, listOf("", "Income", "Expend").map { remember(it) })
    }

    @Test fun editsAfterReorderingPreservePriorityAndCannotBringDeletedRowsBack() = runBlocking<Unit> {
        val rule = CategoryRuleModel()
        rule.id = CategoryRuleAPI.put(rule)
        val other = CategoryRuleAPI.put(CategoryRuleModel())
        assertTrue(CategoryRuleAPI.swapOrder(rule.id, other))
        rule.enabled = false
        assertEquals(rule.id, CategoryRuleAPI.put(rule, keepOrder = true))
        assertEquals(listOf(other, rule.id), db.categoryRuleDao().loadAll().map { it.id })
        CategoryRuleAPI.remove(rule.id)
        assertEquals(0L, CategoryRuleAPI.put(rule, keepOrder = true))

        val mapping = AssetsMapModel().apply { name = "first" }
        mapping.id = AssetsMapAPI.put(mapping)
        val another = AssetsMapAPI.put(AssetsMapModel().apply { name = "second" })
        assertTrue(AssetsMapAPI.swapOrder(mapping.id, another))
        mapping.mapName = "renamed"
        assertEquals(mapping.id, AssetsMapAPI.put(mapping, keepOrder = true))
        assertEquals(listOf(another, mapping.id), db.assetsMapDao().list().map { it.id })
        AssetsMapAPI.remove(mapping.id)
        assertEquals(0L, AssetsMapAPI.put(mapping, keepOrder = true))

        val asset = AssetsModel().apply { name = "a" }
        asset.id = AssetsAPI.save(asset)
        val second = AssetsAPI.save(AssetsModel().apply { sort = 42 })
        assertTrue(AssetsAPI.swapOrder(asset.id, second))
        asset.name = "updated"
        assertEquals(asset.id, AssetsAPI.save(asset, keepOrder = true))
        assertEquals(42, AssetsAPI.getById(asset.id)?.sort)
        db.assetsDao().delete(asset.id)
        assertEquals(0L, AssetsAPI.save(asset, keepOrder = true))
    }
}
