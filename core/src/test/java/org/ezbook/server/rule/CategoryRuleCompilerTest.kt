package org.ezbook.server.rule

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.ezbook.server.agent.hostJs
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.engine.RuleGenerator
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class CategoryRuleCompilerTest : CoreTestBase() {
    @Test fun enabledRulesUseSortThenNewestAndDisabledNeverExecutes() = runBlocking {
        for ((s, code) in listOf(2 to "older", 1 to "first", 2 to "newer", 0 to "disabled")) {
            db.categoryRuleDao().insert(CategoryRuleModel().apply { js = code; sort = s; enabled = s != 0 })
        }
        val script = RuleGenerator.category()
        val ordered = listOf("first", "newer", "older").map { "try {\n$it\n} catch (e) {}" }
        assertTrue(script.contains(ordered.joinToString("\n")))
        assertFalse(script.contains("disabled"))
        assertEquals(4, db.categoryRuleDao().loadAll().size)
    }

    @Test fun allStringsAndForgedJsAreDataAndRoundTrip() = runBlocking {
        val payload = """'"};}globalThis.injection=1;//""" + "\\\n\r\t\u2028\u2029"
        val condition = CategoryRuleCompiler.text("shopName", false, payload, "test") + ("js" to "throw 1")
        val spec = CategoryRuleSpec(listOf(condition), payload, payload, "a", payload)
        val (script, element) = spec.build()
        assertFalse(script.contains("throw 1"))
        assertFalse(script.any { it in "\r\n\t\u2028\u2029" })
        val result = hostJs.evaluate("JSON.stringify((function(shopName){$script})(data))", payload)
        assertEquals(payload, JsonParser.parseString(result).asJsonObject["category"].asString)
        assertEquals(script, CategoryRuleSpec.parse(element).build().first)
        assertEquals(payload, CategoryRuleSpec.parse(element).remark)
    }

    @Test fun slashRegexCannotCloseAnExpression() = runBlocking {
        val pattern = "a/b[0-9]+\\s\""
        val spec = CategoryRuleSpec(listOf(CategoryRuleCompiler.text("shopItem", true, pattern, "a/b")))
        val code = spec.build().first
        assertTrue(code.contains("new RegExp"))
        assertEquals("其他", hostJs.evaluate("(function(shopItem){$code})(data).category", "a/b99 \""))
    }

    @Test fun coversAllEditableConditionsAndLegacyDirection() {
        val spec = CategoryRuleSpec(listOf(
            CategoryRuleCompiler.money(1f, 5f, "range"), CategoryRuleCompiler.time("22:00", "04:00", "night"),
            CategoryRuleCompiler.billType(true, "income") - "billType",
            CategoryRuleCompiler.text("shopName", true, "A|B", "merchant"),
        )).toggleConnector(1)
        val built = spec.build()
        val parsed = CategoryRuleSpec.parse(built.second)
        assertFalse(parsed.isAnd(1))
        assertTrue(parsed.isAnd(2))
        assertEquals(built, parsed.build())
    }

    @Test fun rejectsBroadInvalidAndNestedExpressions() {
        for (pattern in listOf("", " ", ".*", ".+", "^.*$", "^.*", "^.+$", "[", "(a+)+$", "(a|aa)+$",
            "(?:.*)*", "[\\s\\S]+", "a{10000}", "a".repeat(200))) {
            assertTrue(pattern, runCatching { CategoryRuleCompiler.safeRegex(pattern) }.isFailure)
        }
        assertTrue(runCatching { CategoryRuleCompiler.text("t);break;//", false, "a", "") }.isFailure)
    }
}
