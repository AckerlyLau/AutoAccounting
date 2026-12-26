package org.ezbook.server.ledger.yimu

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.ledger.mcp.invalidResponse
import org.ezbook.server.ledger.mcp.jsonBool
import org.ezbook.server.ledger.mcp.jsonInt

/** 写入只信任工具主结果和明确的账单字段，不从展示摘要或备注中提取凭据。 */
internal class YiMuWriteTarget(
    private val params: JsonObject,
    private val action: String,
    private val undoId: String? = null,
) {
    companion object {
        fun verifier(params: JsonObject, action: String = "update_bill"): (JsonObject) -> Unit =
            { YiMuWriteTarget(params, action).check(it) }

        fun undoVerifier(logId: String, remoteIds: Set<String>) =
            YiMuWriteTarget(args("ids" to remoteIds), "undo_write", logId)::check

        // 只有主结果可以确认撤销，外层 MCP 调用成功不能替代。
        fun confirmsUndo(data: JsonElement, logId: String, count: Int): Boolean =
            data.str("undone_write_log_id", "undoneWriteLogId") == logId ||
                data.str("status").lowercase() in McpJsonRpc.completed ||
                listOf("success", "ok", "undone").any { jsonBool(data.field(it)) == true } ||
                jsonInt(data.field("undone_count", "undoneCount", "success_count", "successCount", "undone")) in setOf(1, count)

        private val billKeys = setOf("billid", "remoteid", "remotebillid", "targetbillid", "targetid", "updatedid", "deletedid")
        private val lists = billKeys.mapTo(mutableSetOf("ids")) { it + "s" }
    }

    private fun strings(key: String) = params[key]?.asJsonArray?.map { it.asString }.orEmpty()
    val targets = if (params.has("id")) setOf(params.str("id")) else strings("ids").toSet()
    private val count = if (action == "add_bills") params.items("bills").size else targets.size.coerceAtLeast(1)
    private val operation = when (action) {
        "delete_bill" -> "deleted"
        "update_bill", "set_bill_tags" -> "updated"
        "undo_write" -> "undone"
        else -> "added"
    }
    var remoteIds = targets.toList()
        private set
    var writeLogId = ""
        private set

    fun check(root: JsonObject) {
        val parts = McpJsonRpc.envelopes(root)
        val groups = parts.flatMap { listOfNotNull(it["results"], it["data"], it["bills"]) }
            .filter { it.isJsonArray }.map { it.asJsonArray }
        val rows = groups.flatten().filter { it.isJsonObject }.flatMap { McpJsonRpc.envelopes(it.asJsonObject) }
        val logs = parts.flatMap { listOfNotNull(it.field("write_log_id"), it.field("writeLogId")) }
            .map { it.id() }.distinct()
        if (logs.size > 1) invalidResponse()
        writeLogId = logs.singleOrNull().orEmpty()

        // 先核对目标，避免把针对别的账单的 NOT_FOUND 用来解除当前关联。
        if (targets.isNotEmpty()) for (obj in parts + rows) {
            obj.billId()?.let { if (it !in targets) mismatch() }
            for (ids in obj.idLists()) if (ids.size != targets.size || ids.toSet() != targets) mismatch()
            if (action == "set_bill_tags") checkTags(obj.field("after"))
        }
        checkOutcome(root, parts, rows)
        if (operation != "added") return

        val ids = parts.flatMap { it.idLists() }.toMutableList()
        for (group in groups) {
            val values = group.mapNotNull { row ->
                if (!row.isJsonObject) return@mapNotNull row.id()
                val nested = row.field("data")?.takeIf { it.isJsonObject }
                row.asJsonObject.billId() ?: nested?.asJsonObject?.billId() ?: row.field("id")?.id()
            }
            if (values.isNotEmpty()) ids.add(values)
        }
        for (part in parts) part.billId()?.let { ids.add(listOf(it)) }
        if (ids.isEmpty() && count == 1) {
            parts.lastOrNull { it.has("id") && !it.has("jsonrpc") }?.field("id")?.let { ids.add(listOf(it.id())) }
        }
        remoteIds = ids.firstOrNull() ?: return // 只有撤销号时保留待核对的撤销入口。
        if (ids.any { it != remoteIds } || remoteIds.size != count || remoteIds.distinct().size != count ||
            remoteIds.any(String::isBlank)) unclear()
    }

    private fun checkOutcome(root: JsonObject, parts: List<JsonObject>, rows: List<JsonObject>) {
        val all = parts + rows
        var rejected = all.any(McpJsonRpc::isRejected)
        var success = false
        for ((index, obj) in all.withIndex()) {
            val expected = if (index < parts.size) count else 1
            val status = obj.str("status").lowercase()
            if (status in setOf("pending", "unconfirmed", "processing") || jsonInt(obj["code"]) == -32603) invalidResponse()
            if (status in McpJsonRpc.completed) success = true
            for ((name, value) in obj.entrySet()) {
                val key = McpJsonRpc.fieldKey(name)
                when (key) {
                    "pending", "unconfirmed", "needsreview" -> if (jsonBool(value) != false) invalidResponse()
                    "failedcount", "failurecount", "errorcount" -> if (jsonInt(value) != 0) invalidResponse()
                    "undonewritelogid" -> if (undoId != null && value.id() != undoId) mismatch() else success = true
                    "success", "ok", "committed", "applied", operation, operation + "count", "successcount" -> {
                        val n = jsonInt(value)
                        val counted = key.endsWith("count") || key == operation && n != null
                        val ok = if (counted) confirmedCount(n, expected) else jsonBool(value) ?: invalidResponse()
                        if (ok) success = true else rejected = true
                    }
                }
            }
        }
        if (!rejected) return
        val receipt = writeLogId.isNotEmpty() || rows.any { it.field("write_log_id", "writeLogId") != null }
        McpJsonRpc.toolFailure(root, writing = true, parts = all, conflict = success || receipt)
    }

    // 批量操作按实际笔数确认，撤销也可以按一条写入日志计数。
    private fun confirmedCount(n: Int?, expected: Int): Boolean = when {
        n == expected || n == 1 && undoId != null -> true
        n == 0 -> false
        else -> invalidResponse()
    }

    private fun checkTags(after: JsonElement?) {
        if (after?.field("tags") == null) return
        val actual = after.bill().tagNames()
        if (!actual.containsAll(strings("add")) || strings("remove").any { it in actual }) mismatch()
    }

    private fun JsonObject.billId(): String? {
        val ids = entrySet().filter { McpJsonRpc.fieldKey(it.key) in billKeys && !it.value.isJsonNull }
            .map { it.value.id() }.toMutableSet()
        for (name in listOf("after", "bill")) {
            field(name)?.field("bill_id", "billId", "remote_id", "remoteId", "id")?.let { ids.add(it.id()) }
        }
        if (ids.size > 1) mismatch()
        return ids.singleOrNull()
    }

    private fun JsonObject.idLists() = entrySet().filter { McpJsonRpc.fieldKey(it.key) in lists }.map {
        if (!it.value.isJsonArray) unclear()
        it.value.asJsonArray.map { value -> value.id() }
    }

    private fun JsonElement.id() = takeIf { it.isJsonPrimitive && !it.asJsonPrimitive.isBoolean }?.asString?.trim() ?: unclear()
    private fun mismatch(): Nothing {
        val failure = McpException.ToolFailure.TARGET_MISMATCH
        throw McpException(McpException.Kind.TOOL, failure.message, toolFailure = failure)
    }
    private fun unclear(): Nothing = throw McpException(McpException.Kind.AUDIT, "一木写入凭证异常，请先核对写入记录")
}
