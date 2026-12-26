package org.ezbook.server.agent

import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.ezbook.server.analysis.AssetsMap
import org.ezbook.server.analysis.pickRuleCategory
import org.ezbook.server.analysis.sanitizeCategoryMetaForRule
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.engine.JsExecutor
import org.ezbook.server.rule.CategoryRuleSpec
import org.ezbook.server.settings.SettingUtils
import java.text.SimpleDateFormat
import java.util.Locale

internal const val DAY = 86_400_000L
internal data class Sample(val bill: BillInfoModel, val external: ExternalBillModel? = null)

/** 关联的本地识别记录与一木镜像算一笔。原始备注只在内存试跑时用作无识别上下文的匹配输入。 */
internal suspend fun AppDatabase.samples(days: Int, now: Long): List<Sample> {
    val start = now - days * DAY
    val external = externalBillDao().ledgerRange(start, now)
    val contexts = external.filter { it.source == "yimu_mcp" }.map { it.remoteId }.chunked(400)
        .flatMap { mcpWriteAuditDao().contexts(it) }.distinctBy { it.remoteBillId }
    val linked = contexts.associate { it.remoteBillId to it.local }
    val localIds = linked.values.map { it.id }.toSet()
    val local = billInfoDao().getBillsByTimeRange(start, now).filterNot { it.id in localIds }.map { Sample(it) }
    val mirrors = external.map { row ->
        val info = linked[row.remoteId].takeIf { row.source == "yimu_mcp" } ?: BillInfoModel()
        row.sample(info)
    }
    return (local + mirrors).sortedByDescending { it.bill.time }
}

internal fun ExternalBillModel.sample(info: BillInfoModel = BillInfoModel()): Sample =
    Sample(info.copy(
        type = when (this.type) {
            "expense" -> BillType.Expend
            "income" -> BillType.Income
            else -> BillType.Transfer
        },
        money = this.money, time = this.time,
        bookName = this.bookName, accountNameFrom = this.account, accountNameTo = this.toAccount,
        cateName = listOf(this.category, this.subCategory).filter(String::isNotBlank).joinToString(" - "),
    ), this)

internal data class Preview(val impacts: List<ChangeImpact>, val corrections: List<HistoryCorrection>)

fun interface RuleScriptEngine {
    suspend fun evaluate(code: String, data: String): String
}

class DryRunEvaluator(
    private val engine: RuleScriptEngine = RuleScriptEngine { code, data ->
        JsExecutor().use { it.evaluateIsolated(code, data) }
    },
    private val days: Int = 30,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** 在无宿主绑定的独立 QuickJS 上下文里校验。正则构造器逐一执行，不能被逻辑短路跳过。 */
    internal suspend fun check(rules: List<RuleRow>) {
        if (rules.isEmpty()) return
        val code = buildString {
            rules.forEach { row ->
                CategoryRuleSpec.parse(row.element).conditions.forEach { c ->
                    if ((c["select"] as? Number)?.toInt() == 1) {
                        append("new RegExp(").append(json.toJson(c["content"])).append(");\n")
                    }
                }
                append("(function(money,type,shopName,shopItem,time,ruleName){\n${row.js}\n});\n")
            }
            append("'valid'")
        }
        if (evaluate(code, "") != "valid") invalid("syntax")
    }

    private suspend fun evaluate(code: String, data: String): String = try {
        engine.evaluate(code, data)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        invalid("syntax")
    } catch (_: LinkageError) {
        invalid("syntax")
    }

    private data class Outcome(
        val book: String, val category: String, val from: String, val to: String,
        val winners: Set<Pair<RuleTable, Long>>,
        val mapping: RuleRow?,
    )

    private data class Destination(val book: String?, val category: String?)

    /** 旧数据中的脚本可能与编辑器元数据不一致。试跑使用脚本实际返回值，不能仅用它判断是否命中。 */
    private suspend fun matches(rules: List<RuleRow>, samples: List<Sample>, shared: String): Map<RuleRow, Map<Int, Destination>> {
        if (rules.isEmpty() || samples.isEmpty()) return emptyMap()
        val fmt = SimpleDateFormat("HH:mm", Locale.ROOT)
        val inputs = samples.map { (b, mirror) ->
            fun clean(value: String): String {
                val raw = value.ifBlank { mirror?.remark.orEmpty() }
                return sanitizeCategoryMetaForRule(raw).ifBlank { raw }.take(512)
            }
            listOf(b.money, b.type.name, clean(b.shopName), clean(b.shopItem), fmt.format(b.time), b.ruleName)
        }
        val common = shared.ifBlank {
            """var common={isTimeInRange:function(a,b,t){
                function minutes(x){var p=x.split(':');return +p[0]*60 + +p[1];}
                var l=minutes(a),r=minutes(b),v=minutes(t);
                return l<=r ? v>=l&&v<=r : v>=l||v<=r;
            }};"""
        }
        val result = mutableMapOf<RuleRow, Map<Int, Destination>>()
        for (chunk in rules.chunked(64)) {
            val scripts = json.toJson(chunk.map { it.js })
            val code = """
                (function(){
                    $common
                    var samples = JSON.parse(data);
                    return JSON.stringify($scripts.map(function(script){
                        var hit=[], f;
                        try {
                            f = new Function("common","money","type","shopName","shopItem","time","ruleName",script);
                        } catch (_) { return hit; }
                        samples.forEach(function(args,i){
                            try {
                                var dest = f.apply(null,[typeof common === 'undefined' ? {} : common].concat(args));
                                if (dest) hit.push([i, dest.book, dest.category]);
                            } catch (_) { /* 存量规则报错只影响本次命中。新提案另行强制检查。 */ }
                        });
                        return hit;
                    }));
                })()
            """.trimIndent()
            val hits = chunk.map { mutableMapOf<Int, Destination>() }
            inputs.chunked(200).forEachIndexed { batch, input ->
                val response = JsonParser.parseString(evaluate(code, json.toJson(input))).asJsonArray
                if (response.size() != chunk.size) invalid("syntax")
                response.forEachIndexed { i, list ->
                    for (match in list.asJsonArray) {
                        val row = match.asJsonArray
                        fun field(n: Int) = row[n].takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }
                        hits[i][batch * 200 + row[0].asInt] = Destination(field(1), field(2))
                    }
                }
            }
            chunk.forEachIndexed { i, row -> result[row] = hits[i] }
        }
        return result
    }

    private data class Decision(val book: String, val category: String, val mapping: RuleRow?, val matched: Boolean)

    private fun resolve(
        b: BillInfoModel, i: Int, rules: List<RuleRow>, categories: List<RuleRow>,
        matches: Map<RuleRow, Map<Int, Destination>>, winners: MutableSet<Pair<RuleTable, Long>>, catalog: Catalog,
    ): Decision {
        val rule = rules.firstNotNullOfOrNull { row ->
            matches[row]?.get(i)?.also { winners += row.key }
        }
        // 与 BillService.categorize 一致，先合并再查精确映射。“其他/其它”不能覆盖已有的有效分类。
        // 没有命中规则时，原样使用历史分类，不能凭空生成“其他”来匹配一笔无分类的历史单。
        val category = if (rule == null) b.cateName else pickRuleCategory(rule.category.orEmpty(), b.cateName)
        val mapping = categories.firstOrNull { it.name == category }
        if (mapping != null) winners += mapping.key
        // 分类映射是全局的，某账本中的合法目标仍可能不适用于实际命中的另一个账本或方向。
        // 旧规则可以返回“默认账本”、旧名称或空值。用本次目录快照解析，避免跳过收支校验。
        val book = catalog.effectiveBook(if (rule == null) b.bookName else rule.book.orEmpty())
        val destination = if (rule == null && mapping == null) category else
            catalog.resolve(book, b.type, mapping?.mapName ?: category)
        return Decision(book, destination, mapping, rule != null)
    }

    /** 对账只执行已启用的分类脚本和既有映射。没有规则命中时，不将目录兜底当作规则建议。 */
    internal suspend fun predictions(db: AppDatabase, samples: List<Sample>): List<String?> = withContext(Dispatchers.Default) {
        val rules = db.categoryRuleDao().loadEnabled().map {
            RuleRow(RuleTable.RULE, it.id, sort = it.sort, js = it.js, element = it.element)
        }
        if (rules.isEmpty() || samples.isEmpty()) return@withContext List(samples.size) { null }
        val categories = db.categoryMapDao().loadWithoutLimit().filter { it.mapName.isNotEmpty() }
            .sortedByDescending { it.id }.map { RuleRow(RuleTable.CATEGORY, it.id, it.name, it.mapName) }
        val catalog = db.catalog()
        val matches = matches(rules, samples, SettingUtils.jsCommon())
        samples.mapIndexed { i, (bill) ->
            val result = resolve(bill, i, rules, categories, matches, mutableSetOf(), catalog)
            result.category.takeIf { result.matched }
        }
    }

    internal suspend fun compare(
        db: AppDatabase, stateAtApproval: RuleState, changes: List<Mutation>,
    ): Preview = withContext(Dispatchers.Default) {
        val (rows, catalog, common) = stateAtApproval
        val time = now()
        val samples = db.samples(days.coerceIn(30, 90), time)
        val candidates = (rows + changes.mapNotNull { it.after }).distinct()
        val matches = matches(candidates.filter { it.table == RuleTable.RULE && it.enabled }, samples, common)
        // 新提案由 RuleChangeValidator 严格校验。对既有手动映射按记账引擎的语义计算，
        // 包括合法的内联标志和前瞻。没有资产变更时无需在历史账户上执行正则。
        val compareAssets = changes.any { it.type.table == RuleTable.ASSET }
        val assetsMap = AssetsMap()
        val fallbackAssets = mutableMapOf<String, String>()
        val state = rows.associateBy { it.key }.toMutableMap()
        fun outcomes(): List<Outcome> {
            // 负 ID 仅用于预演，自增 ID 的新记录在同 sort 下排在旧记录前。
            val sorted = state.values.filter { it.enabled }.sortedWith(
                compareBy<RuleRow> { it.sort }.thenByDescending { it.id < 0 }.thenByDescending { kotlin.math.abs(it.id) }
            )
            val rules = sorted.filter { it.table == RuleTable.RULE }
            val categories = sorted.filter { it.table == RuleTable.CATEGORY && it.mapName.isNotEmpty() }
            val assets = if (compareAssets) sorted.filter { it.table == RuleTable.ASSET }.map { it.assetMapping() }
                else emptyList()
            return samples.mapIndexed { i, (b) ->
                val winners = mutableSetOf<Pair<RuleTable, Long>>()
                val decision = resolve(b, i, rules, categories, matches, winners, catalog)
                fun asset(raw: String, original: String, isTo: Boolean): String {
                    if (!compareAssets) return original
                    val source = raw.ifBlank { original }
                    if (source.isBlank() || source in catalog.assets || !assetsMap.shouldMap(source, b.type, isTo)) return source
                    assetsMap.findMapping(source, assets)?.let { mapping ->
                        winners += RuleTable.ASSET to mapping.id
                        return mapping.mapName
                    }
                    return fallbackAssets.getOrPut(source) {
                        if (source.endsWith("支付")) source else assetsMap.findByCardNumber(catalog.assetRows, source) ?: source
                    }
                }
                Outcome(decision.book, decision.category, asset(b.rawAccountNameFrom, b.accountNameFrom, isTo = false),
                    asset(b.rawAccountNameTo, b.accountNameTo, isTo = true), winners, decision.mapping)
            }
        }
        val initial = outcomes()
        var before = initial
        val impacts = changes.map { change ->
            state.remove(change.key)
            change.after?.let { state[it.key] = it }
            val after = outcomes()
            var hits = 0
            var categories = 0
            val examples = mutableListOf<ChangeSample>()
            var changed = 0
            samples.forEachIndexed { i, (b) ->
                val old = before[i]
                val new = after[i]
                if (change.key in old.winners || change.key in new.winners) hits++
                val asset = change.type.table == RuleTable.ASSET
                fun Outcome.label() = if (asset) listOf(from, to).filter(String::isNotBlank).joinToString(" / ")
                    else "$book / $category"
                if (old.category != new.category) categories++
                if (old.label() != new.label()) {
                    changed++
                    if (examples.size < 3) examples += ChangeSample(b.time,
                        sampleText(b.shopName.ifBlank { b.shopItem }), old.label(), new.label())
                }
            }
            before = after
            ChangeImpact(hits, changed, examples, categories)
        }
        // 分步试跑用于解释影响。合法性必须按整批（或实际勾选的子集）最终生效的规则和映射验证。
        // 全局映射会因其它规则被删除、禁用或调序而生效，不能只在处理该映射的那一步检查。
        val final = before
        val proposed = changes.filter { it.type == ChangeType.UPSERT_CATEGORY_MAP }.map { it.key }.toSet()
        val reordered = changes.filter { it.type == ChangeType.REORDER_CATEGORY_RULE }.associateBy { it.key }
        final.forEachIndexed { i, result ->
            val type = samples[i].bill.type
            val newWinner = result.winners.firstOrNull { it.first == RuleTable.RULE && it !in initial[i].winners }
            if (newWinner != null && newWinner in reordered && type in setOf(BillType.Expend, BillType.Income)) {
                val target = CategoryRuleSpec.parse(state.getValue(newWinner).element).category
                if (target !in catalog.paths(result.book, type.name)) invalid("rule_requires_update")
            }
            val mapping = result.mapping ?: return@forEachIndexed
            val changed = mapping.key in proposed
            val previous = initial[i]
            if (changed || previous.mapping != mapping || previous.book != result.book) {
                catalog.checkMapping(result.book, samples[i].bill.type, mapping.mapName, legacy = !changed)
            }
        }
        val corrections = samples.mapIndexedNotNull { i, (b, remote) ->
            val target = final[i]
            if (remote == null || remote.source != "yimu_mcp" || remote.remoteId.isBlank() ||
                remote.time < time - 7 * DAY || remote.type !in setOf("expense", "income") ||
                target.book != remote.bookName || target.category == b.cateName ||
                target.category == initial[i].category || target.category !in catalog.paths(target.book, b.type.name)
            ) return@mapIndexedNotNull null
            HistoryCorrection(remote, b, target.category)
        }
        Preview(impacts, corrections)
    }
}
