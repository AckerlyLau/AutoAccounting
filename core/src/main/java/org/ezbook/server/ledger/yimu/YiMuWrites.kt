package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpHttpClient
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.ledger.mcp.invalidResponse

/** 一木按写入顺序维护撤销日志。跨客户端、跨账本共用写锁，网络等待不持有数据库事务。 */
abstract class YiMuWrites internal constructor(
    private val transport: McpHttpClient,
    private val isCurrent: (suspend () -> Boolean)?,
) {
    internal companion object {
        private val lock = Mutex()

        // MCP 和 URI 共用这把锁。切换至 URI 或重新保存时，必须先核对上一次未完成的回执。
        suspend fun <T> guardedWrite(localBillId: Long, block: suspend () -> T): T = lock.withLock {
            if (localBillId > 0 && Db.get().mcpWriteAuditDao().hasUnconfirmedAdd(localBillId)) {
                throw McpException(McpException.Kind.AUDIT, "已有待核对的一木写入，请先查看撤销记录")
            }
            block()
        }
    }

    suspend fun addBill(bill: BillInput, localBillId: Long = 0) =
        write("add_bill", bill.params(), localBillId)

    suspend fun addBills(bills: List<BillInput>, localBillId: Long = 0): WriteResult {
        require(bills.size in 1..50)
        return write("add_bills", args("bills" to bills.map { it.params() }, "create_tags" to true), localBillId)
    }

    suspend fun addTransfer(
        fromAccount: String, toAccount: String, amount: Double, fee: Double, time: Long, remark: String,
        localBillId: Long = 0, bookName: String = "", repayment: Boolean = false,
    ) = write("add_transfer", args(
        "from_account" to fromAccount, "to_account" to toAccount, "amount" to amount, "fee" to fee,
        "time" to minute(time), "remark" to remark,
    ), localBillId, bookName, repayment)

    suspend fun updateBill(id: String, patch: BillPatch, localBillId: Long = 0): WriteResult {
        val params = with(patch) {
            args(
                "id" to id, "type" to type, "amount" to amount, "time" to time?.let(::minute),
                "category" to category, "sub_category" to subCategory, "account" to account, "book" to book,
                "remark" to remark, "is_excluded" to excluded, "is_reimburse" to reimburse,
            )
        }
        require(id.isNotBlank() && params.size() > 1)
        return write("update_bill", params, localBillId)
    }

    suspend fun setBillTags(
        ids: List<String>, add: List<String> = emptyList(), remove: List<String> = emptyList(),
        createTags: Boolean = true, localBillId: Long = 0,
    ): WriteResult {
        require(ids.size in 1..100 && ids.none(String::isBlank))
        require(add.isNotEmpty() || remove.isNotEmpty())
        return write("set_bill_tags", args(
            "ids" to ids, "add" to add, "remove" to remove, "create_tags" to createTags,
        ), localBillId)
    }

    suspend fun deleteBill(id: String, localBillId: Long = 0): WriteResult {
        require(id.isNotBlank())
        return write("delete_bill", args("id" to id), localBillId)
    }

    /** 成功 ID 数组与明细可能同时出现。任意一项被拒绝或两者不一致时只保留整批撤销凭证。 */
    private fun receiptIds(data: JsonElement, params: JsonObject): List<String> {
        fun id(value: JsonElement?): String {
            if (value == null || !value.isJsonPrimitive || value.asJsonPrimitive.isBoolean) return ""
            return value.asString.trim().takeIf { transport.redact(it) == it }.orEmpty()
        }

        val arrays = listOf("bill_ids", "remoteIds", "ids", "bills", "results", "data")
            .mapNotNull { key -> data.field(key)?.takeIf { it.isJsonArray } }
        if (arrays.isNotEmpty()) {
            val groups = arrays.map { array ->
                array.asJsonArray.map { item ->
                    if (!item.isJsonObject) id(item) else {
                        val row = try {
                            McpJsonRpc.toolData(item.asJsonObject)
                        } catch (_: McpException) {
                            return emptyList()
                        }
                        id(row.field("bill_id", "remoteId", "remote_id", "id"))
                    }
                }
            }
            return groups.first().takeIf { ids -> groups.all { it == ids } }.orEmpty()
        }
        val returned = data.field("bill_id", "remoteId", "remote_id", "id")
            ?: data.field("after", "bill")?.field("bill_id", "remoteId", "remote_id", "id")
            ?: params.field("id")
        return if (returned != null) listOf(id(returned)) else params.field("ids")?.items()?.map(::id).orEmpty()
    }

    private fun result(data: JsonElement, params: JsonObject): WriteResult {
        val logId = data.field("write_log_id", "writeLogId")?.takeIf {
            it.isJsonPrimitive && !it.asJsonPrimitive.isBoolean
        }?.asString?.trim() ?: invalidResponse()
        if (logId.isBlank() || transport.redact(logId) != logId) invalidResponse()
        val ids = receiptIds(data, params)
        val summary = data.str("summary", "message").ifBlank {
            listOf(params.str("amount"), params.str("category"), params.str("remark")).filter(String::isNotBlank).joinToString(" ")
        }
        return WriteResult(
            logId, ids.firstOrNull().orEmpty(), transport.redact(summary),
            transport.auditJson(data.field("before", "before_summary")),
            transport.auditJson(data.field("after", "after_summary") ?: params), ids,
        )
    }

    // 发出写请求后，即使页面销毁也要完成本地审计；已提交的操作绝不因本地落库失败再次调起 URI。
    private suspend fun write(
        action: String, params: JsonObject, localBillId: Long, book: String = "", repayment: Boolean = false,
    ): WriteResult = guardedWrite(if (action.startsWith("add_")) localBillId else 0L) {
        withContext(NonCancellable) {
            val db = Db.get()
            val data = transport.callChecked(action, params, beforeSend = {
                // 写锁和握手都可能耗时。失效的本地版本不能发出，也不能按连接故障降级至 URI。
                if (isCurrent?.invoke() == false) {
                    throw McpException(McpException.Kind.AUDIT, "本地账单已变更，已取消本次写入")
                }
            })
            val result = result(data, params)
            val now = System.currentTimeMillis()
            val inputs = when (action) {
                "add_bills" -> params.items("bills")
                "add_bill", "add_transfer" -> listOf(params)
                else -> emptyList()
            }
            val ids = result.remoteIds
            val complete = ids.isNotEmpty() && ids.none(String::isBlank) &&
                ids.distinct().size == ids.size && (inputs.isEmpty() || ids.size == inputs.size)
            try {
                db.withTransaction {
                    // 已收到写入日志却缺少账单 ID 时，仅保留可撤销凭证，不猜测账单映射。
                    val count = if (complete) ids.size else 1
                    repeat(count) { index ->
                        val id = if (complete) ids[index] else ""
                        val input = inputs.getOrNull(index)
                        db.mcpWriteAuditDao().insert(McpWriteAuditModel(
                            writeLogId = result.writeLogId, remoteBillId = id, localBillId = localBillId,
                            action = action, summary = result.summary, beforeJson = result.beforeJson,
                            afterJson = if (complete && action == "add_bills" && input != null && data.field("after") == null)
                                transport.auditJson(input) else result.afterJson, createdAt = now,
                        ))
                        if (input != null && id.isNotBlank()) {
                            val row = input.bill()
                            val type = if (action != "add_transfer") row.type
                                else if (repayment || data.str("type") == "repayment") "repayment" else "transfer"
                            db.externalBillDao().upsert(row.copy(
                                remoteId = id, origin = "self_written", type = type, bookName = book.ifBlank { row.bookName },
                            ).withFingerprint())
                        }
                    }
                }
            } catch (_: Exception) {
                throw McpException(McpException.Kind.AUDIT, "一木已写入，本地记录保存失败，请核对后再操作")
            }
            if (!complete) {
                throw McpException(McpException.Kind.AUDIT, "一木未完整确认本次写入，请查看撤销记录并核对账单")
            }
            result
        }
    }

    suspend fun undoWrite(id: String) = undoWrites(listOf(id))

    internal suspend fun undoWrites(ids: List<String>) = lock.withLock {
        require(ids.isNotEmpty() && ids.none(String::isBlank))
        val db = Db.get()
        val audits = db.mcpWriteAuditDao()
        for (id in ids.asReversed().distinct()) {
            val rows = audits.forWrite(id)
            if (rows.isNotEmpty() && rows.all { it.undone }) continue
            withContext(NonCancellable) {
                val response = transport.callChecked("undo_write", args("id" to id)) { layer ->
                    // 即使同时返回日志 ID 或 success=true，显式的撤销拒绝也优先。
                    if (layer.has("undone") && !layer.flag("undone")) McpJsonRpc.toolFailure(layer.toString())
                    if (layer.has("undone_write_log_id") && layer.str("undone_write_log_id") != id) invalidResponse()
                }
                val confirmed = response.flag("undone", "success", "ok") ||
                    response.str("status").lowercase() in setOf("ok", "undone", "success") ||
                    response.str("undone_write_log_id") == id
                if (!confirmed) invalidResponse()
                db.withTransaction {
                    audits.markUndone(id)
                    for (row in rows) {
                        if (row.action.startsWith("add_") && row.remoteBillId.isNotEmpty()) {
                            db.externalBillDao().delete("yimu_mcp", row.remoteBillId)
                        }
                    }
                }
            }
        }
    }
}
