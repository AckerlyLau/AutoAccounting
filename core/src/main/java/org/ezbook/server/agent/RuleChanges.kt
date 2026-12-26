package org.ezbook.server.agent

import com.google.gson.Gson
import com.google.gson.JsonObject
import org.ezbook.server.ai.tools.CategoryTool
import org.ezbook.server.analysis.resolveBookName
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.model.AssetsMapModel
import org.ezbook.server.db.model.AssetsModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.CategoryMapModel
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.db.model.CategoryModel
import org.ezbook.server.rule.CategoryRuleSpec
import org.ezbook.server.settings.SettingUtils

internal val json = Gson()

enum class ChangeType {
    CREATE_CATEGORY_RULE, UPDATE_CATEGORY_RULE, TOGGLE_CATEGORY_RULE,
    DELETE_CATEGORY_RULE, REORDER_CATEGORY_RULE,
    UPSERT_CATEGORY_MAP, DELETE_CATEGORY_MAP, UPSERT_ASSET_MAP, DELETE_ASSET_MAP;

    val isDelete get() = name.startsWith("DELETE_")
    internal val table get() = when {
        name.endsWith("CATEGORY_RULE") -> RuleTable.RULE
        name.endsWith("ASSET_MAP") -> RuleTable.ASSET
        else -> RuleTable.CATEGORY
    }
}

internal enum class RuleTable { RULE, CATEGORY, ASSET }

// 统一快照保留三种表的全部可写字段，试跑和提交都使用同一排序、同一组变更。
internal data class RuleRow(
    val table: RuleTable, val id: Long,
    val name: String = "", val mapName: String = "", val regex: Boolean = false,
    val sort: Int = 0, val enabled: Boolean = true, val creator: String = "user",
    val js: String = "", val element: String = "",
) {
    val key get() = table to id

    fun description(): String = when (table) {
        RuleTable.RULE -> with(CategoryRuleSpec.parse(element)) {
            val criteria = conditions.mapIndexed { i, c ->
                (if (i == 0) "" else if (isAnd(i)) " ∧ " else " ∨ ") + c["text"].orEmptyText()
            }.joinToString("")
            "$criteria → $book / $category" + (if (remark.isBlank()) "" else " · $remark") +
                "  #$sort " + if (enabled) "✓" else "⊘"
        }
        else -> (if (regex) "ƒ " else "") + "$name → $mapName" + if (table == RuleTable.ASSET) "  #$sort" else ""
    }

    fun assetMapping(rowId: Long = id) = AssetsMapModel().also {
        it.id = rowId; it.name = name; it.mapName = mapName
        it.regex = regex; it.sort = sort
    }

    suspend fun remove(db: AppDatabase) = when (table) {
        RuleTable.RULE -> db.categoryRuleDao().delete(id)
        RuleTable.CATEGORY -> db.categoryMapDao().delete(id)
        RuleTable.ASSET -> db.assetsMapDao().delete(id)
    }

    suspend fun insert(db: AppDatabase): Long = when (table) {
        RuleTable.RULE -> db.categoryRuleDao().insertExact(CategoryRuleModel().also {
            it.id = id.coerceAtLeast(0); it.enabled = enabled; it.sort = sort
            it.creator = creator; it.js = js; it.element = element
        })
        RuleTable.CATEGORY -> db.categoryMapDao().insert(CategoryMapModel().also {
            it.id = id.coerceAtLeast(0); it.name = name; it.mapName = mapName
        })
        RuleTable.ASSET -> db.assetsMapDao().insert(assetMapping(id.coerceAtLeast(0)))
    }
}

private fun Any?.orEmptyText() = this?.toString().orEmpty()

internal suspend fun AppDatabase.ruleRows() = buildList {
    categoryRuleDao().loadAll().forEach {
        add(RuleRow(RuleTable.RULE, it.id, sort = it.sort, enabled = it.enabled, creator = it.creator,
            js = it.js, element = it.element))
    }
    categoryMapDao().loadWithoutLimit().forEach {
        add(RuleRow(RuleTable.CATEGORY, it.id, it.name, it.mapName))
    }
    assetsMapDao().list().forEach {
        add(RuleRow(RuleTable.ASSET, it.id, it.name, it.mapName, it.regex, it.sort))
    }
}

/** 变更的只读依赖。历史样本只是评估依据，不把有新账单入队当成配置冲突。 */
internal data class RuleState(val rows: List<RuleRow>, val catalog: Catalog, val common: String, val binding: String?) {
    fun matches(current: RuleState) = rows == current.rows && common == current.common &&
        binding == current.binding && catalog.sameDirectory(current.catalog)
}

internal suspend fun AppDatabase.ruleState() = RuleState(ruleRows(), catalog(), SettingUtils.jsCommon(),
    org.ezbook.server.ledger.yimu.LedgerBinding.current())

internal data class Catalog(
    val books: Map<String, String>,
    val categories: Map<String, Map<String, List<String>>>,
    val assetRows: List<AssetsModel>,
    val tags: List<String>,
    private val defaultName: String,
    private val source: Map<Pair<String, BillType>, List<CategoryModel>>,
) {
    val assets = assetRows.map { it.name }.toSet()

    // Room 目录实体没有值相等语义。比较影响规则的字段，不序列化图标等大字段。
    fun sameDirectory(other: Catalog) = books == other.books && books.keys.toList() == other.books.keys.toList() &&
        categories == other.categories && defaultName == other.defaultName &&
        assetRows.map { it.name to it.extras } == other.assetRows.map { it.name to it.extras }

    fun effectiveBook(name: String) = resolveBookName(name, books.keys, defaultName)

    /** 与 BillService 复用同一套单级/子分类解析和非 AI 兜底。 */
    fun resolve(book: String, type: BillType, category: String): String {
        val direction = CategoryTool.categoryType(type) ?: return category
        val legal = categories[book]?.get(direction.name) ?: return category
        if (category in legal) return category
        val rows = source[books.getValue(book) to direction].orEmpty()
        return CategoryTool.resolveCategoryPath(category, rows) ?: CategoryTool.fallbackCategory(legal) ?: category
    }

    fun checkMapping(book: String, type: BillType, target: String, legacy: Boolean) {
        val direction = CategoryTool.categoryType(type) ?: return
        val legal = categories[book]?.get(direction.name) ?: invalid("book")
        // 存量映射允许唯一子类简写。助手新写入的映射一律使用目录完整路径。
        if (legacy && CategoryTool.resolveCategoryPath(target, source[books.getValue(book) to direction].orEmpty()) != null) return
        requireKnown("mapName", target, legal)
    }

    fun paths(book: String?, direction: String?): List<String> = categories.entries
        .filter { book == null || it.key == book }.flatMap { (_, group) ->
            group.filterKeys { direction == null || direction == it }.values.flatten()
        }.distinct()
}

internal suspend fun AppDatabase.catalog(): Catalog {
    val books = bookNameDao().load().associate { it.name to it.remoteId }
    val categories = categoryDao().all().filterNot { it.isAddBtn() || it.isPanel() }
        .groupBy { it.remoteBookId to it.type }
    val paths = books.mapValues { (_, book) ->
        listOf(BillType.Expend, BillType.Income).associate { type ->
            type.name to CategoryTool.categoryPaths(categories[book to type].orEmpty())
        }
    }
    return Catalog(books, paths, assetsDao().load(), tagDao().list().map { it.name },
        SettingUtils.bookName(), categories)
}

internal data class Mutation(
    val index: Int, val type: ChangeType, val input: String, val before: RuleRow?, val after: RuleRow?,
) {
    val key get() = (before ?: requireNotNull(after)).key
}

data class ChangeSample(val time: Long, val label: String, val before: String, val after: String)
data class ChangeImpact(val hits: Int, val changed: Int, val samples: List<ChangeSample>, val categoryChanges: Int)
data class PlannedChange(
    val id: Int, val type: ChangeType, val before: String?, val after: String?,
    val destructive: Boolean, val impact: ChangeImpact,
)
/** 只在当前会话中保留试跑依据，不把一木备注、金额或商家写入规则审计。 */
class HistoryCorrection internal constructor(row: ExternalBillModel, sample: BillInfoModel, val category: String) {
    val remoteId = row.remoteId
    val time = row.time
    val book = row.bookName
    val type = row.type
    val previous = sample.cateName
    internal val mirrorId = row.id
    private val amount = row.money
    private val remark = row.remark
    private val contextId = sample.id
    private val merchant = sample.shopName
    private val item = sample.shopItem
    private val rule = sample.ruleName

    internal fun matches(bill: ExternalBillModel) =
        bill.remoteId == remoteId && bill.time == time && bill.bookName == book && bill.type == type &&
            bill.money == amount && bill.remark == remark &&
            listOf(bill.category, bill.subCategory).filter(String::isNotBlank).joinToString(" - ") == previous

    internal fun matchesContext(bill: BillInfoModel?) =
        if (bill == null) contextId == 0L
        else bill.id == contextId && bill.shopName == merchant && bill.shopItem == item && bill.ruleName == rule
}

class RuleChangePlan internal constructor(
    val summary: String, val changes: List<PlannedChange>, val corrections: List<HistoryCorrection>,
    internal val mutations: List<Mutation>,
)
class AppliedChanges internal constructor(
    val auditId: Long, val corrections: List<HistoryCorrection>, internal val binding: String? = null,
)

class RuleValidationError(val field: String, val candidates: List<String> = emptyList()) :
    IllegalArgumentException("Invalid rule change: $field")

internal fun invalid(field: String): Nothing = throw RuleValidationError(field)

internal fun JsonObject.string(key: String): String? = get(key)?.let {
    if (it.isJsonPrimitive && it.asJsonPrimitive.isString) it.asString else invalid(key)
}
internal fun JsonObject.flag(key: String): Boolean? = get(key)?.let {
    if (it.isJsonPrimitive && it.asJsonPrimitive.isBoolean) it.asBoolean else invalid(key)
}
internal fun JsonObject.integer(key: String): Long? = get(key)?.let {
    if (it.isJsonPrimitive && it.asJsonPrimitive.isNumber) it.asString.toLongOrNull() ?: invalid(key) else invalid(key)
}
internal fun JsonObject.fields(vararg keys: String) {
    if (!keys.toSet().containsAll(keySet())) invalid("unexpected_field")
}
