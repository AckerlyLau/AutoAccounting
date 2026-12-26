package org.ezbook.server.agent

import androidx.room.withTransaction
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.rule.CategoryRuleCompiler
import org.ezbook.server.rule.CategoryRuleSpec

/** 未知键（包括 js、element、jsPre）一律拒绝，不从模型反序列化任何数据库实体。 */
class RuleChangeValidator(
    private val db: AppDatabase = Db.get(),
    internal val evaluator: DryRunEvaluator = DryRunEvaluator(),
) {
    suspend fun propose(summary: String, operations: List<JsonObject>): RuleChangePlan {
        if (summary.isBlank() || summary.length > 300) invalid("summary")
        if (operations.size !in 1..20) invalid("operations")
        val snapshot = db.withTransaction { db.ruleState() }
        val (rows, catalog) = snapshot
        val changes = validate(rows, catalog, operations.mapIndexed { i, o -> i + 1 to o })
        val result = evaluator.compare(db, snapshot, changes)
        return RuleChangePlan(summary, changes.mapIndexed { i, change ->
            PlannedChange(change.index, change.type, change.before?.description(), change.after?.description(),
                change.type.isDelete || change.after?.enabled == false, result.impacts[i])
        }, result.corrections, changes)
    }

    /** 重新解析已预览的输入，拒绝丢失、被外部修改或重定向到另一行的操作。 */
    internal suspend fun revalidate(
        rows: List<RuleRow>, catalog: Catalog, approved: List<Mutation>,
    ): List<Mutation> {
        val current = validate(rows, catalog, approved.map { it.index to JsonParser.parseString(it.input).asJsonObject })
        if (current != approved) invalid("stale")
        return current
    }

    private suspend fun validate(
        rows: List<RuleRow>, catalog: Catalog, operations: List<Pair<Int, JsonObject>>,
    ): List<Mutation> {
        val changes = operations.map { (index, input) ->
            val type = ChangeType.entries.firstOrNull { it.name == input.string("type") } ?: invalid("type")
            val id = input.integer("id")
            val table = rows.filter { it.table == type.table }
            val old = if (id != null) table.singleOrNull { it.id == id } ?: invalid("id") else null
            fun build(before: RuleRow?, after: RuleRow?) = Mutation(index, type, input.toString(), before, after)
            fun existing() = old ?: invalid("id")
            when (type) {
                ChangeType.CREATE_CATEGORY_RULE, ChangeType.UPDATE_CATEGORY_RULE -> {
                    input.fields("type", "id", "sort", "enabled", "book", "category", "billType", "conditions", "remark")
                    if ((type == ChangeType.CREATE_CATEGORY_RULE) != (id == null)) invalid("id")
                    val spec = rule(input, old, catalog)
                    val (js, element) = compile(spec)
                    if (old == null && table.any { it.js == js }) invalid("duplicate")
                    build(old, RuleRow(type.table, id ?: -index.toLong(), sort = sort(input) ?: old?.sort ?: 0,
                        enabled = input.flag("enabled") ?: old?.enabled ?: true, creator = old?.creator ?: "user",
                        js = js, element = element))
                }
                ChangeType.REORDER_CATEGORY_RULE, ChangeType.TOGGLE_CATEGORY_RULE -> {
                    val toggle = type == ChangeType.TOGGLE_CATEGORY_RULE
                    input.fields("type", "id", if (toggle) "enabled" else "sort")
                    val row = existing()
                    val changed = if (toggle) row.copy(enabled = input.flag("enabled") ?: invalid("enabled"))
                        else row.copy(sort = sort(input) ?: invalid("sort"))
                    if (!changed.enabled) {
                        build(row, changed)
                    } else {
                        // 旧编辑器可能未转义目标，甚至存有和 element 不一致的脚本。重新启用时只用结构化条件。
                        // 与新建、编辑共用每个 OR 分支的目录和方向检查，不能只验证已有的类型条件。
                        val spec = rule(input, row, catalog)
                        val (js, element) = compile(spec)
                        val consistent = row.js == js || (spec.remark.isEmpty() && row.js == compile(spec, false).first)
                        // 仅排序时允许没有显式方向的旧规则，但不借机重写其脚本。试跑还要检查新胜出的方向。
                        if (!toggle && !consistent) {
                            val original = CategoryRuleSpec.parse(row.element)
                            if (row.js != compile(original).first && row.js != compile(original, false).first)
                                invalid("rule_requires_update")
                        } else if (row.enabled && !consistent) invalid("rule_requires_update")
                        build(row, if (!toggle || consistent) changed else changed.copy(js = js, element = element))
                    }
                }
                ChangeType.UPSERT_ASSET_MAP, ChangeType.UPSERT_CATEGORY_MAP -> {
                    val asset = type.table == RuleTable.ASSET
                    if (asset) input.fields("type", "id", "name", "mapName", "regex", "sort")
                    else input.fields("type", "id", "name", "mapName", "book", "billType")
                    val name = input.string("name") ?: old?.name ?: invalid("name")
                    val target = input.string("mapName") ?: invalid("mapName")
                    if (name.isBlank() || name.length > 200 || target.isBlank()) invalid("name")
                    val same = table.filter { it.name == name }
                    if (same.size > 1 || (old != null && same.any { it.key != old.key })) invalid("duplicate")
                    val previous = old ?: same.singleOrNull()
                    val regex = input.flag("regex") ?: previous?.regex ?: false
                    if (regex) checkPattern(name)
                    if (asset) requireKnown("mapName", target, catalog.assets)
                    else {
                        val book = input.string("book")?.also { requireKnown("book", it, catalog.books.keys) }
                        requireKnown("mapName", target, catalog.paths(book, direction(input)))
                    }
                    build(previous, RuleRow(type.table, previous?.id ?: -index.toLong(), name, target, regex,
                        sort(input) ?: previous?.sort ?: 0))
                }
                else -> {
                    input.fields("type", "id")
                    build(existing(), null)
                }
            }
        }
        // 每条变更都必须可单独勾选、单独复验，重叠目标请模型合并后再提议。
        val added = changes.mapNotNull { it.after }.filter { it.table == RuleTable.RULE && it.id < 0 }
        if (added.distinctBy { it.js }.size != added.size) invalid("duplicate")
        if (changes.distinctBy { it.key }.size != changes.size ||
            changes.mapNotNull { it.after }.filter { it.table != RuleTable.RULE }
                .groupBy { it.table to it.name }.any { it.value.size > 1 }) invalid("duplicate")
        evaluator.check(changes.mapNotNull { it.after }.filter { it.table == RuleTable.RULE })
        return changes
    }

    private fun sort(input: JsonObject): Int? = input.integer("sort")?.let {
        if (it !in 0..Int.MAX_VALUE.toLong()) invalid("sort")
        it.toInt()
    }

    private fun direction(input: JsonObject) = input.string("billType")?.also {
        if (it !in listOf("Income", "Expend")) invalid("billType")
    }

    private fun rule(input: JsonObject, old: RuleRow?, catalog: Catalog): CategoryRuleSpec {
        val previous = old?.let { CategoryRuleSpec.parse(it.element) }
        val storedBook = input.string("book") ?: previous?.book ?: invalid("book")
        // 旧手动规则的默认账本是动态引用。目录按当前有效账本校验，脚本保留原引用。
        val book = if (!input.has("book") && storedBook == CategoryRuleSpec.DEFAULT_BOOK)
            catalog.effectiveBook(storedBook) else storedBook
        val category = input.string("category") ?: previous?.category ?: invalid("category")
        val remark = input.string("remark") ?: previous?.remark.orEmpty()
        if (remark.length > 300) invalid("remark")
        requireKnown("book", book, catalog.books.keys)
        val raw = input.get("conditions")
        val conditions = when {
            raw == null -> previous?.conditions ?: invalid("conditions")
            raw.isJsonArray -> raw.asJsonArray.map {
                if (!it.isJsonObject) invalid("conditions")
                condition(it.asJsonObject)
            }
            else -> invalid("conditions")
        }
        // 上限统计编译后的全部节点。每个 OR 分支可能多出一条方向条件，二次编辑沿用同一限制。
        val maxConditions = 32
        if (conditions.size !in 1..maxConditions) invalid("conditions")
        val spec = CategoryRuleSpec(conditions, storedBook, category, catalog.books.getValue(book), remark)
        val explicit = direction(input)
        val types = catalog.categories.getValue(book).filterValues { category in it }.keys
        requireKnown("category", category, catalog.paths(book, explicit))
        // JS 的 && 比 || 优先。每个 OR 分支都要单独满足目标分类的收支限制。
        val guarded = mutableListOf<Map<String, Any>>()
        val starts = conditions.indices.filter { it == 0 || !spec.isAnd(it) } + conditions.size
        starts.zipWithNext().forEach { (start, end) ->
            val group = conditions.subList(start, end)
            val guards = group.filter { it["type"] == "type" }.map { normalize(it)["billType"].toString() }.distinct()
            if (guards.size > 1 || (explicit != null && guards.any { it != explicit })) invalid("billType")
            val guard = guards.singleOrNull() ?: explicit ?: types.singleOrNull()
            if (guard != null) requireKnown("category", category, catalog.paths(book, guard))
            guarded += group
            if (guards.isEmpty() && guard != null) guarded += CategoryRuleCompiler.billType(guard == "Income", guard)
        }
        if (guarded.size > maxConditions) invalid("conditions")
        return spec.copy(conditions = guarded)
    }

    private fun compile(spec: CategoryRuleSpec, includeRemark: Boolean = true) =
        try { CategoryRuleCompiler.compile(spec, includeRemark) } catch (_: Exception) { invalid("conditions") }

    private fun normalize(c: Map<String, Any>) = try {
        CategoryRuleCompiler.normalize(c)
    } catch (_: Exception) { invalid("conditions") }

    private fun checkPattern(s: String) {
        try { CategoryRuleCompiler.safeRegex(s) } catch (_: Exception) { invalid("regex") }
    }

    private fun condition(c: JsonObject): Map<String, Any> {
        val type = c.string("type") ?: invalid("conditions")
        val connector = c.string("connector") ?: "AND"
        if (connector !in setOf("AND", "OR")) invalid("connector")
        fun fields(vararg keys: String) = c.fields("type", "connector", *keys)
        fun amount(key: String): Float = c[key]?.let {
            if (!it.isJsonPrimitive || !it.asJsonPrimitive.isNumber) invalid(key)
            val value = it.asFloat
            if (!value.isFinite() || value == 0f && it.asBigDecimal.signum() != 0) invalid(key)
            value
        } ?: 0f
        val result = when (type) {
            "shopName", "shopItem" -> {
                fields("content", "regex")
                val value = c.string("content")?.takeIf { it.isNotBlank() && it.length <= 200 } ?: invalid("content")
                val regex = c.flag("regex") ?: false
                if (regex) checkPattern(value)
                val name = if (type == "shopName") "商家" else "商品"
                CategoryRuleCompiler.text(type, regex, value, name + (if (regex) "正则" else "包含") + "【$value】")
            }
            "moneyRange" -> {
                fields("minAmount", "maxAmount")
                val min = amount("minAmount")
                val max = amount("maxAmount")
                val label = when {
                    min == max -> "= $min"
                    min == 0f -> "< $max"
                    max == 0f -> "> $min"
                    else -> "$min < ¥ < $max"
                }
                runCatching { CategoryRuleCompiler.money(min, max, "¥ $label") }.getOrElse { invalid("moneyRange") }
            }
            "timeRange" -> {
                fields("minTime", "maxTime")
                val min = c.string("minTime") ?: invalid("minTime")
                val max = c.string("maxTime") ?: invalid("maxTime")
                runCatching { CategoryRuleCompiler.time(min, max, "$min–$max") }.getOrElse { invalid("timeRange") }
            }
            "type", "billType" -> {
                fields("billType")
                val value = direction(c) ?: invalid("billType")
                CategoryRuleCompiler.billType(value == "Income", value)
            }
            else -> invalid("conditions")
        }
        return if (connector == "OR") result + ("jsPre" to " || ") else result
    }
}

/** 只反馈当前目录中距离最近的几个合法值，不回显模型提供的错误值。 */
internal fun requireKnown(field: String, value: String, legal: Collection<String>) {
    if (value.isNotBlank() && value in legal) return
    val needle = value.take(128)
    fun distance(other: String): Int {
        val d = IntArray(needle.length + 1) { it }
        other.take(128).forEachIndexed { i, c ->
            var diag = d[0]
            d[0] = i + 1
            for (j in needle.indices) {
                val prev = d[j + 1]
                d[j + 1] = minOf(prev + 1, d[j] + 1, diag + if (needle[j] == c) 0 else 1)
                diag = prev
            }
        }
        return d.last()
    }
    throw RuleValidationError(field, legal.sortedBy(::distance).take(6))
}
