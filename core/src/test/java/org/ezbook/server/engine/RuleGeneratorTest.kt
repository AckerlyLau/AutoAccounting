package org.ezbook.server.engine

import kotlinx.coroutines.runBlocking
import org.ezbook.server.constant.DataType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class RuleGeneratorTest : CoreTestBase() {
    @Test fun originalInputAndOutputContractForCloudRules() = runBlocking<Unit> {
        val common = "var common = {};"
        db.settingDao().set(Setting.JS_COMMON, common)
        val script = "var rule_123 = {get: function(raw){return JSON.parse(raw);}};"
        db.ruleDao().insert(RuleModel().apply {
            app = "com.tencent.mm"
            type = "NOTICE"
            name = "微信支付"
            systemRuleName = "rule_123"
            js = script
            enabled = true
            creator = "system"
        })
        val code = RuleGenerator.data("com.tencent.mm", DataType.NOTICE, "system")
        assertTrue(code.startsWith(common + "\n" + script + "\n"))
        assertTrue(code.contains("""window.rules = [{"name":"微信支付","obj":rule_123}];"""))
        assertTrue(code.contains("window.data = data;"))
        assertTrue(code.contains("result = rule.obj.get(data);"))
        assertTrue(code.contains("result.ruleName = rule.name;"))
        assertTrue(code.contains("print(JSON.stringify(result));"))
        assertEquals("", RuleGenerator.data("com.tencent.mm", DataType.NOTICE, "user"))
        assertEquals("", RuleGenerator.data("com.tencent.mm", DataType.DATA, "system"))
    }

    @Test fun categoryReceivesOriginalCloudParametersAfterCustomRules() = runBlocking<Unit> {
        val cloud = "var category = {};"
        db.settingDao().set(Setting.JS_CATEGORY, cloud)
        val js = RuleGenerator.category()
        assertTrue(js.contains("var window = JSON.parse(data);"))
        assertTrue(js.indexOf("getCategory(") in 0 until js.indexOf(cloud))
        assertTrue(js.replace(" ", "").contains(
            "category.get(window.money,window.type,window.shopName,window.shopItem,window.time,window.ruleName)"
        ))
    }

    @Test fun cloudDataSurvivesTrailingCommentsAndCustomCategoryExceptions() = runBlocking<Unit> {
        db.settingDao().set(Setting.JS_COMMON, "var common = {}; // trailing")
        for (id in 1..2) db.ruleDao().insert(RuleModel().apply {
            app = "com.example"
            type = "NOTICE"
            name = "test"
            systemRuleName = "rule_$id"
            js = "var rule_$id = { get:function(){return {money:$id};} }; // comment"
            enabled = true
        })
        suspend fun execute(script: String): String = org.ezbook.server.agent.hostJs.evaluate(
            "var output=''; function print(s){output+=String(s)}\n" + script + "\noutput", "{}")
        assertTrue(execute(RuleGenerator.data("com.example", DataType.NOTICE)).contains("money"))
        db.settingDao().set(Setting.JS_CATEGORY, "var category={get:function(){return {category:'cloud'}}};")
        suspend fun addRule(priority: Int, body: String) {
            db.categoryRuleDao().insert(org.ezbook.server.db.model.CategoryRuleModel().apply {
                js = body
                sort = priority
                enabled = true
            })
        }
        addRule(0, "throw new Error(); // comment")
        assertTrue(execute(RuleGenerator.category()).contains("cloud"))
        db.settingDao().set(Setting.JS_CATEGORY, "var category={get:function(){}};")
        assertEquals("", execute(RuleGenerator.category()))
        addRule(1, "return {category:'local'}; // comment")
        assertTrue(execute(RuleGenerator.category()).contains("local"))
    }

    @Test fun printAcceptsQuickJsValuesWithoutCastingUndefinedOrObjectsToStrings() {
        // 使用实际库的值包装类，不加载 Android 的 JNI 运行时。
        fun value(name: String, vararg args: Any): com.shiqi.quickjs.JSValue {
            val ctor = Class.forName("com.shiqi.quickjs.$name").declaredConstructors.first { it.parameterCount == args.size + 2 }
            ctor.isAccessible = true
            return ctor.newInstance(0L, null, *args) as com.shiqi.quickjs.JSValue
        }
        assertEquals("undefined", printable(value("JSUndefined")))
        assertEquals("null", printable(value("JSNull")))
        assertEquals("18", printable(value("JSInt", 18)))
        assertEquals("ok", printable(value("JSString", "ok")))
        assertEquals("[object Object]", printable(value("JSObject", Any())))
    }

    @Test fun onlyIdentifiersAreInterpolatedAndRuleLookingNamesStayQuoted() = runBlocking<Unit> {
        for (identifier in listOf("R_custom", "wrong();", "let", "bad-name", "1rule", "ok_2")) {
            db.ruleDao().insert(RuleModel().apply {
                app = "example"
                type = "NOTICE"
                creator = "user"
                systemRuleName = identifier
                name = "rule_531"
                js = "/* $identifier */"
            })
        }
        val script = RuleGenerator.data("example", DataType.NOTICE)
        assertTrue(script.contains("""{"name":"rule_531","obj":R_custom}"""))
        assertTrue(script.indexOf("/* ok_2 */") < script.indexOf("/* R_custom */"))
        for (invalid in listOf("wrong();", "let", "bad-name", "1rule")) assertFalse(script.contains("/* $invalid */"))
    }

    @Test fun jsBudgetUsesElapsedTimeAndTheParentJob() {
        val job = kotlinx.coroutines.Job()
        val budget = JsBudget(job, 100)
        assertFalse(budget.interrupted(2_999_999_999))
        assertTrue(budget.interrupted(3_000_000_100))
        job.cancel()
        assertTrue(budget.interrupted(101))
    }
}
