package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import org.ezbook.server.log.ServerLog
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.LedgerCapabilities
import org.ezbook.server.ledger.ReceiptIdFilter
import org.ezbook.server.ledger.mcp.McpHttpClient
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.ledger.mcp.invalidResponse
import java.time.YearMonth

class YiMuMcpClient private constructor(
    private val http: McpHttpClient,
    isCurrent: (suspend () -> Boolean)?,
    filter: ReceiptIdFilter? = null,
    prepareRefund: (suspend () -> Long)? = null,
) : YiMuWrites(http, isCurrent, filter, prepareRefund) {
    constructor(http: McpHttpClient) : this(http, null)

    /** 复用连接和会话，核对回调只绑定本次同步，不修改共享客户端。 */
    internal fun forSync(isCurrent: (suspend () -> Boolean)?) =
        if (isCurrent == null) this else YiMuMcpClient(http, isCurrent)

    internal fun forSync(isCurrent: (suspend () -> Boolean)?, filter: ReceiptIdFilter) =
        YiMuMcpClient(http, isCurrent, filter)

    internal fun forRefund(isCurrent: (suspend () -> Boolean)?, filter: ReceiptIdFilter, prepare: suspend () -> Long) =
        YiMuMcpClient(http, isCurrent, filter, prepare)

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
        val status = if (result.needsReview) "review" else "ok"
        ServerLog.i("YiMu syncBill MCP $status localBillId=${bill.id} remoteId=${id(result.remoteId)} " +
            "writeLogId=${id(result.writeLogId)}")
    }

    /** 不能以不同步的缓存、重复 ID、空集合或无关目标代替用户打开编辑器时的快照。 */
    internal suspend fun recheck(original: ExternalBillModel): ExternalBillModel {
        val current = readOne(original.remoteId)
        if (!original.sameVersion(current)) conflict()
        return current
    }

    private fun conflict(): Nothing = throw McpException(McpException.Kind.AUDIT, "一木账单已变更，请刷新后重新编辑")

    internal suspend fun readOne(id: String): ExternalBillModel {
        val page = queryBills(BillQuery(ids = listOf(id), includeExcluded = true))
        return page.bills.singleOrNull()?.takeIf {
            !page.truncated && it.remoteId == id && it.type.isNotBlank() && it.time > 0
        } ?: conflict()
    }

    /** 只发送本次变化的字段。未知标签需在线读取，不能把丢失快照理解为没有标签。 */
    internal suspend fun updateLinkedBill(
        remoteId: String, localId: Long, input: BillInput, assetEnabled: Boolean,
        original: ExternalBillModel? = null,
    ): WriteResult {
        LedgerBinding.requireCurrent(binding)
        val db = Db.get()
        val cached = db.externalBillDao().find("yimu_mcp", remoteId)
        val receipts = db.mcpWriteAuditDao().activeForBill(localId)
            .filter { it.boundTo(binding) && it.remoteBillId == remoteId }
        // 即使旧审计仍有标签，它也不能证明当前金额、账户和分类。镜像丢失时只用权威回读。
        val old = original ?: cached ?: readOne(remoteId)
        val previousTags = old.tagNames()
        val tags = input.tags.toSet()
        val add = tags - previousTags.toSet()
        val remove = previousTags.toSet() - tags
        val type = input.type.takeIf { it != old.type && input.category.isNotBlank() }
        val patch = BillPatch(
            type = type, category = input.category.takeIf { type != null || it != old.category },
            subCategory = input.subCategory.takeIf { it != old.subCategory },
            amount = input.amount.takeIf { it != old.money },
            time = input.time.takeIf { minute(it) != minute(old.time) },
            remark = input.remark.takeIf { it != old.remark },
            book = input.book.takeIf { it != old.bookName },
            account = input.account.takeIf { (assetEnabled || it.isNotBlank()) && it != old.account },
            excluded = input.excluded.takeIf { it != old.isExcluded },
        )
        val mirror = input.params().bill().copy(
            id = cached?.id ?: 0L, remoteId = remoteId, type = input.type, subCategory = input.subCategory,
            origin = if (localId > 0) "self_written" else cached?.origin ?: "external_auto",
            reviewState = cached?.reviewState ?: "none", suggestedPatchJson = cached?.suggestedPatchJson.orEmpty(),
            account = patch.account ?: old.account, tagsJson = McpJsonRpc.gson.toJson(previousTags),
            isExcluded = input.excluded, isReimburse = old.isReimburse,
            refundedAmount = old.refundedAmount, fee = old.fee,
        ).withFingerprint()
        val update = if (patch != BillPatch()) updateBill(remoteId, patch, localId, mirror, old) else null
        if (add.isEmpty() && remove.isEmpty()) {
            return update ?: WriteResult(receipts.firstOrNull()?.writeLogId.orEmpty(), remoteId, "", "", "", listOf(remoteId))
        }
        // 标签或权限不存在不意味着原账单已删除，只有 update_bill 本身的 NOT_FOUND 才可解绑。
        return try {
            setBillTags(listOf(remoteId), add.toList(), remove.toList(), true, localId,
                mirror.copy(tagsJson = McpJsonRpc.gson.toJson(tags)), mirror)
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

    internal fun restoreCapabilities(json: String): LedgerCapabilities? {
        val saved = JsonParser.parseString(json).asJsonObject
        // v23 早期记录仅有能力字段，下一次显式探测会补充连接标识。
        if (saved["connectionId"]?.asString != http.connectionId) return null
        return McpJsonRpc.gson.fromJson(saved, LedgerCapabilities::class.java)
    }

    internal suspend fun cacheCapabilities() {
        val saved = McpJsonRpc.gson.toJsonTree(requireNotNull(capabilities)).asJsonObject.apply {
            addProperty("connectionId", http.connectionId)
        }
        Db.get().ledgerSyncStateDao().saveCapabilities(saved.toString(), System.currentTimeMillis())
    }

    suspend fun probeCapabilities(persist: Boolean = true): LedgerCapabilities {
        http.initialize()
        val tools = http.listTools().map { it.name }.toSet()
        val caps = LedgerCapabilities(
            supportsCatalogSync = tools.containsAll(listOf("list_books", "list_categories", "list_accounts", "list_tags")),
            supportsBillQuery = "query_bills" in tools,
            supportsSilentWrite = "add_bill" in tools && "add_transfer" in tools,
            supportsRefundUpdate = "update_bill" in tools && "set_bill_tags" in tools,
            supportsUriFallback = true,
        )
        capabilities = caps
        if (persist) {
            Db.get().withTransaction {
                LedgerBinding.ensure(binding)
                cacheCapabilities()
            }
        }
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

    suspend fun queryBills(query: BillQuery = BillQuery()): BillPage = queryBills(query) { it }

    /** 助手可在逗号分词前检查原始文本，不改变普通查账、镜像或写入使用的字段。 */
    internal suspend fun queryBills(query: BillQuery, protectTags: (String) -> String): BillPage = with(query) {
        val exact = !ids.isNullOrEmpty()
        val pagination = BillPagination(exact)
        val data = http.callChecked("query_bills", args(
            "month" to month?.toString(), "start_date" to startDate?.toString(), "end_date" to endDate?.toString(),
            "book" to book, "type" to type, "category" to category, "tag" to tag, "account" to account,
            "keyword" to keyword, "min_amount" to minAmount, "max_amount" to maxAmount, "ids" to ids,
            "include_excluded" to includeExcluded, "sort" to sort, "limit" to limit, "offset" to offset,
        ), inspectEnvelope = pagination::inspect)
        val bills = data.items("bills").map { it.queryBill(exact, protectTags) }
        pagination.page(bills, offset)
    }

    suspend fun queryAllBills(query: BillQuery = BillQuery()) = buildList {
        var offset = query.offset
        var total: Int? = null
        while (true) {
            val page = queryBills(query.copy(offset = offset))
            if (total != null && page.total != null && page.total != total) invalidResponse()
            if (total == null) total = page.total
            addAll(page.bills)
            if (!page.truncated) {
                // 中间页声明了总数时，末页省略总数也不能把缺页当作查完。
                if (total != null && query.offset == 0 && map { it.remoteId }.toSet().size != total) invalidResponse()
                break
            }
            if (size > 1_000_000) invalidResponse()
            offset = page.nextOffset ?: invalidResponse()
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
            Debt(it.str("id"), it.str("account", "name"), it.str("type"), it.requiredMoney("amount"), it.optionalMoney("remaining", "balance"))
        }

    suspend fun listReimbursements(book: String? = null) =
        http.callTool("list_reimbursements", args("book" to book)).items("reimbursements").map {
            Reimbursement(it.str("bill_id", "id"), it.requiredMoney("amount"), it.str("status"), it.str("remark"))
        }

    suspend fun listInvestments(book: String? = null) =
        http.callTool("list_investments", args("book" to book)).items("investments").map {
            Investment(it.str("id"), it.str("name"), it.requiredMoney("balance", "amount"), it.optionalMoney("profit"))
        }

    suspend fun queryInvestmentRecords(account: String, period: Period) =
        http.callTool("query_investment_records", period.params("account" to account)).items("investments").map {
            InvestmentRecord(it.str("id"), it.date(), it.str("type"), it.number("amount"))
        }

    private fun JsonElement.overview(comparison: Boolean = false): Overview {
        // 部分一木版本的周期对比只提供支出。保留缺失标记，不能向模型报告虚构的零收入。
        val out = optionalMoney("expense", "total_expense")
        val incoming = optionalMoney("income", "total_income")
        if (out == null && incoming == null || !comparison && (out == null || incoming == null)) invalidResponse()
        val expense = out ?: 0.0
        val income = incoming ?: 0.0
        val balance = optionalMoney("balance", "net") ?: (income.toBigDecimal() - expense.toBigDecimal()).toDouble()
        if (!balance.isFinite()) invalidResponse()
        return Overview(expense, income, balance, billCount(), out != null, incoming != null)
    }

    suspend fun getOverview(period: Period) = http.callTool("get_overview", period.params()).overview()

    private suspend fun stats(method: String, params: JsonObject, field: String) =
        http.callTool(method, params).items("stats", field).map {
            val amount = it.optionalMoney("amount", "total")
            val expense = it.optionalMoney("expense", "total_expense")
            val income = it.optionalMoney("income", "total_income")
            val name = it.str("name", "category", "tag", "date", "period", "time", "day", "week", "month")
            if (name.isBlank() || amount == null && expense == null && income == null) invalidResponse()
            Stat(name, amount ?: 0.0, it.billCount(), expense, income, amount != null)
        }

    suspend fun getCategoryStats(period: Period, type: String = "expense") =
        stats("get_category_stats", period.params("type" to type), "categories")

    suspend fun getTimeStats(period: Period, granularity: String = "day") =
        stats("get_time_stats", period.params("granularity" to granularity), "periods")

    suspend fun getTagStats(period: Period) = stats("get_tag_stats", period.params(), "tags")

    suspend fun getBudget(month: YearMonth, book: String? = null) =
        http.callTool("get_budget", args("month" to month.toString(), "book" to book)).run {
            val total = requiredMoney("total", "budget")
            val spent = requiredMoney("spent", "used")
            val remaining = optionalMoney("remaining") ?: (total.toBigDecimal() - spent.toBigDecimal()).toDouble()
            if (!remaining.isFinite()) invalidResponse()
            Budget(total, spent, remaining)
        }

    suspend fun comparePeriods(current: Period, previous: Period): Comparison {
        val result = http.callTool("compare_periods", args("current" to current.params(), "previous" to previous.params()))
        return Comparison(
            result.field("current", "period_a")?.overview(comparison = true) ?: invalidResponse(),
            result.field("previous", "period_b")?.overview(comparison = true) ?: invalidResponse(),
        )
    }

    suspend fun getUpcoming(days: Int = 7, book: String? = null) =
        http.callTool("get_upcoming", args("days" to days, "book" to book)).items("upcoming", "events").map {
            Upcoming(it.str("name", "title"), it.date(), it.optionalMoney("amount"), it.str("type"))
        }

    suspend fun listWriteLog(limit: Int = 50): List<WriteLog> {
        require(limit in 1..50)
        return http.callTool("list_write_log", args("limit" to limit)).items("logs", "write_logs").map {
            WriteLog(it.str("write_log_id", "id"), it.str("action"), http.redact(it.str("summary")), it.flag("undone"), it.date())
        }
    }
}

/** 分页只读取响应包装层，绝不从账单正文、标签和备注推断完整性。 */
private class BillPagination(private val exact: Boolean) {
    private var more: Boolean? = null
    private var cursor: Int? = null
    private var total: Int? = null

    private var rows: JsonElement? = null

    fun inspect(envelope: JsonObject) {
        if (exact) {
            // 同一信封不能同时声明两份不同的账单集合。只检查与 items("bills") 相同的结果层。
            for (key in listOf("bills", "items", "list", "data", "records")) {
                val value = envelope[key]?.takeUnless { it.isJsonNull } ?: continue
                if (key == "data" && value.isJsonObject) continue
                if (!value.isJsonArray || rows != null && rows != value) invalidResponse()
                rows = value
            }
        }
        read(envelope, depth = 0)
    }

    private fun read(fields: JsonObject, depth: Int) {
        if (depth >= 12) invalidResponse()
        fun <T> agree(old: T?, value: T): T {
            if (old != null && old != value) invalidResponse()
            return value
        }
        for ((key, item) in fields.entrySet()) {
            fun text() = item.takeIf { it.isJsonPrimitive }?.asString ?: invalidResponse()
            fun count() = text().toIntOrNull()?.takeIf { it >= 0 } ?: invalidResponse()
            when (McpJsonRpc.fieldKey(key)) {
                // 分页可以在 meta.pagination 等多层信封中，沿已知元数据字段合并证据。
                // 不遍历 bills/items 等业务数据，以免把账单自带的 total 当作总笔数。
                "pagination", "pageinfo", "paging", "pager", "meta", "metadata" -> if (!item.isJsonNull) {
                    if (!item.isJsonObject) invalidResponse()
                    read(item.asJsonObject, depth + 1)
                }
                "page" -> if (item.isJsonObject) read(item.asJsonObject, depth + 1)
                "truncated", "hasmore" -> more = agree(more, when (text().lowercase()) {
                    "true", "1", "是" -> true
                    "false", "0", "否" -> false
                    else -> invalidResponse()
                })
                "nextoffset" -> if (!item.isJsonNull) cursor = agree(cursor, count())
                "total", "totalcount" -> if (!item.isJsonNull) total = agree(total, count())
            }
        }
    }

    fun page(bills: List<ExternalBillModel>, offset: Int): BillPage {
        val end = offset.toLong() + bills.size
        val expected = total
        val remaining = expected?.let { it > end }
        if (remaining != null && more != null && more != remaining) invalidResponse()
        if (expected != null && bills.isNotEmpty() && expected < end) invalidResponse()
        val truncated = more ?: remaining ?: (cursor != null)
        if (!truncated) return BillPage(bills, false, null, expected)
        val next = cursor ?: end.takeIf { it <= Int.MAX_VALUE }?.toInt() ?: invalidResponse()
        if (next <= offset || bills.isEmpty() || expected != null && next >= expected) invalidResponse()
        return BillPage(bills, true, next, expected)
    }
}


/** fingerprint 用于导入判重，不含分类、标签等编辑字段。版本核对必须包含这些字段。 */
internal fun ExternalBillModel.sameVersion(other: ExternalBillModel): Boolean =
    remoteId == other.remoteId && type == other.type && time == other.time && money == other.money &&
        bookName == other.bookName && category == other.category && subCategory == other.subCategory &&
        account == other.account && toAccount == other.toAccount && remark == other.remark &&
        fee == other.fee && isExcluded == other.isExcluded && isReimburse == other.isReimburse &&
        refundedAmount == other.refundedAmount && tagNames().toSet() == other.tagNames().toSet()
