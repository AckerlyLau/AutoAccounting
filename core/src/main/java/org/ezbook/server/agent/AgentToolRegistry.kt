package org.ezbook.server.agent

import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.db.model.baseAmountOrNull

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.rule.CategoryRuleCompiler
import org.ezbook.server.rule.CategoryRuleSpec
import java.text.SimpleDateFormat
import java.util.Locale

data class AgentToolResult(val content: String, val plan: RuleChangePlan? = null)

internal const val PROPOSE = "propose_rule_changes"
internal val toolLabels = linkedMapOf(
    "list_catalog" to "查询账本、分类、资产和标签",
    "search_category_rules" to "查询分类规则",
    "search_category_maps" to "查询分类映射",
    "search_asset_maps" to "查询资产映射",
    "search_recent_bills" to "查询近期账单样本",
    STATS to "正在查询一木财务统计…",
    BILLS to "正在检索一木账单明细…",
    RECONCILE to "正在对账并巡检账单…",
    PROPOSE to "试跑近 30 天账单",
)

class AgentToolRegistry(
    private val db: AppDatabase = Db.get(),
    private val validator: RuleChangeValidator = RuleChangeValidator(db),
    private val yimuConfig: () -> YiMuMcpConfig = { YiMuMcpConfig() },
) {
    suspend fun call(name: String, args: JsonObject): AgentToolResult = call(name, args, yimuConfig(), "")

    internal fun config() = yimuConfig()

    internal suspend fun call(
        name: String, args: JsonObject, config: YiMuMcpConfig, key: String,
    ): AgentToolResult {
        val privacy = AgentPrivacy(key, config.token)
        if (privacy.sensitive(args)) return AgentToolResult("""{"error":"invalid_arguments"}""")
        return try {
            if (name == STATS || name == BILLS || name == RECONCILE) {
                val ledger = AgentLedger(db, validator.evaluator, config, privacy)
                AgentToolResult(ledger.read(name, args))
            } else if (name == PROPOSE) {
                args.fields("summary", "operations")
                val operations = args["operations"]?.takeIf { it.isJsonArray }?.asJsonArray ?: invalid("operations")
                val plan = validator.propose(args.string("summary") ?: invalid("summary"),
                    operations.map { if (it.isJsonObject) it.asJsonObject else invalid("operations") })
                AgentToolResult("""{"preview":true,"applied":false}""", plan)
            } else AgentToolResult(read(name, args, privacy))
        } catch (e: RuleValidationError) {
            AgentToolResult(privacy.samples(obj("error" to "validation", "field" to e.field,
                "candidates" to e.candidates, "retry" to true)).toString())
        }
    }

    private suspend fun read(name: String, args: JsonObject, privacy: AgentPrivacy): String {
        val keyword = args.string("keyword").orEmpty()
        fun match(vararg values: String) = values.any { it.contains(keyword, true) }
        val list: List<Any> = when (name) {
            "list_catalog" -> {
                val catalog = db.catalog()
                buildList {
                    add(mapOf("books" to catalog.books.keys))
                    for ((book, paths) in catalog.categories) {
                        for ((direction, categories) in paths) {
                            categories.filter { match(it, book) }.chunked(30).forEach {
                                add(mapOf("book" to book, "billType" to direction, "categories" to it))
                            }
                        }
                    }
                    catalog.assets.filter { match(it) }.chunked(30).forEach { add(mapOf("assets" to it)) }
                    catalog.tags.filter { match(it) }.chunked(30).forEach { add(mapOf("tags" to it)) }
                }
            }
            "search_category_rules" -> {
                val enabledOnly = args.flag("enabledOnly") ?: false
                val category = args.string("category").orEmpty()
                db.categoryRuleDao().loadAll().mapNotNull { rule ->
                    val spec = CategoryRuleSpec.parse(rule.element)
                    if (enabledOnly && !rule.enabled || !spec.category.contains(category, true)) return@mapNotNull null
                    val conditions = spec.conditions.mapIndexedNotNull { i, condition ->
                        val fields = runCatching { CategoryRuleCompiler.normalize(condition) }.getOrNull()
                            ?: return@mapIndexedNotNull null
                        val details = fields.filterKeys { it !in listOf("js", "text", "select") }.toMutableMap()
                        if ("select" in fields) details["regex"] = fields["select"] == 1
                        details["connector"] = if (spec.isAnd(i)) "AND" else "OR"
                        details
                    }
                    if (!match(spec.book, spec.category, spec.remark, conditions.toString())) return@mapNotNull null
                    mapOf("id" to rule.id, "enabled" to rule.enabled, "sort" to rule.sort, "creator" to rule.creator,
                        "conditions" to conditions, "book" to spec.book, "category" to spec.category, "remark" to spec.remark)
                }
            }
            "search_category_maps" -> db.categoryMapDao().loadWithoutLimit().filter { match(it.name, it.mapName) }
            "search_asset_maps" -> {
                val empty = args.flag("emptyOnly") ?: false
                db.assetsMapDao().list().filter { (!empty || it.mapName.isBlank()) && match(it.name, it.mapName) }
            }
            "search_recent_bills" -> {
                val account = args.string("account").orEmpty()
                val category = args.string("category").orEmpty()
                val days = args.integer("days")?.coerceIn(1, 90)?.toInt() ?: 30
                val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)
                val base = SettingUtils.baseCurrency()
                db.samples(days, System.currentTimeMillis()).mapNotNull { (b, remote) ->
                    if (!b.cateName.contains(category, true) ||
                        !b.accountNameFrom.contains(account, true) && !b.accountNameTo.contains(account, true) ||
                        !match(b.shopName, b.shopItem, b.cateName, b.accountNameFrom, b.accountNameTo, b.ruleName)
                    ) return@mapNotNull null
                    val amount = remote?.money ?: b.baseAmountOrNull(base)
                    mapOf("time" to fmt.format(b.time), "amount" to amount, "missingRate" to (amount == null),
                        "type" to b.type.name,
                        "shopName" to b.shopName, "shopItem" to b.shopItem,
                        "category" to b.cateName, "ruleName" to b.ruleName)
                }
            }
            else -> invalid("unknown_tool")
        }
        val offset = args.integer("offset")?.coerceIn(0, list.size.toLong())?.toInt() ?: 0
        val limit = when {
            name == "search_category_maps" && list.size <= 40 -> 40
            name == "search_recent_bills" -> (args.integer("limit") ?: 30).coerceIn(1, 50).toInt()
            else -> (args.integer("limit") ?: 50).coerceIn(1, 100).toInt()
        }
        val page = mutableListOf<JsonElement>()
        var length = 0
        for (item in list.drop(offset).take(limit)) {
            val safe = privacy.samples(json.toJsonTree(item))
            val size = safe.toString().toByteArray().size
            if (length + size > 16_000 && page.isNotEmpty()) break
            page.add(if (size > 16_000) obj("truncated" to true) else safe)
            length += size
        }
        val more = offset + page.size < list.size
        return obj("items" to page, "total" to list.size, "truncated" to more,
            "offset" to if (more) offset + page.size else null,
            "hint" to if (more) "Narrow by keyword or use the next offset." else null).toString()
    }
}
