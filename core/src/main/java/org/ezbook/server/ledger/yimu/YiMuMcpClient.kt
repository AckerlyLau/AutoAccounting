package org.ezbook.server.ledger.yimu

import org.ezbook.server.log.ServerLog
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.LedgerCapabilities
import org.ezbook.server.ledger.ReceiptIdFilter
import org.ezbook.server.ledger.mcp.McpHttpClient
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.ledger.mcp.invalidResponse
import java.time.YearMonth

class YiMuMcpClient private constructor(
    private val http: McpHttpClient,
    isCurrent: (suspend () -> Boolean)?,
) : YiMuWrites(http, isCurrent) {
    constructor(http: McpHttpClient) : this(http, null)

    /** 复用连接和会话，核对回调只绑定本次同步，不修改共享客户端。 */
    internal fun forSync(isCurrent: (suspend () -> Boolean)?) =
        if (isCurrent == null) this else YiMuMcpClient(http, isCurrent)

    constructor(config: YiMuMcpConfig) : this(McpHttpClient(config.endpoint, config.token, config.loopbackOnly))

    @Volatile
    var capabilities: LedgerCapabilities? = null
        private set

    suspend fun ping() = http.ping()

    /** 回执字段来自外部服务，仅接受短标识符，禁止透传 URL、自由文本和凭据。 */
    internal fun logWrite(bill: BillInfoModel, result: WriteResult, source: ReceiptIdFilter?) {
        val filter = source ?: ReceiptIdFilter(bill)
        fun id(value: String) = value.takeIf {
            it.matches(Regex("[A-Za-z0-9_-]{1,80}")) && !it.contains("authorization", true) &&
                !it.contains("bearer", true) && http.redact(it) == it && filter.allows(it)
        } ?: "***"
        ServerLog.i("YiMu syncBill MCP ok localBillId=${bill.id} remoteId=${id(result.remoteId)} " +
            "writeLogId=${id(result.writeLogId)}")
    }

    /** 更新回执落地后再提交标签差集。第二步若失败，镜像仍反映已生效字段和原有标签。 */
    internal suspend fun updateLinkedBill(
        remoteId: String, localId: Long, input: BillInput, assetEnabled: Boolean,
        initialTags: List<String>? = null,
    ): WriteResult {
        val db = Db.get()
        val dao = db.externalBillDao()
        val old = dao.find("yimu_mcp", remoteId)
        val previousTags = initialTags ?: old?.tagNames() ?: db.mcpWriteAuditDao().activeForBill(localId)
            .firstNotNullOfOrNull { audit ->
                val after = runCatching { JsonParser.parseString(audit.afterJson) }.getOrNull()
                after?.takeIf { it.field("tags") != null }?.bill()?.tagNames()
            }.orEmpty()
        val tags = input.tags.toSet()
        val add = tags - previousTags.toSet()
        val remove = previousTags.toSet() - tags
        val type = input.type.takeIf { (initialTags != null || it != old?.type) && input.category.isNotBlank() }
        val patch = BillPatch(
            type = type, category = input.category, subCategory = input.subCategory,
            amount = input.amount, time = input.time, remark = input.remark, book = input.book,
            account = input.account.takeIf { assetEnabled || it.isNotBlank() },
        )
        val mirror = input.params().bill().copy(
            id = old?.id ?: 0L, remoteId = remoteId,
            origin = if (localId > 0) "self_written" else old?.origin ?: "external_auto",
            reviewState = old?.reviewState ?: "none", suggestedPatchJson = old?.suggestedPatchJson.orEmpty(),
            account = patch.account ?: old?.account.orEmpty(), tagsJson = McpJsonRpc.gson.toJson(previousTags),
            isExcluded = old?.isExcluded ?: false, isReimburse = old?.isReimburse ?: false,
            refundedAmount = old?.refundedAmount ?: 0.0, fee = old?.fee ?: 0.0,
        ).withFingerprint()
        val update = updateBill(remoteId, patch, localId, mirror)
        if (add.isEmpty() && remove.isEmpty()) return update
        // 标签或权限不存在不意味着原账单已删除，只有 update_bill 本身的 NOT_FOUND 才可解绑。
        return try {
            setBillTags(listOf(remoteId), add.toList(), remove.toList(), true, localId,
                mirror.copy(tagsJson = McpJsonRpc.gson.toJson(tags)))
        } catch (e: McpException) {
            if (e.toolFailure != McpException.ToolFailure.NOT_FOUND) throw e
            throw McpException(McpException.Kind.TOOL, "标签修改失败，请核对后重试")
        }
    }

    /** 复用编辑路径的写入锁、回执核对与镜像前后快照，支持逐笔 undo_write。 */
    internal suspend fun correctCategory(row: org.ezbook.server.db.model.ExternalBillModel, path: String) {
        val category = path.substringBefore(" - ")
        val sub = path.substringAfter(" - ", "")
        updateBill(row.remoteId, BillPatch(category = category, subCategory = sub), 0,
            row.copy(category = category, subCategory = sub).withFingerprint())
    }

    suspend fun probeCapabilities(): LedgerCapabilities {
        http.initialize()
        val tools = http.listTools().map { it.name }.toSet()
        val caps = LedgerCapabilities(
            supportsCatalogSync = tools.containsAll(listOf("list_books", "list_categories", "list_accounts", "list_tags")),
            supportsBillQuery = "query_bills" in tools,
            supportsSilentWrite = "add_bill" in tools && "add_transfer" in tools,
            supportsRefundUpdate = "update_bill" in tools && "set_bill_tags" in tools,
            supportsUriFallback = true,
        )
        Db.get().ledgerSyncStateDao().saveCapabilities(McpJsonRpc.gson.toJson(caps), System.currentTimeMillis())
        capabilities = caps
        ServerLog.i("YiMu probeCapabilities tools=${tools.size} catalog=${caps.supportsCatalogSync} " +
            "query=${caps.supportsBillQuery} write=${caps.supportsSilentWrite} refund=${caps.supportsRefundUpdate}")
        return caps
    }

    suspend fun listBooks() = http.callTool("list_books").items("books").map {
        val name = it.str("name", "book", "book_name").ifBlank { invalidResponse() }
        YiMuBook(it.str("id", "book_id").ifBlank { name }, name, it.flag("is_default", "default", "isDefault"), it.str("icon"))
    }

    suspend fun listCategories(book: String): List<YiMuCategory> {
        val data = http.callTool("list_categories", args("book" to book))
        val root = data.field("categories") ?: data
        val categories = mutableListOf<YiMuCategory>()
        fun parse(item: JsonElement, type: String, parent: String = "-1") {
            val name = item.str("name", "category", "category_name").ifBlank { invalidResponse() }
            val parentId = item.str("parent_id", "parentId", "remoteParentId").takeUnless { it.isBlank() || it == "0" } ?: parent
            val id = item.str("id", "category_id", "remoteId").ifBlank { fingerprint(book, type, parentId, name) }
            categories += YiMuCategory(id, name, type, parentId, item.str("icon"))
            if (parentId == "-1") {
                item.field("sub_categories", "children", "subcategories", "subCategories", "subs")?.items()
                    ?.forEach { parse(it, type, id) }
            }
        }
        val expense = root.field("expense", "expenses", "expense_categories", "支出")
        val income = root.field("income", "incomes", "income_categories", "收入")
        if (expense != null || income != null) {
            expense?.items()?.forEach { parse(it, "expense") }
            income?.items()?.forEach { parse(it, "income") }
        } else {
            root.items().forEach { parse(it, it.str("type").ifBlank { "expense" }) }
        }
        return categories
    }

    suspend fun listAccounts(book: String? = null, includeInvestments: Boolean = false) =
        http.callTool("list_accounts", args("book" to book, "include_investments" to includeInvestments))
            .items("accounts").map {
                YiMuAccount(
                    it.str("name", "account", "account_name").ifBlank { invalidResponse() },
                    it.str("type", "account_type", "kind"),
                    it.number("credit_limit", "creditLimit", "limit"), it.number("bill_day", "billDay", "billing_day").toInt(),
                    it.str("icon"),
                )
            }

    suspend fun listTags(): List<YiMuTag> {
        val groups = http.callTool("list_tags").items("tags", "groups")
        fun tag(value: JsonElement, group: String) =
            YiMuTag(value.str("name", "tag").ifBlank { invalidResponse() }, group)
        return groups.flatMap { item ->
            val group = item.str("group", "group_name")
            item.field("tags")?.items()?.map { tag(it, group.ifBlank { item.str("name") }) } ?: listOf(tag(item, group))
        }
    }

    suspend fun queryBills(query: BillQuery = BillQuery()): BillPage = with(query) {
        val data = http.callTool("query_bills", args(
            "month" to month?.toString(), "start_date" to startDate?.toString(), "end_date" to endDate?.toString(),
            "book" to book, "type" to type, "category" to category, "tag" to tag, "account" to account,
            "keyword" to keyword, "min_amount" to minAmount, "max_amount" to maxAmount, "ids" to ids,
            "include_excluded" to includeExcluded, "sort" to sort, "limit" to limit, "offset" to offset,
        ))
        val bills = data.items("bills").map { it.bill(it.requiredMoney("amount", "money")) }
        BillPage(bills, data.flag("truncated"), data.str("next_offset", "nextOffset").toIntOrNull())
    }

    suspend fun queryAllBills(query: BillQuery = BillQuery()) = buildList {
        var offset = query.offset
        while (true) {
            val page = queryBills(query.copy(offset = offset))
            addAll(page.bills)
            if (!page.truncated) break
            val next = page.nextOffset ?: (offset + page.bills.size)
            if (next <= offset || size > 1_000_000 || page.bills.isEmpty()) invalidResponse()
            offset = next
        }
    }

    private fun Period.params(vararg extra: Pair<String, Any?>) = args(
        "start_date" to startDate.toString(), "end_date" to endDate.toString(), "book" to book, *extra,
    )

    suspend fun queryAccountFlow(account: String, period: Period) =
        http.callTool("query_account_flow", period.params("account" to account)).items("flows", "transactions").map {
            AccountFlow(it.str("id", "bill_id"), it.date(), it.number("amount"), it.number("balance"), it.str("remark"))
        }

    suspend fun listDebts(book: String? = null) =
        http.callTool("list_debts", args("book" to book)).items("debts").map {
            Debt(it.str("id"), it.str("account", "name"), it.str("type"), it.number("amount"), it.number("remaining", "balance"))
        }

    suspend fun listReimbursements(book: String? = null) =
        http.callTool("list_reimbursements", args("book" to book)).items("reimbursements").map {
            Reimbursement(it.str("bill_id", "id"), it.number("amount"), it.str("status"), it.str("remark"))
        }

    suspend fun listInvestments(book: String? = null) =
        http.callTool("list_investments", args("book" to book)).items("investments").map {
            Investment(it.str("id"), it.str("name"), it.number("balance", "amount"), it.number("profit"))
        }

    suspend fun queryInvestmentRecords(account: String, period: Period) =
        http.callTool("query_investment_records", period.params("account" to account)).items("investments").map {
            InvestmentRecord(it.str("id"), it.date(), it.str("type"), it.number("amount"))
        }

    private fun JsonElement.overview(requireTotals: Boolean = false) = Overview(
        if (requireTotals) requiredMoney("expense", "total_expense") else number("expense", "total_expense"),
        if (requireTotals) requiredMoney("income", "total_income") else number("income", "total_income"),
        number("balance", "net"), number("count", "bill_count").toInt(),
    )

    suspend fun getOverview(period: Period) =
        http.callTool("get_overview", period.params()).overview(requireTotals = true)

    private suspend fun stats(method: String, params: JsonObject, field: String) =
        http.callTool(method, params).items("stats", field).map {
            Stat(it.str("name", "category", "tag", "date", "period", "time"), it.number("amount", "total"),
                it.number("count").toInt(), it.number("expense"), it.number("income"))
        }

    suspend fun getCategoryStats(period: Period, type: String = "expense") =
        stats("get_category_stats", period.params("type" to type), "categories")

    suspend fun getTimeStats(period: Period, granularity: String = "day") =
        stats("get_time_stats", period.params("granularity" to granularity), "periods")

    suspend fun getTagStats(period: Period) = stats("get_tag_stats", period.params(), "tags")

    suspend fun getBudget(month: YearMonth, book: String? = null) =
        http.callTool("get_budget", args("month" to month.toString(), "book" to book)).run {
            Budget(number("total", "budget"), number("spent", "used"), number("remaining"))
        }

    suspend fun comparePeriods(current: Period, previous: Period): Comparison {
        val result = http.callTool("compare_periods", args("current" to current.params(), "previous" to previous.params()))
        return Comparison(
            result.field("current", "period_a")?.overview() ?: invalidResponse(),
            result.field("previous", "period_b")?.overview() ?: invalidResponse(),
        )
    }

    suspend fun getUpcoming(days: Int = 7, book: String? = null) =
        http.callTool("get_upcoming", args("days" to days, "book" to book)).items("upcoming", "events").map {
            Upcoming(it.str("name", "title"), it.date(), it.number("amount"), it.str("type"))
        }

    suspend fun listWriteLog(limit: Int = 50): List<WriteLog> {
        require(limit in 1..50)
        return http.callTool("list_write_log", args("limit" to limit)).items("logs", "write_logs").map {
            WriteLog(it.str("write_log_id", "id"), it.str("action"), http.redact(it.str("summary")), it.flag("undone"), it.date())
        }
    }
}
