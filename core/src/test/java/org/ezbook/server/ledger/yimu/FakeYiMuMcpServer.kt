package org.ezbook.server.ledger.yimu

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.ezbook.server.db.model.ExternalBillModel
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

internal class FakeYiMuMcpServer : Closeable {
    companion object {
        const val SECRET = "private.YIMU-test-token_897"
        val tools = listOf(
            "list_books", "list_categories", "list_accounts", "list_tags",
            "query_bills", "query_account_flow", "list_debts", "list_reimbursements", "list_investments",
            "query_investment_records", "get_overview", "get_category_stats", "get_time_stats", "get_tag_stats",
            "get_budget", "compare_periods", "get_upcoming", "add_bill", "add_bills", "add_transfer", "update_bill",
            "set_bill_tags", "delete_bill", "list_write_log", "undo_write",
        )
    }

    val server = MockWebServer()
    val calls = CopyOnWriteArrayList<Pair<String, JsonObject>>()
    val methods = CopyOnWriteArrayList<String>()
    val violations = CopyOnWriteArrayList<String>()
    val count = AtomicInteger()
    val maxConcurrent = AtomicInteger()
    private val current = AtomicInteger()
    @Volatile var respond: ((String, JsonObject) -> String?)? = null
    // 旧退款夹具可分别指定权威原单和下一次写入的回执，不让回读提前消费写入故障。
    @Volatile var refundOrigin: ExternalBillModel? = null
    var nextToolResponse: String? = null
    var rejectUndo = false
    var brokenCatalog = false
    var redirect = false
    var failWrite = false
    var wrapSse = true
    var stallPage = false
    var delayWrite = false
    var availableTools = tools

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Authorization") != "Bearer $SECRET") {
                    return MockResponse().setResponseCode(401).setBody("invalid Bearer $SECRET")
                }
                if (redirect) return MockResponse().setResponseCode(302).setHeader("Location", server.url("/stolen"))
                val rpc = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                val method = rpc["method"].asString
                methods.add(method)
                if (rpc.str("jsonrpc") != "2.0" || request.method != "POST" || request.path != "/mcp" ||
                    request.getHeader("Content-Type")?.startsWith("application/json") != true ||
                    request.getHeader("Accept") != "application/json, text/event-stream") violations.add("headers")
                if (method != "initialize" && request.getHeader("Mcp-Session-Id") != "session-1") violations.add("session")
                if (method == "notifications/initialized") {
                    if (rpc.has("id")) violations.add("notification id")
                    return MockResponse().setResponseCode(202)
                }
                val params = rpc.getAsJsonObject("params")
                val result = when (method) {
                    "initialize" -> args("protocolVersion" to "2025-06-18")
                    "ping" -> JsonObject()
                    "tools/list" -> args("tools" to availableTools.map { args("name" to it) })
                    "tools/call" -> {
                        val name = params["name"].asString
                        val arguments = params.getAsJsonObject("arguments")
                        calls.add(name to arguments)
                        val error = (rejectUndo && name == "undo_write") || (brokenCatalog && name == "list_tags") ||
                            (failWrite && name == "add_bill")
                        val original = refundOrigin?.takeIf {
                            name == "query_bills" && arguments["ids"]?.asJsonArray?.singleOrNull()?.asString == it.remoteId
                        }
                        val data = when {
                            original != null -> original.queryResponse()
                            error -> args("message" to if (name == "undo_write") "账单已手动修改，拒绝撤销" else "拒绝写入",
                                "remark" to "已手动修改拒绝撤销 Bearer $SECRET").toString()
                            else -> nextToolResponse?.also { nextToolResponse = null } ?: respond?.invoke(name, arguments)
                                ?: response(name, arguments)
                        }
                        args("isError" to error, "content" to listOf(args("type" to "text", "text" to data)))
                    }
                    else -> return MockResponse().setResponseCode(400)
                }
                val json = args("jsonrpc" to "2.0", "id" to rpc["id"], "result" to result).toString()
                val response = MockResponse()
                if (method == "initialize") response.setHeader("Mcp-Session-Id", "session-1")
                return if (wrapSse && method != "initialize") response.setHeader("Content-Type", "text/event-stream")
                    .setBody("event: message\ndata: $json\n\n")
                else response.setHeader("Content-Type", "application/json").setBody(json)
            }
        }
        server.start()
    }

    fun config() = YiMuMcpConfig(server.url("/mcp").toString(), SECRET, enabled = true)
    fun last(name: String) = calls.last { it.first == name }.second
    override fun close() {
        server.shutdown()
        check(violations.isEmpty()) { violations.toString() }
    }

    private fun response(name: String, params: JsonObject) = when (name) {
        "list_books" -> """{"books":[{"name":"副账本","id":9},{"name":"家庭","id":10,"is_default":true}]}"""
        "list_categories" -> """{"expense":[{"name":"餐饮","id":1,"sub_categories":[{"name":"早餐","id":2}]}],"income":["工资"]}"""
        "list_accounts" -> """{"accounts":[{"name":"钱包"},{"type":"credit_card","name":"信用卡","credit_limit":2000,"bill_day":7},{"type":"borrower","name":"小张"},{"type":"creditor","name":"小赵"}]}"""
        "list_tags" -> """{"tags":[{"name":"早餐","group":"日常"},{"name":"交通","tags":["地铁"]}]}"""
        "query_bills" -> {
            val offset = params.get("offset").asInt
            val end = minOf(1021, offset + params.get("limit").asInt)
            args("data" to (offset until end).map {
                args("bill_id" to it, "amount" to 15.6, "type" to "expense", "account" to "零钱",
                    "time" to "2026-01-02 06:05", "tags" to listOf("早餐"), "is_excluded" to true)
            }, "truncated" to (end < 1021), "next_offset" to if (stallPage) offset else end).toString()
        }
        "list_write_log" -> """{"logs":[{"write_log_id":"L1","action":"add_bill"}]}"""
        "undo_write" -> """{"success":true}"""
        "get_overview" -> """{"expense":15,"income":18,"balance":3}"""
        "compare_periods" -> """{"current":{"expense":5},"previous":{"expense":10}}"""
        "get_budget" -> """{"total":200,"spent":27}"""
        "query_account_flow", "list_reimbursements", "list_investments", "list_debts", "query_investment_records",
        "get_category_stats", "get_time_stats", "get_tag_stats", "get_upcoming" -> """[{"id":"1","name":"A","amount":18}]"""
        else -> {
            val active = current.incrementAndGet()
            maxConcurrent.updateAndGet { maxOf(it, active) }
            if (delayWrite) Thread.sleep(40)
            val n = count.incrementAndGet()
            current.decrementAndGet()
            args("write_log_id" to "L$n",
                "bill_id" to if (name == "set_bill_tags" || name == "add_bills") null else params.str("id").ifBlank { "R$n" },
                "bill_ids" to when (name) {
                    "add_bills" -> params.items("bills").indices.map { "B${it + 1}" }
                    "set_bill_tags" -> params["ids"]
                    else -> null
                },
                "summary" to "金额 15.6 Bearer $SECRET", "before" to args("auth" to SECRET),
                "after" to args("remark" to "Bearer $SECRET", "amount" to 15.6)).toString()
        }
    }
}

/** 导入已知来源的测试夹具。生产换绑必须使用已确认配置，不能按模拟账单编号反推。 */
internal suspend fun YiMuMcpConfig.seedBinding() {
    org.ezbook.server.db.Db.get().settingDao().set(LedgerBinding.KEY, bindingLabel())
}

internal fun ExternalBillModel.queryResponse() = args("bills" to listOf(args(
    "bill_id" to remoteId, "book" to bookName, "category" to category, "sub_category" to subCategory,
    "amount" to money, "fee" to fee, "refunded_amount" to refundedAmount, "type" to type, "time" to time,
    "account" to account, "to_account" to toAccount, "is_excluded" to isExcluded, "is_reimburse" to isReimburse,
    "tags" to tagNames(), "remark" to remark,
))).toString()
