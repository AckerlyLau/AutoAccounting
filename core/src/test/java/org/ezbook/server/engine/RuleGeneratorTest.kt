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
        assertTrue(code.startsWith(common + script))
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
}
