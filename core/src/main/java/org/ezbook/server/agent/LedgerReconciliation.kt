package org.ezbook.server.agent

import org.ezbook.server.ledger.yimu.localRow
import org.ezbook.server.ledger.yimu.LedgerBinding
import org.ezbook.server.db.model.baseAmountOrNull
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.ledger.yimu.links
import org.ezbook.server.ledger.yimu.path
import androidx.room.withTransaction
import com.google.gson.JsonObject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.dao.LedgerLink
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.invalidResponse
import org.ezbook.server.ledger.yimu.YiMuSyncBatch
import org.ezbook.server.ledger.yimu.ledgerMutation
import org.ezbook.server.ledger.yimu.minute

private data class Snapshot(
    val local: List<BillInfoModel>,
    val links: Set<LedgerLink>,
    val contexts: Map<String, BillInfoModel>,
    val reviews: Map<String, ExternalBillModel>,
)

private suspend fun AppDatabase.snapshot(window: Window, online: List<ExternalBillModel>?, binding: String?): Snapshot =
    ledgerMutation.withLock {
        withTransaction {
            if (online != null) {
                // 无来源证明的旧账本只能作本地缓存，禁止拿相同的数字 ID 拼接到新连接。
                val active = LedgerBinding.current()
                if (active != null && active != binding ||
                    active == null && (mcpWriteAuditDao().hasAny() || externalBillDao().hasMcp())
                ) invalidResponse()
            }
            val book = window.period.book
            val local = billInfoDao().getBillsByTimeRange(window.start, window.end)
                .filter { book == null || it.bookName == book }
            val links = links(local, online.orEmpty())
            // 查询期间若发生过改写、删除、撤销或解绑，本轮便不能断言远端缺单。
            if (online != null && (online.any { YiMuSyncBatch.stale(it.remoteId) } ||
                    local.any { YiMuSyncBatch.detached(it.id) } || links.any { YiMuSyncBatch.stale(it.remoteBillId) })
            ) invalidResponse()
            val ids = online.orEmpty().map { it.remoteId }.chunked(400)
            val contexts = ids.flatMap { mcpWriteAuditDao().contexts(it) }
                .distinctBy { it.remoteBillId }.associate { it.remoteBillId to it.local }
            val mirrors = if (online == null) externalBillDao().range(window.start, window.end)
                .filter { it.source == YIMU && (book == null || it.bookName == book) }
            else ids.flatMap { externalBillDao().findRemote(it) }
            val reviews = mirrors.filter { it.reviewState == "pending" || it.reviewState == "duplicate_suspected" }
                .associateBy { it.remoteId }
            Snapshot(local, links, contexts, reviews)
        }
    }

private fun ExternalBillModel.uncategorized() =
    category.trim() in setOf("", "其他", "其它", "未分类") && subCategory.isBlank()

private fun ExternalBillModel.example(local: BillInfoModel? = null) = obj(
    "time" to minute(time), "amount" to money, "type" to type, "book" to bookName,
    "category" to path(), "shopName" to local?.shopName, "shopItem" to local?.shopItem,
)

/** 每组仅保留少量样本，计数覆盖完整窗口。取数失败时不生成任何依赖远端缺失的结论。 */
internal suspend fun AppDatabase.reconcile(
    window: Window, returned: List<ExternalBillModel>?, evaluator: DryRunEvaluator, privacy: AgentPrivacy,
    binding: String? = null,
): String {
    // 有些服务端返回的范围更宽。只巡检范围内的账单，但已返回的编号仍能证明原单存在。
    val online = returned?.filter(window::includes)
    val snapshot = snapshot(window, online, binding)
    val base = SettingUtils.baseCurrency()
    fun BillInfoModel.localExample() = localRow().example(this).also { item ->
        val amount = baseAmountOrNull(base)
        if (amount != null) item.addProperty("amount", amount)
        else {
            item.remove("amount")
            item.addProperty("missingRate", true)
        }
    }
    val byLocal = snapshot.links.groupBy { it.localBillId }
    val linked = snapshot.links.map { it.remoteBillId }.toSet()
    val remote = returned.orEmpty().associateBy { it.remoteId }
    val summary = JsonObject()
    val missingRateCount = snapshot.local.count { it.baseAmountOrNull(base) == null }
    if (missingRateCount > 0) summary.addProperty("missingRateCount", missingRateCount)
    val groups = linkedMapOf<String, List<JsonObject>>()
    var truncated = false
    fun <T> report(name: String, rows: List<T>, describe: (T) -> JsonObject) {
        summary.addProperty(name, rows.size)
        groups[name] = rows.take(10).map(describe)
        if (rows.size > 10) truncated = true
    }
    fun unconfirmed(b: BillInfoModel) = byLocal[b.id].orEmpty().any { it.remoteBillId.isBlank() }
    val unsynced = snapshot.local.filter { it.state != BillState.Synced || unconfirmed(it) }
    report("unsyncedLocal", unsynced) { bill ->
        bill.localExample().apply {
            addProperty("state", bill.state.name)
            addProperty("hasUnconfirmedAdd", unconfirmed(bill))
        }
    }
    val reviews = snapshot.reviews
    summary.addProperty("pending", reviews.values.count { it.reviewState == "pending" })
    summary.addProperty("duplicate_suspected", reviews.values.count { it.reviewState == "duplicate_suspected" })
    report("pendingReviews", reviews.values.toList()) { row ->
        (remote[row.remoteId] ?: row).example().apply { addProperty("reviewState", row.reviewState) }
    }

    var rulesAvailable = false
    if (online == null) {
        val uncategorized = cached(window).filter { it.row.uncategorized() && it.row.type in directions }
        report("misclassifiedCandidates", uncategorized) {
            it.row.example(it.context).apply {
                if (it.missingRate) remove("amount")
                addProperty("reason", "uncategorized")
            }
        }
    } else {
        // 仅把有明确目标的已同步父单列为待核对。过期的识别上下文不能把已关联的一木账单变成自记账单。
        val missing = snapshot.local.filter { bill ->
            val targets = byLocal[bill.id].orEmpty()
            bill.state == BillState.Synced && !unconfirmed(bill) && targets.isNotEmpty() &&
                targets.none { it.remoteBillId in remote }
        }
        report("missingInYiMu", missing) { it.localExample() }
        val drifted = online.mapNotNull { row ->
            val local = snapshot.contexts[row.remoteId] ?: return@mapNotNull null
            val amount = local.baseAmountOrNull(base)
            if (amount != null && amount != row.money || local.localRow().path() != row.path()) local to row else null
        }
        report("drifted", drifted) { (local, row) ->
            row.example(local).apply {
                local.baseAmountOrNull(base)?.let { addProperty("localAmount", it) }
                addProperty("localCategory", local.cateName)
            }
        }
        val only = online.filter { it.remoteId !in linked }
        report("yimuOnly", only) { row ->
            row.example().apply { reviews[row.remoteId]?.let { addProperty("reviewState", it.reviewState) } }
        }
        val rows = online.filter { it.type in directions }
        val samples = rows.map { it.sample(snapshot.contexts[it.remoteId] ?: BillInfoModel()) }
        val predictions = try {
            evaluator.predictions(this, samples).also { rulesAvailable = true }
        } catch (_: RuleValidationError) {
            // 旧脚本有语法错误时仍可核对金额、关联和空分类，不把未知结果视为命中。
            emptyList()
        }
        val suspects = rows.indices.filter { i ->
            rows[i].uncategorized() || predictions.getOrNull(i)?.let { it != rows[i].path() } == true
        }
        report("misclassifiedCandidates", suspects) { i ->
            val row = rows[i]
            row.example(snapshot.contexts[row.remoteId]).apply {
                addProperty("currentCategory", row.path())
                addProperty("ruleCategory", predictions.getOrNull(i))
                addProperty("reason", if (row.uncategorized()) "uncategorized" else "rule_mismatch")
            }
        }
    }
    currentCoroutineContext().ensureActive()
    return privacy.result(obj("period" to window.dates(), "book" to window.period.book,
        "source" to if (online != null) YIMU else "local_cache", "degraded" to (online == null),
        "yimuOnline" to (online != null), "rulesEvaluated" to rulesAvailable,
        "summary" to summary, "truncated" to truncated), groups)
}
