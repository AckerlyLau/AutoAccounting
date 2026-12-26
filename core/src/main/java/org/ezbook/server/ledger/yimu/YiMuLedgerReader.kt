package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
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

/** 仅远端主键可用于编辑。localBillId 只用于检索识别来源，展示 ID 始终为负。 */
data class RemoteBillRef(
    val remoteId: String,
    val initialTags: List<String>,
    val localBillId: Long = 0L,
    val type: String = "",
)

data class LedgerBillView(
    val groups: List<OrderGroup>,
    val remoteLinks: Map<Long, RemoteBillRef> = emptyMap(),
    val fromRemote: Boolean = false,
    val degraded: Boolean = false,
)

/** 双向模式只展示一木账本。账单缓冲区由宿主独立查询，不覆盖或混入远端记录。 */
class YiMuLedgerReader private constructor(private val enabled: Boolean, private val connection: () -> YiMuMcpClient) {
    constructor(client: YiMuMcpClient) : this(true, { client })
    constructor(config: YiMuMcpConfig) : this(config.enabled, { YiMuConnection.client(config) })

    suspend fun listGrouped(
        states: List<String> = emptyList(), year: Int? = null, month: Int? = null, keyword: String = "",
    ) = read(states, year, month, keyword, recent = false)

    suspend fun recent() = read(emptyList(), null, null, "", recent = true)

    private suspend fun read(
        states: List<String>, year: Int?, month: Int?, keyword: String, recent: Boolean,
    ): LedgerBillView = withContext(Dispatchers.IO) {
        val filter = states.flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }
            .ifEmpty { BillState.entries.map { it.name } }
        if (!enabled) {
            val groups = BillAPI.listGrouped(filter.toMutableList(), year, month)
            return@withContext LedgerBillView(groups.mapNotNull { group ->
                val bills = group.bills.filter { it.matches(keyword) }
                if (bills.isEmpty()) null else group.copy(bills = bills)
            })
        }
        if (BillState.Synced.name !in filter) return@withContext LedgerBillView(emptyList(), fromRemote = true)
        val period = if (year != null && month != null) YearMonth.of(year, month) else null
        val today = LocalDate.now()
        val start = period?.atDay(1) ?: today.minusDays(89)
        val end = period?.atEndOfMonth() ?: today
        // 关键词必须在附着商户、商品等本地字段后统一过滤。
        val query = if (period != null) BillQuery(month = period, includeExcluded = true)
        else BillQuery(startDate = start, endDate = end, includeExcluded = true, limit = if (recent) 5 else 500)
        val from = start.startMillis()
        val until = end.plusDays(1).startMillis() - 1
        runCatchingExceptCancel {
            YiMuSyncBatch.run {
                val started = System.currentTimeMillis()
                val incoming = if (recent) connection().queryBills(query).bills else connection().queryAllBills(query)
                if (incoming.any { it.remoteId.isBlank() || it.time <= 0 || it.type.isBlank() || !it.money.isFinite() }) invalidResponse()
                val rows = incoming.filter { it.time in from..until }.distinctBy { it.remoteId }
                refresh(rows, from, until, complete = !recent, started)
                project(rows, keyword, recent, degraded = false)
            }
        }.getOrElse {
            warn("list", it)
            project(Db.get().remoteRows(from, until).map { it.row }, keyword, recent, degraded = true)
        }
    }

    /** 只有完整未过滤的窗口才可裁剪。history 来源给哨兵保留首次分类和查重的机会。 */
    private suspend fun refresh(rows: List<ExternalBillModel>, start: Long, end: Long, complete: Boolean, started: Long) {
        val db = Db.get()
        db.withTransaction {
            val dao = db.externalBillDao()
            val ids = rows.mapTo(hashSetOf()) { it.remoteId }
            val old = ids.chunked(400).flatMap { dao.findRemote(it) }.associateBy { it.remoteId }
            for (row in rows) {
                if (YiMuSyncBatch.stale(row.remoteId)) invalidResponse()
                row.mergeRemote(old[row.remoteId], started)?.let { dao.upsert(it) }
            }
            if (!complete) return@withTransaction
            for (cached in dao.ledgerRange(start, end)) {
                if (cached.remoteId in ids || cached.reviewState in setOf("pending", "duplicate_suspected") ||
                    cached.syncedAt > started || YiMuSyncBatch.stale(cached.remoteId) ||
                    db.refundMatchDao().hasUnfinishedRefund(cached.remoteId)) continue
                dao.delete(cached.source, cached.remoteId)
            }
        }
    }

    private suspend fun project(
        rows: List<ExternalBillModel>, keyword: String, recent: Boolean, degraded: Boolean,
    ): LedgerBillView {
        val links = mutableMapOf<Long, RemoteBillRef>()
        val visible = rows.sortedByDescending { it.time }.let { if (recent) it.take(5) else it }
        val contexts = visible.map { it.remoteId }.chunked(400)
            .flatMap { Db.get().mcpWriteAuditDao().contexts(it) }.distinctBy { it.remoteBillId }
            .associate { it.remoteBillId to it.local }
        val bills = visible.mapNotNull { row ->
            val local = contexts[row.remoteId]
            val tags = row.tags()
            val display = row.toDisplayBill(local, tags)
            if (!display.matches(keyword)) return@mapNotNull null
            links[display.id] = RemoteBillRef(row.remoteId, tags, local?.id ?: 0L, row.type)
            display
        }
        val groups = bills.groupBy { localDate(it.time).toString() }.map { (date, list) -> OrderGroup(date, list) }
        return LedgerBillView(groups, links, fromRemote = !degraded, degraded = degraded)
    }

    suspend fun monthlyStats(year: Int, month: Int): Map<String, Double> = withContext(Dispatchers.IO) {
        if (!enabled) return@withContext BillAPI.getMonthlyStats(year, month).orEmpty()
        runCatchingExceptCancel {
            val period = YearMonth.of(year, month)
            val summary = connection().getOverview(Period(period.atDay(1), period.atEndOfMonth()))
            if (!summary.income.isFinite() || !summary.expense.isFinite()) invalidResponse()
            mapOf("income" to summary.income, "expense" to summary.expense)
        }.getOrElse {
            warn("overview", it)
            val period = YearMonth.of(year, month)
            CacheTotals(Db.get().remoteRows(period.atDay(1).startMillis(), period.plusMonths(1).atDay(1).startMillis() - 1)).monthly()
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
}

/** 账本与缓冲区共用的只读展示投影。负值 ID 仅供界面使用，不能据此操作本地或远端账单。 */
fun ExternalBillModel.toDisplayBill(
    local: BillInfoModel? = null,
    tags: List<String> = this.tags(),
): BillInfoModel = BillInfoModel(
    // String.hashCode 容易让 Aa 和 BB 等不同编号共用展示 ID。
    id = -1L - fingerprint(remoteId).take(15).toLong(16),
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
