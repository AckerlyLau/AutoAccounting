package org.ezbook.server.ledger.yimu

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpJsonRpc

/**
 * 在拆开工具回执前核对整份响应。日志编号不能证明操作成功，外层成功也不能覆盖明细拒绝。
 * 顶层通用 id 可能是日志编号，只在账单对象或快照内将它视为账单编号。
 */
internal class YiMuWriteTarget private constructor(
    private val expected: Set<String>,
    private val applied: String,
    private val tags: Set<String>?,
    private val undoId: String? = null,
) {
    companion object {
        fun verifier(
            params: JsonObject, action: String = "update_bill", tags: List<String>? = null,
        ): ((JsonObject) -> Unit)? {
            val ids = when {
                params.has("id") -> setOf(params.str("id"))
                params.has("ids") -> params.items("ids").map { it.asString }.toSet()
                else -> return null // 新增的远端编号尚未知，由新增回执校验负责。
            }
            val applied = if (action == "delete_bill") "deleted" else "updated"
            val desired = tags?.takeIf { action == "set_bill_tags" }?.toSet()
            return { YiMuWriteTarget(ids, applied, desired).check(it) }
        }

        fun undoVerifier(logId: String, remoteIds: Set<String>): (JsonObject) -> Unit =
            { YiMuWriteTarget(remoteIds, "undone", null, logId).check(it) }

        private val snapshots = setOf("before", "after", "beforesummary", "aftersummary")
        private val targets = setOf("remote", "target", "updated", "deleted")
        private val rowArrays = setOf("results", "data", "bills", "items", "records", "rows")
        private val positive = setOf("true", "yes", "是")
        private val negative = setOf("false", "no", "")
    }

    private var accepted = false
    private var rejected = false

    private fun check(root: JsonObject) {
        visit(root, 0)
        // 声明互相矛盾时禁止以「已删除」为由清账，即使其中一条消息声称找不到原单。
        if (rejected && accepted) mismatch()
        if (rejected) McpJsonRpc.toolFailure(root)
    }

    private fun mismatch(): Nothing = McpJsonRpc.toolFailure(McpException.ToolFailure.TARGET_MISMATCH)

    private fun id(value: JsonElement): String {
        if (!value.isJsonPrimitive || value.asJsonPrimitive.isBoolean) mismatch()
        return value.asString.trim()
    }

    private fun outcome(key: String, field: JsonElement, count: Int) {
        val text = if (field.isJsonPrimitive) field.asString.trim().lowercase() else ""
        val number = text.toDoubleOrNull()
        val success = when (key) {
            // 字符串状态与布尔标志具有同样的约束，未识别的中间状态不能支撑本地清理。
            "status" -> if (text == applied) true else McpJsonRpc.statusOutcome(text) ?: mismatch()
            "success", "ok" -> text in positive || number == 1.0
            applied -> text in positive || number == count.toDouble()
            applied + "count", "successcount" -> number == count.toDouble()
            "failedcount", "failurecount", "errorcount" -> {
                if (number != 0.0) rejected = true
                return
            }
            "failed", "errors", "failures" -> {
                if (field.isJsonArray && field.asJsonArray.size() != 0 || field.isJsonObject ||
                    field.isJsonPrimitive && text !in negative && number != 0.0) rejected = true
                return
            }
            else -> return
        }
        if (success) accepted = true else rejected = true
    }

    private fun isTarget(key: String) = key.endsWith("billid") || key.endsWith("id") && key.dropLast(2) in targets

    private fun visit(
        node: JsonElement, depth: Int, row: Boolean = false, bill: Boolean = false, snapshot: String? = null,
    ) {
        if (depth > 16) mismatch()
        if (node.isJsonArray) {
            node.asJsonArray.forEach { visit(it, depth + 1, row, bill, snapshot) }
            return
        }
        if (node.isJsonPrimitive && node.asJsonPrimitive.isString) {
            val text = node.asString.trim()
            if (text.startsWith("{") || text.startsWith("[")) {
                val json = runCatching { JsonParser.parseString(text) }.getOrNull() ?: mismatch()
                visit(json, depth + 1, row, bill, snapshot)
            }
            return
        }
        if (!node.isJsonObject) return
        val obj = node.asJsonObject
        if (snapshot == null && McpJsonRpc.isRejected(obj)) rejected = true
        if (tags != null && snapshot == "after" && obj.has("tags") && obj.bill().tagNames().toSet() != tags) mismatch()
        for ((name, field) in obj.entrySet()) {
            val key = McpJsonRpc.fieldKey(name)
            if (snapshot == null) outcome(key, field, if (row || undoId != null) 1 else expected.size)
            // MCP content 是文本分块。只有实际明细数组中的计数才针对单笔。
            val childRow = row || field.isJsonArray && key in rowArrays
            when {
                key == "undonewritelogid" && undoId != null -> if (id(field) != undoId) mismatch()
                isTarget(key) || bill && key == "id" -> if (expected.isNotEmpty() && id(field) !in expected) mismatch()
                key == "ids" || key.endsWith("s") && isTarget(key.dropLast(1)) -> {
                    if (expected.isEmpty()) continue
                    if (!field.isJsonArray) mismatch()
                    val ids = field.asJsonArray.map(::id)
                    if (ids.size != expected.size || ids.toSet() != expected) mismatch()
                }
                key in snapshots -> visit(field, depth + 1, row, true, key.removeSuffix("summary"))
                key == "bill" || key == "bills" -> visit(field, depth + 1, childRow, true, snapshot)
                key in McpJsonRpc.responseFields -> visit(field, depth + 1, childRow, bill, snapshot)
            }
        }
    }
}
