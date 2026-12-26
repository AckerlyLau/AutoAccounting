package org.ezbook.server.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.ezbook.server.analysis.resolveBookByNameOrDefault
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.AssetsMapModel
import org.ezbook.server.db.model.AssetsModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.db.model.CategoryMapModel
import org.ezbook.server.db.model.CategoryModel
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.engine.RuleGenerator
import org.ezbook.server.ledger.yimu.FakeYiMuMcpServer
import org.ezbook.server.ledger.yimu.seedBinding
import org.ezbook.server.ledger.yimu.YiMuMcpClient
import org.ezbook.server.rule.CategoryRuleCompiler
import org.ezbook.server.rule.CategoryRuleSpec
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

internal fun createRule(name: String = "咖啡", category: String = "餐饮 - 饮品") = obj(
    "type" to "CREATE_CATEGORY_RULE", "book" to "日常", "category" to category, "billType" to "Expend",
    "conditions" to listOf(obj("type" to "shopName", "content" to name)),
)

internal fun mapOp(name: String = "原分类") = obj(
    "type" to "UPSERT_CATEGORY_MAP", "name" to name, "mapName" to "餐饮",
)

internal fun assetOp(name: String = "尾号", regex: Boolean = false) = obj(
    "type" to "UPSERT_ASSET_MAP", "name" to name, "mapName" to "现金", "regex" to regex,
)

internal suspend fun org.ezbook.server.db.AppDatabase.seedDirectory() {
    bookNameDao().insertOrReplace(BookNameModel().apply { name = "日常"; remoteId = "A" })
    bookNameDao().insertOrReplace(BookNameModel().apply { name = "家庭"; remoteId = "B" })
    assetsDao().insert(AssetsModel().apply { name = "现金" })
    for ((key, label) in listOf("1" to "餐饮", "2" to "饮品", "3" to "工资", "4" to "旅行")) {
        categoryDao().insert(CategoryModel().apply {
            name = label
            type = if (key == "3") BillType.Income else BillType.Expend
            remoteId = key
            remoteBookId = if (key == "4") "B" else "A"
            remoteParentId = if (key == "2") "1" else "-1"
        })
    }
}

class RuleChangeExecutorTest : CoreTestBase() {
    private val time = System.currentTimeMillis() - 10000
    private lateinit var validator: RuleChangeValidator
    private lateinit var executor: RuleChangeExecutor

    @Before fun seed() = runBlocking {
        db.seedDirectory()
        validator = RuleChangeValidator(db, DryRunEvaluator(hostJs))
        executor = RuleChangeExecutor(db, validator)
    }

    private suspend fun seedBill(
        merchant: String = "咖啡店", direction: BillType = BillType.Expend, at: Long = time,
    ) = db.billInfoDao().insert(BillInfoModel(money = 10.0, type = direction, time = at, bookName = "日常",
        shopName = merchant, cateName = "原分类", rawAccountNameFrom = "尾号", accountNameFrom = "卡"))

    private suspend fun validated(vararg ops: JsonObject) = validator.propose("批量调整", ops.toList())

    @Test fun strictFieldsAndDirectoryPreventGeneratedCodeAndGuessedNames() = runBlocking {
        val errors = listOf(
            createRule().apply { addProperty("js", "return null;") },
            createRule().apply { getAsJsonArray("conditions")[0].asJsonObject.addProperty("jsPre", "||") },
            createRule().apply { addProperty("book", "家庭") },
            createRule(category = "工资"), createRule(category = "旅行"), createRule(category = "饮品"),
            createRule().apply { addProperty("billType", "Income") },
            assetOp().apply { addProperty("mapName", "虚构") },
            mapOp().apply { addProperty("mapName", "虚构") },
            assetOp("^.*$", true), assetOp("(a+)+$", true),
            createRule("(").apply { getAsJsonArray("conditions")[0].asJsonObject.addProperty("regex", true) },
        )
        errors.forEach { assertTrue(runCatching { validated(it) }.exceptionOrNull() is RuleValidationError) }
        assertTrue(db.ruleRows().isEmpty())
        assertTrue(executor.history().isEmpty())
    }

    @Test fun syntaxEngineFailureBeforePreviewIsSanitized() = runBlocking {
        val op = createRule("\\p{Lower}[" + "a]").apply {
            getAsJsonArray("conditions")[0].asJsonObject.addProperty("regex", true)
        }
        val failing = RuleChangeValidator(db, DryRunEvaluator(RuleScriptEngine { code, _ ->
            check(code.contains("new RegExp"))
            throw IllegalStateException("script details")
        }))
        assertEquals("syntax", (runCatching { failing.propose("试跑", listOf(op)) }.exceptionOrNull() as RuleValidationError).field)
        assertTrue(db.ruleRows().isEmpty())
    }

    @Test fun dryRunCountsWinnersDeduplicatesAndLimitsExamples() = runBlocking {
        repeat(5) { seedBill() }
        seedBill(direction = BillType.Income)
        seedBill(at = time - 35 * DAY)
        val id = seedBill()
        db.externalBillDao().insert(mirror())
        db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = id, remoteBillId = "R", action = "add_bill", writeLogId = "L"))
        // 支出已由首条规则接管，剩余命中映射的仅有收入。
        val plan = validated(createRule(), mapOp().apply { addProperty("mapName", "工资") }, assetOp())
        val impact = plan.changes[0].impact
        assertEquals(6, impact.hits)
        assertEquals(6, impact.categoryChanges)
        assertEquals(3, impact.samples.size)
        assertEquals("原分类", plan.corrections.single().previous)
        assertEquals(1, plan.changes[1].impact.hits)
        assertEquals(7, plan.changes[2].impact.changed)
        assertTrue(db.ruleRows().isEmpty())
        val saved = executor.apply(plan, setOf(3))
        assertTrue(saved.corrections.isEmpty())
        assertEquals(RuleTable.ASSET, db.ruleRows().single().table)
        assertTrue(db.mcpWriteAuditDao().list().size == 1)
    }

    @Test fun beforeAndAfterCoverAllNineOperationsAndRollbackPreservesIds() = runBlocking {
        seedBill()
        val spec = CategoryRuleSpec(listOf(CategoryRuleCompiler.text("shopName", false, "咖啡", "咖啡"),
            CategoryRuleCompiler.billType(false, "支出")), "日常", "餐饮")
        for (i in 1..4) db.categoryRuleDao().insert(CategoryRuleModel().apply {
            id = i.toLong()
            js = spec.build().first
            element = spec.build().second
            sort = i
            creator = "system"
        })
        for (i in 1..2) {
            db.assetsMapDao().insert(AssetsMapModel().apply { name = "卡$i"; sort = i; regex = true })
            db.categoryMapDao().insert(CategoryMapModel().apply { name = "类$i"; mapName = "餐饮" })
        }
        val initial = db.ruleRows()
        val plan = validated(
            createRule(),
            createRule("商品").apply { addProperty("type", "UPDATE_CATEGORY_RULE"); addProperty("id", 1) },
            obj("type" to "TOGGLE_CATEGORY_RULE", "id" to 2, "enabled" to false),
            obj("type" to "DELETE_CATEGORY_RULE", "id" to 3),
            obj("type" to "REORDER_CATEGORY_RULE", "id" to 4, "sort" to 9),
            mapOp("类1").apply { addProperty("mapName", "餐饮 - 饮品") },
            obj("type" to "DELETE_CATEGORY_MAP", "id" to 2),
            assetOp("卡1", false),
            obj("type" to "DELETE_ASSET_MAP", "id" to 2),
        )
        val applied = executor.apply(plan, (1..9).toSet())
        val audit = executor.history().single()
        assertEquals(applied.auditId, audit.id)
        assertEquals(9, JsonParser.parseString(audit.operationsJson).asJsonArray.size())
        assertNotEquals(initial, db.ruleRows())
        assertFalse(RuleGenerator.category().contains("raw-js"))
        assertFalse(db.categoryRuleDao().loadAll().first { it.id == 2L }.enabled)
        assertEquals(9, db.categoryRuleDao().loadAll().first { it.id == 4L }.sort)
        executor.rollback(audit.id)
        executor.rollback(audit.id)
        assertEquals(initial, db.ruleRows())
        assertTrue(executor.history().single().undone)
    }

    @Test fun enablingLegacyRulesRecompilesTheStructuredDestinationAndRollbackRestoresOriginalScript() = runBlocking {
        seedBill()
        val spec = CategoryRuleSpec(listOf(CategoryRuleCompiler.text("shopName", true, "咖啡", "咖啡")), "日常", "餐饮")
        val old = spec.copy(category = "工资").build().first
        val id = db.categoryRuleDao().insert(CategoryRuleModel().apply {
            element = spec.build().second
            js = old
            enabled = false
        })
        val plan = validated(obj("type" to "TOGGLE_CATEGORY_RULE", "id" to id, "enabled" to true))
        assertEquals("日常 / 餐饮", plan.changes.single().impact.samples.single().after)
        val applied = executor.apply(plan, setOf(1))
        val expected = spec.upsert(null, CategoryRuleCompiler.billType(false, "支出"))
        assertEquals(expected.build().first, db.categoryRuleDao().loadEnabled().single().js)
        executor.rollback(applied.auditId)
        assertTrue(db.categoryRuleDao().loadEnabled().isEmpty())
        assertEquals(old, db.categoryRuleDao().loadAll().single().js)
    }

    @Test fun enablingLegacyRuleGuardsEachOrBranchAndRestoresOriginalOnRollback() = runBlocking {
        seedBill()
        seedBill(direction = BillType.Income)
        for (mixed in listOf(false, true)) {
            val coffee = CategoryRuleCompiler.text("shopName", false, "咖啡", "咖啡")
            val conditions = if (!mixed) listOf(coffee) else listOf(
                CategoryRuleCompiler.text("shopName", false, "茶", "茶"),
                CategoryRuleCompiler.billType(false, "支出"), coffee + ("jsPre" to " || "))
            val (old, element) = CategoryRuleSpec(conditions, "日常", "餐饮").build()
            val id = db.categoryRuleDao().insert(CategoryRuleModel().apply {
                this.element = element
                js = old
                enabled = false
            })
            val plan = validated(obj("type" to "TOGGLE_CATEGORY_RULE", "id" to id, "enabled" to true))
            assertEquals(1, plan.changes.single().impact.hits)
            val saved = executor.apply(plan, setOf(1))
            val row = db.categoryRuleDao().loadEnabled().single()
            val spec = CategoryRuleSpec.parse(row.element)
            assertEquals(if (mixed) 2 else 1, spec.conditions.count { it["billType"] == "Expend" })
            val code = """(function(type,shopName){${row.js} return null;})(data,"咖啡店")"""
            assertEquals("true", hostJs.evaluate("String($code === null)", "Income"))
            assertEquals("餐饮", hostJs.evaluate("$code.category", "Expend"))
            executor.rollback(saved.auditId)
            val initial = db.categoryRuleDao().loadAll().single()
            assertEquals(element, initial.element)
            assertEquals(old, initial.js)
            assertFalse(initial.enabled)
            db.categoryRuleDao().clear()
        }
    }

    @Test fun globalMappingCannotSendMatchedIncomeToAnExpenseOnlyCategory() = runBlocking {
        seedBill(direction = BillType.Income)
        val failure = runCatching { validated(mapOp()) }.exceptionOrNull() as RuleValidationError
        assertEquals("mapName", failure.field)
        assertEquals(listOf("工资"), failure.candidates)
        assertTrue(db.categoryMapDao().loadWithoutLimit().isEmpty())
        val plan = validated(mapOp().apply { addProperty("mapName", "工资") })
        assertEquals("日常 / 工资", plan.changes.single().impact.samples.single().after)
    }

    private suspend fun legacyIncomeBook(label: String) {
        db.settingDao().set(Setting.DEFAULT_BOOK_NAME, "日常")
        seedBill(direction = BillType.Income)
        val (script, fields) = CategoryRuleSpec(listOf(
            CategoryRuleCompiler.text("shopName", false, "咖啡", "商家包含咖啡"),
            CategoryRuleCompiler.billType(true, "收入"),
        ), label, "红包", "-1").build()
        db.categoryRuleDao().insert(CategoryRuleModel().apply { js = script; element = fields })
    }

    private suspend fun reimbursementBook(name: String): BookNameModel {
        val book = BookNameModel().apply { this.name = name; remoteId = "C" }
        book.id = db.bookNameDao().insertOrReplace(book)
        db.categoryDao().insert(CategoryModel().apply {
            this.name = "报销"; type = BillType.Income; remoteBookId = "C"; remoteId = "5"; remoteParentId = "-1"
        })
        return book
    }

    private fun reimbursementMap() = mapOp("红包").apply { addProperty("mapName", "报销") }

    @Test fun defaultPointerChecksActualIncomeCategoryAndSuggestsValidTargets() = runBlocking {
        legacyIncomeBook(CategoryRuleSpec.DEFAULT_BOOK)
        reimbursementBook("差旅")
        for (operation in listOf(mapOp("红包"), reimbursementMap())) {
            val error = runCatching { validated(operation) }.exceptionOrNull() as RuleValidationError
            assertEquals("mapName", error.field)
            assertEquals(listOf("工资"), error.candidates)
        }
        val valid = validated(mapOp("红包").apply { addProperty("mapName", "工资") })
        assertEquals("日常 / 工资", valid.changes.single().impact.samples.single().after)
        assertTrue(executor.history().isEmpty())
    }

    @Test fun realBookNamedDefaultTakesPrecedenceAndMissingDefaultUsesDaoOrder() = runBlocking {
        val pointer = CategoryRuleSpec.DEFAULT_BOOK
        legacyIncomeBook(pointer)
        val real = reimbursementBook(pointer)
        val plan = validated(reimbursementMap())
        assertEquals("$pointer / 报销", plan.changes.single().impact.samples.single().after)
        val result = executor.apply(plan, setOf(1))
        executor.rollback(result.auditId)
        real.name = "新账本"
        db.bookNameDao().update(real)
        db.settingDao().set(Setting.DEFAULT_BOOK_NAME, "不存在")
        assertEquals(real.name, resolveBookByNameOrDefault(pointer).name)
        assertEquals("新账本 / 报销", validated(reimbursementMap()).changes.single().impact.samples.single().after)
    }

    private suspend fun checkBookChangeBeforeApply(rename: Boolean) {
        legacyIncomeBook(if (rename) "差旅" else CategoryRuleSpec.DEFAULT_BOOK)
        val book = reimbursementBook("差旅")
        if (!rename) db.settingDao().set(Setting.DEFAULT_BOOK_NAME, book.name)
        val plan = validated(assetOp(), reimbursementMap())
        assertEquals("差旅 / 报销", plan.changes.last().impact.samples.single().after)
        val prior = db.ruleRows()
        if (rename) db.bookNameDao().update(book.apply { name = "出差" })
        else db.settingDao().set(Setting.DEFAULT_BOOK_NAME, "日常")
        val error = runCatching { executor.apply(plan, setOf(1, 2)) }.exceptionOrNull() as RuleValidationError
        assertEquals("mapName", error.field)
        assertEquals(listOf("工资"), error.candidates)
        assertEquals(prior, db.ruleRows())
        assertTrue(executor.history().isEmpty())
    }

    @Test fun renamedRuleBookFallsBackBeforeApplyingMappings() = runBlocking {
        checkBookChangeBeforeApply(rename = true)
    }

    @Test fun changedDefaultBookIsRecheckedInsideApplyTransaction() = runBlocking {
        checkBookChangeBeforeApply(rename = false)
    }

    @Test fun assetDryRunHonorsCounterpartySideAndPureCardNumberFallback() = runBlocking {
        db.assetsDao().insert(AssetsModel().apply { name = "储蓄卡 8899" })
        for (type in listOf(BillType.IncomeLending, BillType.IncomeRepayment, BillType.Expend)) {
            db.billInfoDao().insert(BillInfoModel(type = type, time = time, bookName = "日常",
                rawAccountNameFrom = "尾号8899"))
        }
        db.billInfoDao().insert(BillInfoModel(type = BillType.ExpendRepayment, time = time, bookName = "日常",
            rawAccountNameTo = "尾号8899"))
        val change = validated(assetOp("尾号8899")).changes.single().impact
        assertEquals(1, change.hits)
        assertEquals("储蓄卡 8899", change.samples.single().before)
        assertEquals("现金", change.samples.single().after)
        assertTrue(db.assetsMapDao().list().isEmpty())
        assertTrue(executor.history().isEmpty())
    }

    private suspend fun storedAccountPattern(pattern: String): Long {
        db.assetsDao().insert(AssetsModel().apply { name = "储蓄卡 7766" })
        repeat(7) {
            db.billInfoDao().insert(BillInfoModel(type = BillType.Expend, time = time - it, bookName = "日常",
                rawAccountNameFrom = "Visa尾号7766", accountNameFrom = "现金"))
        }
        return db.assetsMapDao().insert(AssetsMapModel().apply { name = pattern; mapName = "现金"; regex = true })
    }

    @Test fun deletingStoredCaseInsensitiveMappingShowsAllHitsAndRestoresOriginalRegex() = runBlocking {
        val id = storedAccountPattern("(?i)^visa")
        val before = db.ruleRows()
        val plan = validated(obj("type" to "DELETE_ASSET_MAP", "id" to id))
        val impact = plan.changes.single().impact
        assertEquals(7, impact.hits)
        assertEquals(7, impact.changed)
        assertEquals(3, impact.samples.size)
        assertTrue(impact.samples.all { it.before == "现金" && it.after == "储蓄卡 7766" })
        assertEquals(before, db.ruleRows())
        val saved = executor.apply(plan, setOf(1))
        assertTrue(saved.corrections.isEmpty())
        assertTrue(db.ruleRows().isEmpty())
        executor.rollback(saved.auditId)
        assertEquals(before, db.ruleRows())
    }

    @Test fun storedLookaheadBeatsLaterRegexButAllowsExactOverride() = runBlocking {
        storedAccountPattern("^Visa(?=尾号)")
        val later = assetOp("尾号[0-9]{4}$", true).apply {
            addProperty("sort", 10)
            addProperty("mapName", "储蓄卡 7766")
        }
        val exact = assetOp("Visa尾号7766").apply { addProperty("mapName", "储蓄卡 7766") }
        val plan = validated(later, exact)
        assertEquals(0, plan.changes.first().impact.hits)
        assertEquals(7, plan.changes.last().impact.changed)
        assertTrue(plan.changes.last().impact.samples.all { it.before == "现金" })
        val applied = executor.apply(plan, setOf(2))
        val deletion = validated(obj("type" to "DELETE_ASSET_MAP",
            "id" to db.assetsMapDao().query("Visa尾号7766")!!.id))
        assertEquals(7, deletion.changes.single().impact.changed)
        assertTrue(deletion.changes.single().impact.samples.all { it.after == "现金" })
        executor.rollback(applied.auditId)
    }

    @Test fun existingManualSyntaxDoesNotRelaxAssistantRegexChecks() = runBlocking {
        val id = storedAccountPattern("(?i)^visa")
        for (pattern in listOf(".*", "(a+)+$", "(", "(?=支付)")) {
            val op = assetOp(pattern, true).apply { addProperty("id", id) }
            val error = runCatching { validated(op) }.exceptionOrNull() as RuleValidationError
            assertEquals("regex", error.field)
        }
        assertTrue(executor.history().isEmpty())
        val literal = assetOp("(?i)^visa").apply { addProperty("id", id) }
        assertEquals(7, validated(literal).changes.single().impact.changed)
    }

    private suspend fun fallbackCatalog() {
        for (label in listOf("红包", "其他", "其它")) {
            db.categoryDao().insert(CategoryModel().apply {
                name = label; type = BillType.Income; remoteBookId = "A"
                remoteId = "income-$label"; remoteParentId = "-1"
            })
        }
    }

    private fun incomeRule(category: String) = createRule(category = category).apply {
        addProperty("billType", "Income")
    }

    private fun incomeMapping(name: String) = mapOp(name).apply { addProperty("mapName", "工资") }

    @Test fun genericRuleDoesNotHideAnInvalidMappingInEitherOrderOrAfterUnchecking() = runBlocking {
        fallbackCatalog()
        db.externalBillDao().insert(mirror().copy(type = "income", category = "红包"))
        val wrong = mapOp("红包")
        for (target in listOf("其他", "其它")) {
            val rule = incomeRule(target)
            for (ops in listOf(arrayOf(wrong, rule), arrayOf(rule, wrong))) {
                val error = runCatching { validated(*ops) }.exceptionOrNull() as RuleValidationError
                assertEquals("mapName", error.field)
                assertTrue("工资" in error.candidates)
            }
        }
        val saved = executor.apply(validated(incomeRule("其他")), setOf(1))
        val prior = db.ruleRows()
        val plan = validated(wrong, incomeRule("工资"), assetOp())
        val error = runCatching { executor.apply(plan, setOf(1, 3)) }.exceptionOrNull() as RuleValidationError
        assertEquals("mapName", error.field)
        assertEquals(prior, db.ruleRows())
        assertEquals(saved.auditId, executor.history().single().id)
        executor.rollback(saved.auditId)
    }

    @Test fun fallbackRulePreservesRecognizedIncomeForBothPreviewAndHistory() = runBlocking {
        fallbackCatalog()
        db.externalBillDao().insert(mirror().copy(type = "income", category = "红包"))
        val saved = executor.apply(validated(incomeRule("其他")), setOf(1))
        assertTrue(saved.corrections.isEmpty())
        val noop = validated(incomeMapping("其他"))
        assertEquals(0, noop.changes.single().impact.hits)
        assertTrue(noop.corrections.isEmpty())
        val update = obj("type" to "UPDATE_CATEGORY_RULE", "id" to db.categoryRuleDao().loadEnabled().single().id,
            "category" to "其它")
        val plan = validated(update, incomeMapping("红包"))
        assertEquals(0, plan.changes.first().impact.changed)
        val impact = plan.changes.last().impact
        assertEquals(1, impact.hits)
        assertEquals("日常 / 红包", impact.samples.single().before)
        assertEquals("日常 / 工资", impact.samples.single().after)
        assertEquals("工资", plan.corrections.single().category)
        val applied = executor.apply(plan, setOf(1, 2))
        assertEquals("工资", applied.corrections.single().category)
        assertTrue(db.mcpWriteAuditDao().list().isEmpty())
        executor.rollback(applied.auditId)
        executor.rollback(saved.auditId)
    }

    @Test fun noMatchDoesNotInventOtherAsTheSourceOfAnUncategorizedHistoricalBill() = runBlocking {
        fallbackCatalog()
        db.externalBillDao().insert(mirror().copy(type = "income", category = ""))
        val plan = validated(incomeMapping("其他"))
        assertEquals(0, plan.changes.single().impact.hits)
        assertTrue(plan.corrections.isEmpty())
        val saved = executor.apply(plan, setOf(1))
        assertTrue(saved.corrections.isEmpty())
        assertTrue(db.mcpWriteAuditDao().list().isEmpty())
        executor.rollback(saved.auditId)
    }

    @Test fun mergeTrimsRuleOutputAndNormalizesOtherBeforeExactLookup() = runBlocking {
        fallbackCatalog()
        db.externalBillDao().insert(mirror().copy(type = "income", category = ""))
        val plan = validated(incomeRule("其它"), incomeMapping("其他"))
        assertEquals("日常 / 其他", plan.changes.last().impact.samples.single().before)
        assertEquals("工资", plan.corrections.single().category)
        val spec = CategoryRuleSpec(listOf(CategoryRuleCompiler.billType(true, "收入")), "日常", " 红包 ")
        val (jsText, elements) = spec.build()
        db.categoryRuleDao().insert(CategoryRuleModel().apply { js = jsText; element = elements })
        val error = runCatching { validated(mapOp("红包")) }.exceptionOrNull() as RuleValidationError
        assertEquals("mapName", error.field)
        assertEquals("日常 / 红包", validated(incomeMapping("红包")).changes.single().impact.samples.single().before)
    }

    private suspend fun competingIncomeRules(): Long {
        db.categoryDao().insert(CategoryModel().apply {
            name = "红包"; type = BillType.Income; remoteBookId = "A"; remoteId = "gift"; remoteParentId = "-1"
        })
        seedBill(direction = BillType.Income)
        val conditions = listOf(CategoryRuleCompiler.text("shopName", false, "咖啡", "商家包含咖啡"),
            CategoryRuleCompiler.billType(true, "收入"))
        suspend fun insertRule(category: String, priority: Int): Long {
            val spec = CategoryRuleSpec(conditions, "日常", category, "A")
            return db.categoryRuleDao().insert(CategoryRuleModel().apply {
                js = spec.build().first
                element = spec.build().second
                sort = priority
            })
        }
        insertRule("红包", 2)
        return insertRule("工资", 1)
    }

    @Test fun newlyMatchedLegacyMappingCanResolveUniqueChildWithoutRewritingItsPath() = runBlocking {
        seedBill()
        db.categoryMapDao().insert(CategoryMapModel().apply { name = "餐饮"; mapName = "饮品" })
        val prior = db.ruleRows()
        val plan = validated(createRule(category = "餐饮"))
        assertEquals("日常 / 餐饮 - 饮品", plan.changes.single().impact.samples.single().after)
        val applied = executor.apply(plan, setOf(1))
        assertEquals("饮品", db.categoryMapDao().query("餐饮")!!.mapName)
        executor.rollback(applied.auditId)
        assertEquals(prior, db.ruleRows())
    }

    @Test fun unselectedMapRepairDoesNotExposeAnUnsafeExistingMapping() = runBlocking {
        val disable = obj("type" to "TOGGLE_CATEGORY_RULE", "id" to competingIncomeRules(), "enabled" to false)
        db.categoryMapDao().insert(CategoryMapModel().apply { name = "红包"; mapName = "餐饮" })
        val prior = db.ruleRows()
        val repair = mapOp("红包").apply { addProperty("mapName", "工资") }
        val plan = validated(disable, repair)
        val error = runCatching { executor.apply(plan, setOf(1)) }.exceptionOrNull()
        assertEquals("mapName", (error as RuleValidationError).field)
        assertTrue(executor.history().isEmpty())
        assertEquals(prior, db.ruleRows())
    }

    @Test fun finalMappingCheckCoversBothOperationOrdersAndDisplacedRules() = runBlocking {
        val id = competingIncomeRules()
        val prior = db.ruleRows()
        val wrong = mapOp("红包")
        for (op in listOf(
            obj("type" to "TOGGLE_CATEGORY_RULE", "id" to id, "enabled" to false),
            obj("type" to "DELETE_CATEGORY_RULE", "id" to id),
            obj("type" to "REORDER_CATEGORY_RULE", "id" to id, "sort" to 3),
        )) {
            for (ops in listOf(arrayOf(wrong, op), arrayOf(op, wrong))) {
                val error = runCatching { validated(*ops) }.exceptionOrNull() as RuleValidationError
                assertEquals("mapName", error.field)
                assertTrue("工资" in error.candidates)
                assertFalse("餐饮" in error.candidates)
            }
        }
        assertEquals(prior, db.ruleRows())
        assertTrue(executor.history().isEmpty())
    }

    @Test fun applyingSubsetRechecksAllWinnersAndNeverCommitsAnExposedMapping() = runBlocking {
        val id = competingIncomeRules()
        val prior = db.ruleRows()
        val protect = createRule("咖啡店", "工资").apply { addProperty("billType", "Income") }
        val disable = obj("type" to "TOGGLE_CATEGORY_RULE", "id" to id, "enabled" to false)
        val plan = validated(mapOp("红包"), protect, disable, assetOp())
        val error = runCatching { executor.apply(plan, setOf(1, 3, 4)) }.exceptionOrNull()
        assertEquals("mapName", (error as RuleValidationError).field)
        assertEquals(prior, db.ruleRows())
        assertTrue(executor.history().isEmpty())
        val applied = executor.apply(plan, setOf(1, 2, 3))
        assertEquals("餐饮", db.categoryMapDao().query("红包")!!.mapName)
        executor.rollback(applied.auditId)
        assertEquals(prior, db.ruleRows())
    }

    @Test fun guardPlacedLastIsEvaluatedAgainstTheAtomicFinalState() = runBlocking {
        val id = competingIncomeRules()
        val disable = obj("type" to "TOGGLE_CATEGORY_RULE", "id" to id, "enabled" to false)
        val protect = createRule("咖啡店", "工资").apply { addProperty("billType", "Income") }
        val plan = validated(mapOp("红包"), disable, protect)
        val applied = executor.apply(plan, setOf(1, 2, 3))
        assertTrue(applied.corrections.isEmpty())
        executor.rollback(applied.auditId)
        assertTrue(db.categoryMapDao().loadWithoutLimit().isEmpty())
    }

    @Test fun priorityChangeCannotActivateAnUnguardedLegacyBranch() = runBlocking {
        val (old, data) = CategoryRuleSpec(listOf(CategoryRuleCompiler.text("shopName", false, "咖啡", "咖啡")),
            "日常", "餐饮").build()
        val id = db.categoryRuleDao().insert(CategoryRuleModel().apply { js = old; element = data; sort = 9 })
        val reorder = obj("type" to "REORDER_CATEGORY_RULE", "id" to id, "sort" to 0)
        // 没有方向冲突时可以原样排序，不能在排序中重写条件。
        val sorted = executor.apply(validated(reorder), setOf(1))
        assertEquals(0, db.categoryRuleDao().loadEnabled().single().sort)
        assertEquals(old, db.categoryRuleDao().loadEnabled().single().js)
        executor.rollback(sorted.auditId)
        assertEquals(9, db.categoryRuleDao().loadEnabled().single().sort)
        assertTrue(executor.history().single().undone)
        executor.apply(validated(obj("type" to "UPDATE_CATEGORY_RULE", "id" to id)), setOf(1))
        val checked = db.categoryRuleDao().loadEnabled().single()
        executor.apply(validated(reorder), setOf(1))
        val moved = db.categoryRuleDao().loadEnabled().single()
        assertEquals(0, moved.sort)
        assertEquals(checked.js, moved.js)
        assertEquals(checked.element, moved.element)
    }

    @Test fun promotingAnUnguardedRuleThatNowWinsOnIncomeStillRequiresAnUpdate() = runBlocking {
        seedBill(direction = BillType.Income)
        val income = createRule(category = "工资").apply {
            addProperty("billType", "Income")
            addProperty("sort", 1)
        }
        executor.apply(validated(income), setOf(1))
        val (old, data) = CategoryRuleSpec(listOf(CategoryRuleCompiler.text("shopName", false, "咖啡", "咖啡")),
            "日常", "餐饮").build()
        val id = db.categoryRuleDao().insert(CategoryRuleModel().apply { js = old; element = data; sort = 9 })
        val error = runCatching {
            validated(obj("type" to "REORDER_CATEGORY_RULE", "id" to id, "sort" to 0))
        }.exceptionOrNull()
        assertEquals("rule_requires_update", (error as RuleValidationError).field)
        assertEquals(9, db.categoryRuleDao().loadEnabled().last().sort)
    }

    @Test fun trialUsesTheActualLegacyScriptResultBeforeDisabling() = runBlocking {
        seedBill()
        val spec = CategoryRuleSpec(listOf(CategoryRuleCompiler.text("shopName", false, "咖啡", "咖啡")), "日常", "餐饮")
        val id = db.categoryRuleDao().insert(CategoryRuleModel().apply {
            element = spec.build().second
            js = spec.copy(category = "餐饮 - 饮品").build().first
        })
        val reorder = obj("type" to "REORDER_CATEGORY_RULE", "id" to id, "sort" to 1)
        val error = runCatching { validated(reorder) }.exceptionOrNull()
        assertEquals("rule_requires_update", (error as RuleValidationError).field)
        val plan = validated(obj("type" to "TOGGLE_CATEGORY_RULE", "id" to id, "enabled" to false))
        val sample = plan.changes.single().impact.samples.single()
        assertEquals("日常 / 餐饮 - 饮品", sample.before)
        assertEquals("日常 / 原分类", sample.after)
    }

    @Test fun insertedDirectionGuardsRemainEditableAndAreNotDuplicated() = runBlocking {
        val op = createRule().apply {
            add("conditions", json.toJsonTree((1..16).map { i ->
                obj("type" to "shopName", "content" to "门店$i", "connector" to "OR")
            }))
        }
        executor.apply(validated(op), setOf(1))
        val saved = db.categoryRuleDao().loadAll().single()
        val update = obj("type" to "UPDATE_CATEGORY_RULE", "id" to saved.id, "remark" to "新备注")
        executor.apply(validated(update), setOf(1))
        val edited = CategoryRuleSpec.parse(db.categoryRuleDao().loadAll().single().element)
        assertEquals(32, edited.conditions.size)
        assertEquals("新备注", edited.remark)
        assertEquals(16, edited.conditions.count { it["billType"] == "Expend" })
    }

    @Test fun sameRuleCannotBeCreatedTwiceOrReplayed() = runBlocking {
        assertTrue(runCatching { validated(createRule(), createRule()) }.isFailure)
        val plan = validated(createRule())
        executor.apply(plan, setOf(1))
        assertTrue(runCatching { executor.apply(plan, setOf(1)) }.isFailure)
        assertEquals(1, db.ruleRows().size)
        assertTrue(executor.details(executor.history().single()).single().contains("饮品"))
    }

    @Test fun triggerFailureRollsBackEntireBatchAndAudit() = runBlocking {
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER deny BEFORE INSERT ON rule_change_audit BEGIN SELECT RAISE(ABORT,'deny'); END"
        )
        val plan = validated(mapOp(), assetOp())
        assertTrue(runCatching { executor.apply(plan, setOf(1, 2)) }.isFailure)
        assertTrue(db.ruleRows().isEmpty())
        assertTrue(executor.history().isEmpty())
    }

    @Test fun applicationRechecksCatalogAndVersionAndRollbackNeverClobbersLaterEdits() = runBlocking {
        val plan = validated(mapOp(), assetOp())
        db.assetsDao().clear()
        assertTrue(runCatching { executor.apply(plan, setOf(1, 2)) }.isFailure)
        assertTrue(db.ruleRows().isEmpty())
        val saved = executor.apply(plan, setOf(1))
        val delete = validated(obj("type" to "DELETE_CATEGORY_MAP", "id" to db.categoryMapDao().loadWithoutLimit().single().id))
        val changed = db.categoryMapDao().loadWithoutLimit().single().apply { mapName = "别的" }
        db.categoryMapDao().update(changed)
        assertTrue(runCatching { executor.apply(delete, setOf(1)) }.isFailure)
        assertTrue(runCatching { executor.rollback(saved.auditId) }.isFailure)
        assertEquals("别的", db.ruleRows().single().mapName)
        assertFalse(executor.history().single().undone)
    }

    private fun mirror(at: Long = time, key: String = "R") = ExternalBillModel(
        source = "yimu_mcp", remoteId = key, type = "expense", remark = "咖啡", time = at,
        bookName = "日常", category = "原分类", money = 10.0,
    )

    @Test fun correctionsSkipChangedEvidenceEvenIfBothMirrorAndRemoteHaveRefreshed() = runBlocking {
        FakeYiMuMcpServer().use { fake ->
            fake.config().seedBinding()
            val id = db.externalBillDao().insert(mirror())
            val op = createRule().apply {
                getAsJsonArray("conditions").add(obj("type" to "moneyRange", "minAmount" to 10, "maxAmount" to 10))
            }
            val applied = executor.apply(validated(op), setOf(1))
            assertEquals(1, applied.corrections.size)
            for (changed in listOf(mirror().copy(money = 905.0), mirror().copy(remark = "出租车"))) {
                fake.respond = { name, _ -> if (name == "query_bills") {
                    """{"bills":[{"bill_id":"R","type":"expense","book":"日常","time":$time,"category":"原分类","amount":${changed.money},"remark":"${changed.remark}"}]}"""
                } else null }
                for (base in listOf(mirror(), changed)) {
                    db.externalBillDao().update(base.copy(id = id))
                    assertEquals(0, executor.correctHistory(applied, fake.config()).updated)
                }
            }
            assertEquals(List(4) { "query_bills" }, fake.calls.map { it.first })
            assertTrue(db.mcpWriteAuditDao().list().isEmpty())
        }
    }

    @Test fun correctionsSkipChangedRecognitionContext() = runBlocking {
        FakeYiMuMcpServer().use { fake ->
            fake.config().seedBinding()
            val localId = seedBill()
            db.mcpWriteAuditDao().insert(McpWriteAuditModel(summary = fake.config().bindingLabel() + "|", localBillId = localId, remoteBillId = "R",
                action = "add_bill", writeLogId = "L"))
            db.externalBillDao().insert(mirror().copy(remark = ""))
            val applied = executor.apply(validated(createRule()), setOf(1))
            assertEquals(1, applied.corrections.size)
            val local = requireNotNull(db.billInfoDao().queryId(localId))
            db.billInfoDao().update(local.copy(shopName = "出租车"))
            fake.respond = { name, _ -> if (name == "query_bills") {
                """{"bills":[{"bill_id":"R","type":"expense","book":"日常","time":$time,"category":"原分类","amount":10}]}"""
            } else null }
            assertEquals(0, executor.correctHistory(applied, fake.config()).updated)
            assertEquals(listOf("query_bills"), fake.calls.map { it.first })
            assertEquals(1, db.mcpWriteAuditDao().list().size)
        }
    }

    @Test fun correctionRequiresSeparateActionAndUsesExistingMcpAuditAndUndo() = runBlocking {
        FakeYiMuMcpServer().use { fake ->
            fake.config().seedBinding()
            db.externalBillDao().insert(mirror())
            db.externalBillDao().insert(mirror(time - 8 * DAY, "old"))
            val applied = executor.apply(validated(createRule()), setOf(1))
            assertEquals(1, applied.corrections.size)
            assertTrue(db.mcpWriteAuditDao().list().isEmpty())
            fake.respond = { name, _ -> if (name == "query_bills") {
                """{"bills":[{"bill_id":"R","type":"expense","book":"日常","time":$time,"category":"原分类","amount":10,"remark":"咖啡"}]}"""
            } else null }
            val config = fake.config()
            assertEquals(1, executor.correctHistory(applied, config).updated)
            assertEquals(listOf("query_bills", "update_bill"), fake.calls.map { it.first })
            assertEquals("饮品", fake.calls.last().second["sub_category"].asString)
            val log = db.mcpWriteAuditDao().list().single()
            assertEquals("餐饮", db.externalBillDao().find("yimu_mcp", "R")!!.category)
            YiMuMcpClient(config).undoWrite(log.writeLogId)
            assertEquals("原分类", db.externalBillDao().find("yimu_mcp", "R")!!.category)
        }
    }

    @Test fun fileAndMcpWithSameIdentityCountOnceInPreview() = runBlocking {
        db.externalBillDao().insert(mirror().copy(source = "yimu_file", money = 20.0))
        db.externalBillDao().insert(mirror())
        db.externalBillDao().insert(mirror(time, "other").copy(source = "yimu_file"))
        val samples = db.samples(30, time + 1)
        assertEquals(2, samples.size)
        assertEquals("yimu_mcp", samples.single { it.external?.remoteId == "R" }.external?.source)
        assertEquals(2, validated(createRule()).changes.single().impact.hits)
    }

    @Test fun toggleThenReorderDynamicDefaultWithoutPinningOrSkippingDirectionChecks() = runBlocking {
        db.settingDao().set(Setting.DEFAULT_BOOK_NAME, "日常")
        val spec = CategoryRuleSpec(listOf(CategoryRuleCompiler.text("shopName", false, "咖啡", "咖啡"),
            CategoryRuleCompiler.billType(false, "支出")), CategoryRuleSpec.DEFAULT_BOOK, "餐饮")
        val (code, elementJson) = spec.build()
        val id = db.categoryRuleDao().insert(CategoryRuleModel().apply {
            js = code; element = elementJson; enabled = false
        })
        val toggle = obj("type" to "TOGGLE_CATEGORY_RULE", "id" to id, "enabled" to true)
        val reorder = obj("type" to "REORDER_CATEGORY_RULE", "id" to id, "sort" to 91)
        val first = executor.apply(validated(toggle), setOf(1))
        val second = executor.apply(validated(reorder), setOf(1))
        val changed = db.categoryRuleDao().loadEnabled().single()
        assertEquals(91, changed.sort)
        assertEquals(code, changed.js)
        assertEquals(CategoryRuleSpec.DEFAULT_BOOK, CategoryRuleSpec.parse(changed.element).book)
        db.settingDao().set(Setting.DEFAULT_BOOK_NAME, "家庭")
        assertTrue(runCatching { validated(reorder) }.exceptionOrNull() is RuleValidationError)
        executor.rollback(second.auditId)
        executor.rollback(first.auditId)
        assertTrue(db.categoryRuleDao().loadEnabled().isEmpty())
    }

    @Test fun partialHistoryFailureRetainsOnlyUnfinishedTargetsForRetry() = runBlocking {
        FakeYiMuMcpServer().use { fake ->
            fake.config().seedBinding()
            for (i in 1..3) db.externalBillDao().insert(mirror(time - i, "R$i"))
            val applied = executor.apply(validated(createRule()), setOf(1))
            assertEquals(3, applied.corrections.size)
            var writes = 0
            fake.respond = { name, _ ->
                when {
                    name == "query_bills" -> obj("bills" to (1..3).map { i ->
                        obj("bill_id" to "R$i", "type" to "expense", "book" to "日常", "time" to time - i,
                            "category" to "原分类", "amount" to 10, "remark" to "咖啡")
                    }).toString()
                    name == "update_bill" && ++writes == 2 -> """{"success":false,"error":"rejected"}"""
                    else -> null
                }
            }
            val partial = executor.correctHistory(applied, fake.config())
            assertEquals(1, partial.updated)
            assertEquals(applied.corrections.drop(1), partial.remaining.corrections)
            assertEquals(applied.auditId, partial.remaining.auditId)
            val retry = executor.correctHistory(partial.remaining, fake.config())
            assertEquals(2, retry.updated)
            assertTrue(retry.remaining.corrections.isEmpty())
            assertEquals(3, db.mcpWriteAuditDao().list().size)
            assertEquals(4, writes)
        }
    }
}
