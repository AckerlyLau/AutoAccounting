package net.ankio.auto.http.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.ezbook.server.constant.DataType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.engine.RuleGenerator
import org.ezbook.server.testing.CoreTestBase
import org.ezbook.server.testing.checkRuleScript
import org.junit.Assert.*
import org.junit.Test

class RulePackPreflightTest : CoreTestBase() {
    private val common = "var shared = 1; // common"
    private val category = "var category = {get: function() { return {}; }}; // category"
    private val invalid = "const syntheticPrivateMarker = ;"

    private fun item(key: String) = RuleModel().apply {
        app = "example.fixture"
        creator = "system"
        type = DataType.NOTICE.name
        systemRuleName = key
        name = "test_$key"
        js = "var $key = {get: function() { return {money: shared}; }}; // item"
    }

    private suspend fun install(
        version: String, items: List<RuleModel> = listOf(item("nextRule")),
        commonJs: String = common, categoryJs: String = category,
    ) = RuleManageAPI.applyRulePack(items, commonJs, categoryJs, listOf("group_$version"), version)

    @Test fun invalidCommonCategoryOrIndividualScriptCannotAdvanceAnyPartOfPack() = runBlocking<Unit> {
        install("previous", listOf(item("previousRule")))
        val settings = SettingAPI.list().associate { it.key to it.value }
        val rule = db.ruleDao().loadAllSystem().single()
        val mapping = db.categoryMapDao().loadWithoutLimit().single()
        suspend fun reject(attempt: suspend () -> Unit) {
            val failure = runCatching { attempt() }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertFalse(failure!!.stackTraceToString().contains("syntheticPrivateMarker"))
            assertEquals(settings, SettingAPI.list().associate { it.key to it.value })
            assertEquals("previous", db.settingDao().query(Setting.RULE_VERSION)?.value)
            assertEquals(mapping.id, db.categoryMapDao().loadWithoutLimit().single().id)
            assertEquals(rule.id, db.ruleDao().loadAllSystem().single().id)
            assertEquals(rule.js, db.ruleDao().loadAllSystem().single().js)
        }
        reject { install("new", commonJs = invalid) }
        reject { install("new", categoryJs = invalid) }
        // 嵌入模板后恰好闭合前一代码块，单独的分类文件仍然非法。
        reject { install("new", categoryJs = "} {") }
        for (state in listOf(true, false)) {
            reject { install("new", listOf(item("good"), item("broken").apply { enabled = state; js = invalid })) }
        }
        // 合法单文件声明仍可能与生产模板、其他同组规则冲突。
        reject { install("new", listOf(item("badWindow").apply { js += "\nlet window = 0;" })) }
        reject { install("new", listOf("first", "second").map { item(it).apply { js += "\nconst collision = 2;" } }) }
        RuleManageAPI.setRuleCompilerForTest { error("syntheticPrivateMarker") }
        reject { install("new") }
        RuleManageAPI.setRuleCompilerForTest { throw UnsatisfiedLinkError("syntheticPrivateMarker") }
        reject { install("new") }
    }

    @Test fun checksActualRuntimeBundlesWithoutExecutingOrMixingScopes() = runBlocking<Unit> {
        val checked = mutableListOf<String>()
        RuleManageAPI.setRuleCompilerForTest {
            checkRuleScript(it)
            checked += it
        }
        db.categoryRuleDao().insert(CategoryRuleModel().apply { js = "return null; // custom" })
        val items = listOf("aRule", "otherApp", "ocrRule", "offRule").map {
            item(it).apply { js += "\nconst scoped = true; // end" }
        } + item("bRule")
        items[1].app = "different"
        items[2].type = DataType.OCR.name
        items[3].enabled = false
        val throwing = "throw new Error('never execute');\n$common"
        install("valid", items, commonJs = throwing)
        assertEquals("valid", db.settingDao().query(Setting.RULE_VERSION)?.value)
        assertTrue(throwing in checked)
        assertTrue(RuleGenerator.category() in checked)
        items.forEach {
            val scope = if (it.enabled) RuleGenerator.RuleScope.Enabled else RuleGenerator.RuleScope.Disabled
            assertTrue(RuleGenerator.data(it.app, DataType.valueOf(it.type), "system", scope) in checked)
            assertTrue(RuleGenerator.buildRuleJs(throwing, listOf(it)) in checked)
        }
    }

    @Test fun concurrentChangeDuringCompilationPreventsStaleInstall() = runBlocking<Unit> {
        install("previous")
        val rule = db.ruleDao().loadAllSystem().single()
        var changed = false
        RuleManageAPI.setRuleCompilerForTest {
            checkRuleScript(it)
            if (!changed) {
                check(!db.inTransaction())
                rule.enabled = false
                val updated = runBlocking { withTimeout(3_000) { db.ruleDao().update(rule) } }
                check(updated == 1)
                changed = true
            }
        }
        assertTrue(runCatching { install("new") }.exceptionOrNull() is IllegalStateException)
        assertTrue(changed)
        assertFalse(db.ruleDao().loadAllSystem().single().enabled)
        assertEquals("previous", db.settingDao().query(Setting.RULE_VERSION)?.value)
    }

    @Test fun cancelledCompilerAbortsBeforeWritesAndPropagatesCancellation() = runBlocking<Unit> {
        RuleManageAPI.setRuleCompilerForTest { throw CancellationException() }
        assertTrue(runCatching { install("cancelled") }.exceptionOrNull() is CancellationException)
        assertNull(db.settingDao().query(Setting.RULE_VERSION))
        assertTrue(db.categoryMapDao().loadWithoutLimit().isEmpty())
        assertTrue(db.ruleDao().loadAllSystem().isEmpty())
    }
}
