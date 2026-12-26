package org.ezbook.server.ledger.yimu

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpFlag
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.ledger.mcp.mcpFlag

/**
 * 在拆开工具回执前核对整份响应。日志编号不能证明操作成功，外层成功也不能覆盖明细拒绝。
 * 编辑、删除、撤销的目标由请求确定；新增的目标从同一次遍历中逐项归并。
 * 操作对象的通用 id 是后备值，账单对象或账单快照中的 id 则直接标识账单。
 */
internal class YiMuWriteTarget private constructor(
    private val expected: Set<String>,
    private val applied: String,
    private val count: Int,
    private val add: Set<String> = emptySet(),
    private val remove: Set<String> = emptySet(),
    private val undoId: String? = null,
) {
    companion object {
        private fun unclear(): Nothing =
            throw McpException(McpException.Kind.AUDIT, "一木写入凭证异常，请先核对写入记录")

        fun verifier(params: JsonObject, action: String = "update_bill"): (JsonObject) -> Unit =
            { forWrite(params, action).check(it) }

        fun forWrite(params: JsonObject, action: String): YiMuWriteTarget {
            fun strings(name: String) = params[name]?.takeIf { it.isJsonArray }?.asJsonArray
                ?.map { it.asString }?.toSet().orEmpty()
            val ids = if (params.has("id")) setOf(params.str("id")) else strings("ids")
            val applied = when (action) {
                "delete_bill" -> "deleted"
                "update_bill", "set_bill_tags" -> "updated"
                else -> "added"
            }
            val count = if (action == "add_bills") params.items("bills").size else ids.size.coerceAtLeast(1)
            return YiMuWriteTarget(ids, applied, count, strings("add"), strings("remove"))
        }

        fun undoVerifier(logId: String, remoteIds: Set<String>): (JsonObject) -> Unit =
            { YiMuWriteTarget(remoteIds, "undone", remoteIds.size.coerceAtLeast(1), undoId = logId).check(it) }

        // 整份信封可否决撤销，但仍须由拆包后的工具主结果确认。行、摘要和外层调用成功都不能替代。
        fun confirmsUndo(data: JsonElement, logId: String, count: Int): Boolean =
            data.isJsonObject && data.asJsonObject.entrySet().any { (name, value) ->
                when (val key = McpJsonRpc.fieldKey(name)) {
                    "undonewritelogid" -> value.isJsonPrimitive && value.asString.trim() == logId
                    "status" -> value.isJsonPrimitive && value.asString.trim().lowercase() in setOf("ok", "undone", "success")
                    "success", "ok", "undone", "undonecount", "successcount" ->
                        operationFlag(key, value, count, undo = true) == McpFlag.YES
                    else -> false
                }
            }

        private fun operationFlag(key: String, field: JsonElement, count: Int, undo: Boolean): McpFlag =
            if (key == "success" || key == "ok") field.mcpFlag()
            else field.mcpFlag(count, countOnly = key.endsWith("count"), singleLog = undo)

        private val billKeys = setOf("billid", "remoteid", "remotebillid", "targetbillid", "targetid")
        private val billLists = billKeys.mapTo(mutableSetOf("ids")) { it + "s" }
        private val payloads = setOf("structuredcontent", "result", "payload", "bill", "after")
        private val receiptKeys = setOf("writelogid", "writelogids", "undonewritelogid")
        private val targets = setOf("remote", "target", "updated", "deleted")
        private val rowArrays = setOf("results", "data", "bills", "items", "records", "rows")
    }

    // 主结果可以给出目标。成功明细与写后摘要只能核对它。错误描述、旧快照不提供新增证据。
    // 子容器只能保留或降低上层的权限，不能把摘要里的 data 或 bill 重新当成主结果。
    private enum class Role { RESULT, CHECK, OTHER }

    private data class Scope(
        val role: Role = Role.RESULT,
        val row: Boolean = false,
        val current: AddedBill? = null,
        val bill: Boolean = false,
        val snapshot: String? = null,
    ) {
        fun child(key: String): Scope? {
            val next = when (key) {
                "successes", "aftersummary" -> if (role == Role.RESULT) Role.CHECK else role
                in payloads, in rowArrays -> role
                "before", "beforesummary", in McpJsonRpc.responseFields -> Role.OTHER
                else -> return null
            }
            return when (key) {
                "before", "beforesummary" -> copy(role = next, bill = true, snapshot = "before")
                "after", "aftersummary" -> copy(role = next, bill = true, snapshot = "after")
                "bill", "bills" -> copy(role = next, bill = true)
                "successes" -> copy(role = next, bill = false)
                else -> copy(role = next)
            }
        }
    }

    private class Outcome {
        var accepted = false
        var rejected = false
        var receipt = false
        val vetoes = mutableMapOf<String, McpFlag>()
    }

    // 一次响应中，每个请求位置只允许有一个新增目标。通用 id 仅在没有账单编号时作后备。
    private class AddedBill {
        val outcome = Outcome()
        private val explicit = mutableSetOf<String>()
        private val fallback = mutableSetOf<String>()
        var checkId: String? = null
            private set
        var refusalKnown = false

        fun record(value: String, role: Role, generic: Boolean = false) {
            when (role) {
                Role.RESULT -> if (generic) fallback.add(value) else explicit.add(value)
                Role.CHECK -> if (!generic) {
                    if (value.isBlank() || checkId != null && checkId != value) unclear()
                    checkId = value
                }
                Role.OTHER -> Unit
            }
        }

        fun resolve(): String? {
            val ids = explicit.ifEmpty { fallback }
            if (ids.isEmpty()) return null
            val target = ids.singleOrNull()?.takeIf { it.isNotBlank() } ?: unclear()
            if (checkId != null && checkId != target) unclear()
            return target
        }
    }

    private val envelope = Outcome()
    private val additions = if (applied == "added") List(count) { AddedBill() } else emptyList()
    private val successRows = mutableListOf<List<String?>>()
    private var declaredLog: String? = null
    private var rejectedRow = false

    var writeLogId = ""
        private set
    var remoteIds: List<String> = expected.toList()
        private set
    var partialBatch = false
        private set

    fun check(root: JsonObject) {
        visit(root, 0)
        if (additions.isNotEmpty()) {
            // 批量部分成功时，successes 只对应未被明确拒绝的请求位置。是否允许撤销仍由主结果决定。
            if (successRows.isNotEmpty()) {
                val successful = additions.filterNot { it.outcome.rejected }
                for (ids in successRows) compare(ids, successful)
            }
            val resolved = additions.mapNotNull { it.resolve() }
            if (resolved.distinct().size != resolved.size) unclear()
            val failed = additions.filter { it.outcome.rejected }
            if (failed.isNotEmpty()) {
                // 只有逐行确认的部分成功，才可单独留下整批撤销号。冲突与未知一律保留写前意图。
                partialBatch = envelope.accepted && !envelope.rejected && failed.size < count &&
                    additions.all { row ->
                        val state = row.outcome
                        if (state.rejected) !state.accepted && !state.receipt && row.refusalKnown
                        else state.accepted
                    }
                if (count > 1) mismatch()
                envelope.rejected = true
            }
            if (resolved.isNotEmpty() && resolved.size != count) unclear()
            remoteIds = resolved
        }
        if (!envelope.rejected) return
        if (envelope.accepted || additions.any { it.outcome.accepted } || count > 1 && rejectedRow) mismatch()
        // 账单编号可以只是被拒的请求目标。实际写入凭证与错误同时出现则不能释放意图。
        if (declaredLog != null || envelope.receipt || additions.any { it.outcome.receipt }) {
            val modified = McpJsonRpc.classify(root) == McpException.ToolFailure.MODIFIED
            throw McpException(McpException.Kind.PROTOCOL,
                if (modified) "手动修改提示与写入凭证冲突，请核对一木账单"
                else "拒绝状态与写入凭证冲突，请核对一木账单")
        }
        McpJsonRpc.toolFailure(root, writing = true)
    }

    private fun mismatch(): Nothing = McpJsonRpc.toolFailure(McpException.ToolFailure.TARGET_MISMATCH)

    private fun id(value: JsonElement): String {
        if (!value.isJsonPrimitive || value.asJsonPrimitive.isBoolean) mismatch()
        return value.asString.trim()
    }

    // 行和快照可以佐证撤销号，但不能单独把明细的日志号提升为整批的撤销凭证。
    private fun log(value: JsonElement, operation: Boolean) {
        val next = id(value)
        if (declaredLog != null && declaredLog != next) unclear()
        declaredLog = next
        if (operation) writeLogId = next
    }

    private fun Outcome.record(key: String, field: JsonElement, count: Int) {
        val veto = McpJsonRpc.veto(key, field)
        if (veto != McpFlag.MISSING) {
            // 同一声明的别名必须相符。isError=false 只撤去此项否决，不代表业务执行成功。
            val prior = vetoes.put(key, veto)
            if (veto == McpFlag.INVALID || prior != null && prior != veto) mismatch()
            if (veto == McpFlag.YES) rejected = true
            return
        }
        val success = when (key) {
            "status" -> {
                val text = field.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase()
                if (text == applied) true else McpJsonRpc.statusOutcome(text) ?: mismatch()
            }
            "pending", "unconfirmed", "needsreview", "failedcount", "failurecount", "errorcount" -> {
                if (field.mcpFlag(countOnly = key.endsWith("count")) != McpFlag.NO) mismatch()
                return
            }
            "successes" -> {
                if (!field.isJsonArray) mismatch()
                if (field.asJsonArray.size() > 0) accepted = true
                return
            }
            "success", "ok", applied, applied + "count", "successcount", "committed", "applied" -> {
                // 行与布尔声明按 1 核对。整批撤销还允许按一条写日志计数。
                when (operationFlag(key, field, count, undo = undoId != null)) {
                    McpFlag.YES -> true
                    McpFlag.NO -> false
                    else -> mismatch()
                }
            }
            else -> return
        }
        if (success) accepted = true else rejected = true
    }

    private fun isTarget(key: String) = key.endsWith("billid") || key.endsWith("id") && key.dropLast(2) in targets

    private fun compare(ids: List<String?>, targets: List<AddedBill>) {
        if (ids.size != targets.size) unclear()
        ids.forEachIndexed { i, value -> if (value != null) targets[i].record(value, Role.CHECK) }
    }

    private fun visitRows(array: JsonElement, depth: Int, key: String, scope: Scope) {
        if (!array.isJsonArray) unclear()
        val rows = array.asJsonArray
        val targets = scope.current?.let { listOf(it) } ?: additions
        if (scope.role == Role.CHECK && key !in billLists) {
            // 辅助数组也可能只是说明列表。只在它明确给出账单编号时才核对行数与顺序。
            val ids = rows.map { item ->
                val check = AddedBill()
                visit(item, depth + 1, scope.copy(row = true, current = check))
                if (check.outcome.rejected) mismatch()
                check.checkId
            }
            if (ids.all { it == null }) return
            if (key == "successes" && scope.current == null) successRows.add(ids)
            else compare(ids, targets)
            return
        }
        if (rows.size() != targets.size) unclear()
        rows.forEachIndexed { index, item ->
            val target = targets[index]
            if (key in billLists || !item.isJsonObject) target.record(id(item), scope.role)
            else {
                visit(item, depth + 1, scope.copy(row = true, current = target))
                if (key == "results" && target.outcome.rejected) {
                    target.refusalKnown = McpJsonRpc.classify(item.asJsonObject) != null
                }
            }
        }
    }

    private fun visit(node: JsonElement, depth: Int, scope: Scope = Scope(), container: String = "") {
        if (depth > 16) mismatch()
        val evidence = scope.role != Role.OTHER
        val adding = evidence && additions.isNotEmpty()
        if (node.isJsonArray) {
            if (adding) visitRows(node, depth, container, scope)
            else {
                val part = if (container in rowArrays || container == "successes") scope.copy(row = true) else scope
                node.asJsonArray.forEach { visit(it, depth + 1, part) }
            }
            return
        }
        if (node.isJsonPrimitive && node.asJsonPrimitive.isString) {
            val text = node.asString.trim()
            // 只有主载荷允许序列化的纯编号数组，摘要和提示中的普通文本不提供目标。
            val first = if (text.startsWith("[")) text.drop(1).trimStart().firstOrNull() else null
            val array = first == '{' || scope.role == Role.RESULT && first != null &&
                (first == '"' || first.isDigit() || first == '-')
            if (text.startsWith("{") || array) {
                val json = runCatching { JsonParser.parseString(text) }.getOrNull() ?: mismatch()
                visit(json, depth + 1, scope, container)
            }
            return
        }
        if (!node.isJsonObject) return
        val obj = node.asJsonObject
        val state = scope.current?.outcome ?: envelope
        if ((add.isNotEmpty() || remove.isNotEmpty()) && scope.snapshot == "after" && obj.has("tags")) {
            val actual = obj.bill().tagNames().toSet()
            if (!actual.containsAll(add) || remove.any { it in actual }) mismatch()
        }
        for ((name, field) in obj.entrySet()) {
            val key = McpJsonRpc.fieldKey(name)
            if (scope.snapshot == null) {
                state.record(key, field, if (scope.row) 1 else count)
                if (scope.row && state.rejected) rejectedRow = true
            }
            if ((scope.snapshot == null || evidence) && key in receiptKeys &&
                !field.isJsonNull && (!field.isJsonPrimitive || field.asString.isNotBlank())) state.receipt = true

            when {
                evidence && key == "writelogid" && !field.isJsonNull ->
                    log(field, operation = scope.role == Role.RESULT && !scope.row && !scope.bill)
                evidence && key == "writelogids" && !field.isJsonNull -> {
                    if (!field.isJsonArray) unclear()
                    field.asJsonArray.forEach { log(it, operation = false) }
                }
                adding && key in billKeys && !field.isJsonNull ->
                    (scope.current ?: additions.singleOrNull() ?: unclear()).record(id(field), scope.role)
                adding && key == "id" && !field.isJsonNull && !obj.has("jsonrpc") -> {
                    if (scope.role == Role.CHECK && !scope.bill) continue
                    val target = scope.current ?: additions.singleOrNull()
                    if (scope.bill && target == null) unclear()
                    target?.record(id(field), scope.role, generic = !scope.bill)
                }
                adding && key in billLists -> visitRows(field, depth, key, scope)
                key == "undonewritelogid" && undoId != null -> if (id(field) != undoId) mismatch()
                isTarget(key) || scope.bill && key == "id" ->
                    if (expected.isNotEmpty() && id(field) !in expected) mismatch()
                key == "ids" || key.endsWith("s") && isTarget(key.dropLast(1)) -> {
                    if (expected.isEmpty()) continue
                    if (!field.isJsonArray) mismatch()
                    val ids = field.asJsonArray.map(::id)
                    if (ids.size != expected.size || ids.toSet() != expected) mismatch()
                }
                key == "content" && field.isJsonArray -> {
                    if (obj.field("structuredContent") != null) continue
                    field.asJsonArray.forEachIndexed { index, part ->
                        val text = part.field("text") ?: return@forEachIndexed
                        if (!text.isJsonPrimitive || !text.asJsonPrimitive.isString) mismatch()
                        visit(text, depth + 1, if (index == 0) scope else scope.copy(role = Role.OTHER))
                    }
                }
                else -> scope.child(key)?.let { visit(field, depth + 1, it, key) }
            }
        }
    }
}
