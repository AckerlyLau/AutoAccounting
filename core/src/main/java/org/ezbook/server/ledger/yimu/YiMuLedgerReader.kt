package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.ui.models.OrderGroup
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.invalidResponse
import org.ezbook.server.log.ServerLog
import org.ezbook.server.tools.runCatchingExceptCancel
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/** 本地快照仅供版本校验，展示值来自一木，不能直接用于和旧缓存比较。 */
data class RemoteBillRef(
    val remoteId: String,
    val initialTags: List<String>,
    val remoteOnly: Boolean,
    val localSnapshot: BillInfoModel? = null,
    val writeLogId: String? = null,
    val type: String = "",
    internal val remoteSnapshot: ExternalBillModel? = null,
    internal val binding: String = "",
    internal val mirrorAtRead: ExternalBillModel? = null,
)

data class LedgerBillView(
    val groups: List<OrderGroup>,
    val remoteLinks: Map<Long, RemoteBillRef> = emptyMap(),
    val fromRemote: Boolean = false,
    val degraded: Boolean = false,
)

/** 一木在线时本地只提供识别上下文和未完成队列。查看账单不入库，避免跳过新单复核。 */
class YiMuLedgerReader private constructor(private val connection: () -> YiMuMcpClient) {
    constructor(client: YiMuMcpClient) : this({ client })
    constructor(config: YiMuMcpConfig) : this({ YiMuConnection.client(config) })

    suspend fun listGrouped(
        states: List<String> = emptyList(), year: Int? = null, month: Int? = null, keyword: String = "",
    ) = read(states, year, month, keyword, recent = false)

    suspend fun recent() = read(emptyList(), null, null, "", recent = true)

    private suspend fun read(
        states: List<String>, year: Int?, month: Int?, keyword: String, recent: Boolean,
    ): LedgerBillView = withContext(Dispatchers.IO) {
        val filter = states.flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }
            .ifEmpty { BillState.entries.map { it.name } }
        suspend fun local(degraded: Boolean): LedgerBillView {
            val groups = BillAPI.listGrouped(filter.toMutableList(), year, month)
            return LedgerBillView(groups.mapNotNull { group ->
                val bills = group.bills.filter { it.matches(keyword) }
                if (bills.isEmpty()) null else group.copy(bills = bills)
            }, degraded = degraded)
        }
        if (BillState.Synced.name !in filter) return@withContext local(false)
        val period = if (year != null && month != null) YearMonth.of(year, month) else null
        val today = LocalDate.now()
        val start = period?.atDay(1) ?: today.minusDays(89)
        val end = period?.atEndOfMonth() ?: today
        // 关键词必须在附着商户、商品等本地字段后统一过滤。
        val query = if (period != null) BillQuery(month = period, includeExcluded = true)
        else BillQuery(startDate = start, endDate = end, includeExcluded = true, limit = if (recent) 5 else 500)
        runCatchingExceptCancel {
            YiMuSyncBatch.run {
                val rows = if (recent) connection().queryBills(query).bills else connection().queryAllBills(query)
                if (rows.any { it.remoteId.isBlank() || it.time <= 0 || it.type.isBlank() || !it.money.isFinite() }) invalidResponse()
                combine(rows.filter { localDate(it.time) in start..end }.distinctBy { it.remoteId }, filter, period, keyword)
            }
        }.getOrElse {
            warn("list", it)
            val links = mutableMapOf<Long, RemoteBillRef>()
            val bills = Db.get().offlineRows(start.startMillis(), end.plusDays(1).startMillis() - 1).mapNotNull { cached ->
                val row = cached.row
                val context = cached.context
                val bill = if (row.source.isBlank() && (cached.adjustmentTarget.isEmpty() || cached.missingRate) ||
                    context != null && context.state != BillState.Synced) {
                    context ?: return@mapNotNull null
                } else {
                    // 缓存不提供发包所需的原始在线指纹。绝不将纯镜像当作本地可插入的新行。
                    val tags = row.tags()
                    row.display(context, tags).also {
                        if (row.source.isNotBlank() || row.remoteId.isNotBlank()) {
                            links[it.id] = RemoteBillRef(row.remoteId, tags, context == null, context, type = row.type)
                        }
                    }
                }
                bill.takeIf { it.state.name in filter && it.matches(keyword) }
            }
            LedgerBillView(bills.groupBy { localDate(it.time).toString() }
                .map { (date, list) -> OrderGroup(date, list) }, links, degraded = true)
        }
    }

    private suspend fun combine(
        rows: List<ExternalBillModel>, filter: List<String>, period: YearMonth?, keyword: String,
    ): LedgerBillView {
        val db = Db.get()
        val (contexts, pending, mirrors) = ledgerMutation.withLock {
            if (rows.any { YiMuSyncBatch.stale(it.remoteId) }) invalidResponse()
            db.withTransaction {
                val active = LedgerBinding.current()
                if (active != null && active != connection().binding) LedgerBinding.blocked()
                val ids = rows.map { it.remoteId }.chunked(500)
                val linked = if (active == null) emptyMap() else ids.flatMap { db.mcpWriteAuditDao().contexts(it) }
                    .distinctBy { it.local.id }.distinctBy { it.remoteBillId }.associateBy { it.remoteBillId }
                val queue = if (filter.none { it == "Edited" || it == "Wait2Edit" }) emptyList()
                else db.billInfoDao().pendingBetween(
                    period?.atDay(1)?.startMillis() ?: 0L,
                    period?.plusMonths(1)?.atDay(1)?.startMillis() ?: Long.MAX_VALUE,
                ).filter { it.state.name in filter }
                val mirrors = if (active == null) emptyMap() else ids.flatMap { db.externalBillDao().findRemote(it) }
                    .associateBy { it.remoteId }
                Triple(linked, queue, mirrors)
            }
        }
        val links = mutableMapOf<Long, RemoteBillRef>()
        val bills = pending.filterTo(mutableListOf()) { it.matches(keyword) }
        for (row in rows) {
            val context = contexts[row.remoteId]
            val original = context?.local
            // 本地编辑可能已经改到另一个月或不再匹配关键词，仍须压住旧的远端版本。
            if (original != null && original.state != BillState.Synced && original.state.name in filter) continue
            val tags = row.tagNames()
            val display = row.display(original, tags)
            if (!display.matches(keyword)) continue
            links[display.id] = RemoteBillRef(row.remoteId, tags, original == null, original,
                context?.writeLogId, row.type, row, connection().binding, mirrors[row.remoteId])
            bills.add(display)
        }
        val groups = bills.sortedByDescending { it.time }.groupBy { localDate(it.time).toString() }
            .map { (date, list) -> OrderGroup(date, list) }
        return LedgerBillView(groups, links, fromRemote = true)
    }

    suspend fun monthlyStats(year: Int, month: Int): Map<String, Double> = withContext(Dispatchers.IO) {
        runCatchingExceptCancel {
            val period = YearMonth.of(year, month)
            val summary = connection().getOverview(Period(period.atDay(1), period.atEndOfMonth()))
            if (!summary.income.isFinite() || !summary.expense.isFinite()) invalidResponse()
            mapOf("income" to summary.income, "expense" to summary.expense)
        }.getOrElse {
            warn("overview", it)
            val period = YearMonth.of(year, month)
            CacheTotals(Db.get().offlineRows(period.atDay(1).startMillis(), period.plusMonths(1).atDay(1).startMillis() - 1)).monthly()
        }
    }

    private fun warn(operation: String, error: Throwable) {
        val kind = (error as? McpException)?.kind?.name ?: "UNAVAILABLE"
        ServerLog.w("YiMuLedgerReader operation=$operation degraded=true kind=$kind")
    }

    private fun LocalDate.startMillis() = atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun BillInfoModel.matches(keyword: String) = keyword.isEmpty() ||
        listOf(remark, cateName, shopName, shopItem, tags, accountNameFrom, accountNameTo, bookName)
            .any { it.contains(keyword, ignoreCase = true) }

    private fun ExternalBillModel.display(local: BillInfoModel?, tags: List<String>) = BillInfoModel(
        // String.hashCode 容易让 Aa 和 BB 等不同编号共用展示 ID。
        id = local?.id ?: -1L - fingerprint(remoteId).take(15).toLong(16),
        type = when (type) {
            "expense" -> BillType.Expend
            "income" -> BillType.Income
            "repayment" -> BillType.ExpendRepayment
            else -> BillType.Transfer
        },
        state = BillState.Synced, money = money, time = time, bookName = bookName,
        fee = if ((type == "transfer" || type == "repayment") && fee > 0) -fee else fee,
        cateName = listOf(category, subCategory).filter(String::isNotBlank).joinToString(" - "),
        accountNameFrom = account, accountNameTo = toAccount, remark = remark,
        flag = if (isExcluded) BillInfoModel.FLAG_NOT_COUNT else BillInfoModel.FLAG_NONE,
        shopName = local?.shopName.orEmpty(), shopItem = local?.shopItem.orEmpty(),
        rawAccountNameFrom = local?.rawAccountNameFrom.orEmpty(), rawAccountNameTo = local?.rawAccountNameTo.orEmpty(),
        channel = local?.channel.orEmpty(), extendData = local?.extendData.orEmpty(), ruleName = local?.ruleName.orEmpty(),
    ).apply { setTagList(tags) }
}
