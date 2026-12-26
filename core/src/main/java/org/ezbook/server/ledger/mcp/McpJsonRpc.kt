package org.ezbook.server.ledger.mcp

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.math.BigDecimal

data class McpToolInfo(
    val name: String,
    val description: String = "",
    val inputSchema: JsonObject = JsonObject(),
)

/** 不保留包含 URL、响应正文或认证头的底层异常。 */
class McpException(
    val kind: Kind,
    message: String,
    val code: Int? = null,
    val httpCode: Int? = null,
    val ioFailure: IoFailure? = null,
    val toolFailure: ToolFailure = ToolFailure.OTHER,
    // 只有明确没有开始业务写入时，才可换通道重试。
    val safeToFallback: Boolean = kind == Kind.AUTH && httpCode == null ||
        (kind == Kind.CONNECTION && ioFailure in setOf(IoFailure.CONNECT_TIMEOUT, IoFailure.CONNECTION_REFUSED)),
) : Exception(message) {
    enum class Kind { CONNECTION, AUTH, PROTOCOL, TOOL, AUDIT }
    enum class ToolFailure { NOT_FOUND, MODIFIED, TARGET_MISMATCH, OTHER }
    enum class IoFailure { CONNECT_TIMEOUT, READ_TIMEOUT, TIMEOUT, CONNECTION_REFUSED, IO_ERROR }

    val reason: String get() = when {
        httpCode != null -> "http_$httpCode"
        ioFailure != null -> ioFailure.name.lowercase()
        kind == Kind.PROTOCOL -> "protocol_invalid"
        else -> kind.name.lowercase()
    }
    internal fun diagnostic() = "kind=$kind reason=$reason" +
        (code?.let { " code=$it" } ?: "") + (httpCode?.let { " httpCode=$it" } ?: "")

    val unavailable get() = kind == Kind.CONNECTION || kind == Kind.AUTH
    internal val uncertainWrite get() = !safeToFallback && kind != Kind.AUTH &&
        (kind != Kind.TOOL || toolFailure == ToolFailure.TARGET_MISMATCH)
}

internal fun invalidResponse(): Nothing =
    throw McpException(McpException.Kind.PROTOCOL, "MCP 响应格式无效")

/** 业务标量不经 Double。缺少字段、显式否定和不可信的声明必须分开处理。 */
internal enum class McpFlag { MISSING, YES, NO, INVALID }

internal fun JsonElement?.mcpFlag(
    expected: Int = 1, countOnly: Boolean = false, singleLog: Boolean = false,
): McpFlag {
    if (this == null) return McpFlag.MISSING
    if (!isJsonPrimitive) return McpFlag.INVALID
    val text = asString.trim().lowercase()
    if (!countOnly) when (text) {
        "true", "yes", "是" -> return McpFlag.YES
        "false", "no", "否" -> return McpFlag.NO
    }
    val number = text.toBigDecimalOrNull() ?: return McpFlag.INVALID
    return when {
        number.signum() == 0 -> McpFlag.NO
        number.compareTo(BigDecimal.valueOf(expected.toLong())) == 0 -> McpFlag.YES
        singleLog && number.compareTo(BigDecimal.ONE) == 0 -> McpFlag.YES
        else -> McpFlag.INVALID
    }
}

object McpJsonRpc {
    const val VERSION = "2025-06-18"
    internal val gson = Gson()

    fun request(method: String, id: Long? = null, params: JsonObject? = null) = JsonObject().apply {
        addProperty("jsonrpc", "2.0")
        if (id != null) addProperty("id", id)
        addProperty("method", method)
        if (params != null) add("params", params)
    }

    internal fun parse(raw: String): JsonObject =
        try { JsonParser.parseString(raw).asJsonObject } catch (_: Exception) { invalidResponse() }

    internal fun result(
        response: JsonObject, id: Long, verifyTarget: ((JsonObject) -> Unit)? = null,
    ): JsonObject {
        if (response.get("jsonrpc")?.asString != "2.0" || response.get("id")?.asString != id.toString()) {
            invalidResponse()
        }
        response["error"]?.takeUnless { it.isJsonNull }?.let { error ->
            if (!error.isJsonObject || response["result"]?.isJsonNull == false) invalidResponse()
            val obj = error.asJsonObject
            val code = obj["code"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                ?.asString?.toIntOrNull() ?: invalidResponse()
            val message = obj["message"]
            if (message == null || !message.isJsonPrimitive || !message.asJsonPrimitive.isString ||
                message.asString.isBlank() || code == -32603) invalidResponse()
            // RPC error 只表示调用失败。完整、同向的业务拒绝才能证明没有写入；
            // 超时、内部错误或冲突回执交给持久化意图拦截，不能直接转 URI 或退款策略 B。
            verifyTarget?.invoke(response)
            toolFailure(response, writing = true)
        }
        val result = response.getAsJsonObject("result") ?: invalidResponse()
        // 结构化数据仍优先。仅有错误文本块时，不能丢掉后续的冲突证据。
        if (verifyTarget == null || !isRejected(result) || result["structuredContent"]?.isJsonNull == false) {
            selectPayload(result)
        }
        verifyTarget?.invoke(result)
        return result
    }

    private fun selectPayload(result: JsonObject) {
        // MCP 结构化结果是权威数据，展示文本不得冒充操作结果或覆盖目标。
        if (result["structuredContent"]?.isJsonNull == false) result.remove("content")
        else if (result["content"]?.isJsonArray == true) {
            val content = result.getAsJsonArray("content")
            if (content.size() > 1) result.add("content", com.google.gson.JsonArray().apply { add(content[0]) })
        }
    }

    // 只沿协议容器和结果字段下钻。判定目标和判定失败原因须检查同一组位置。
    internal val responseFields = setOf(
        "structuredcontent", "content", "text", "data", "result", "results", "items", "records", "rows",
        "error", "errors", "message", "messages", "msg", "reason", "errormessage", "errortext", "detail", "details",
        "cause", "failures", "failed", "successes", "payload",
    )
    internal fun fieldKey(key: String) = key.replace("_", "").replace("-", "").lowercase()

    /**
     * 汇总整个错误信封再分类。内层若有两个互相矛盾的原因，外层不能把它们当作「没有原因」忽略。
     * 只解析错误描述和协议容器，不从备注、商户或 before/after 快照推断账单缺失。
     */
    internal fun classify(root: JsonObject, code: Int? = null, displayOnly: Boolean = false): McpException.ToolFailure? {
        val reasons = mutableSetOf<McpException.ToolFailure?>()
        fun record(text: String) {
            val short = displayOnly && text.lowercase() in setOf("modified", "changed", "edited")
            reasons.add(if (short) McpException.ToolFailure.MODIFIED else classification(text, code))
        }
        fun collect(node: JsonElement?, depth: Int) {
            if (node == null || node.isJsonNull || reasons.size > 1) return
            if (depth > 16) invalidResponse()
            when {
                node.isJsonArray -> node.asJsonArray.forEach { collect(it, depth + 1) }
                node.isJsonObject -> {
                    for ((key, value) in node.asJsonObject.entrySet()) {
                        val name = fieldKey(key)
                        when {
                            // 字符串形式的错误位也只是状态，不能把 "0.00" 当成另一个未知错误原因。
                            name in errorFields && value.mcpFlag() != McpFlag.INVALID -> continue
                            name in responseFields || name == "bills" -> collect(value, depth + 1)
                            name == "refused" && value.mcpFlag() == McpFlag.YES ||
                                name == "status" && value.isJsonPrimitive &&
                                value.asString.trim().lowercase() in explicitRefusal ->
                                reasons.add(McpException.ToolFailure.OTHER)
                        }
                    }
                }
                node.isJsonPrimitive && node.asJsonPrimitive.isString -> {
                    val text = node.asString.trim()
                    if (text.startsWith("{") || text.startsWith("[")) {
                        val nested = runCatching { JsonParser.parseString(text) }.getOrNull()
                        if (nested != null) collect(nested, depth + 1) else record(text)
                    } else if (text.isNotBlank()) record(text)
                }
            }
        }
        collect(root, 0)
        return reasons.singleOrNull()
    }

    /** 负状态只表明调用没拿到正常结果。写意图仅凭明确、一致的拒绝才可释放。 */
    internal fun toolFailure(obj: JsonObject, writing: Boolean = false): Nothing {
        val error = obj["error"]?.takeIf { it.isJsonObject }?.asJsonObject
        val code = (error?.get("code") ?: obj["code"])?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull()
        val kind = classify(obj, code, displayOnly = !writing)
        if (writing && kind == null) invalidResponse()
        if (writing && obj.has("jsonrpc") && (code == 401 || code == 403)) {
            throw McpException(McpException.Kind.AUTH, "MCP 授权失败", code)
        }
        toolFailure(kind ?: McpException.ToolFailure.OTHER, code)
    }

    private fun classification(reason: String, code: Int?): McpException.ToolFailure? {
        val text = reason.lowercase().replace('_', ' ').replace(spaces, " ")
            .trim().trimEnd('。', '.', '!', '！')
        return when {
            // 只有明确指向账单的缺失才允许清除关联。未知对象和否定句必须保留本地账单。
            code == -32603 -> null
            refusal.matches(text) || text in protocolRejections -> McpException.ToolFailure.OTHER
            code in setOf(-32700, -32600, -32601, -32602, 401, 403) -> null
            missingChinese.matches(text) || missingEnglish.matches(text) -> McpException.ToolFailure.NOT_FOUND
            modifiedBill.matches(text) -> McpException.ToolFailure.MODIFIED
            else -> null
        }
    }

    internal fun toolFailure(kind: McpException.ToolFailure, code: Int? = null): Nothing {
        val message = when (kind) {
            McpException.ToolFailure.NOT_FOUND -> "一木中找不到该账单，请在一木中核对"
            McpException.ToolFailure.MODIFIED -> "账单已在一木中手动修改，请在一木中核对"
            McpException.ToolFailure.TARGET_MISMATCH -> "一木回执与请求的账单不一致，请核对"
            McpException.ToolFailure.OTHER -> "一木拒绝操作，请检查工具权限及账单参数"
        }
        throw McpException(McpException.Kind.TOOL, message, code, toolFailure = kind)
    }

    // 缺失判定会触发删除本地数据，因此只接受完整的肯定句。不能从任意描述、依赖或缓存错误中截词。
    private val spaces = Regex("""\s+""")
    private const val BILL = """(?:(?:该笔?|这笔|对应的?|指定的?|目标|当前|原始?)?账单|原单)"""
    private const val OPERATION = """(?:删除|编辑|修改|更新|撤销)"""
    private val missingChinese = Regex(
        """(?:(?:无法$OPERATION|${OPERATION}失败|操作失败|错误)\s*[:：，,]\s*)?""" +
            """(?:$BILL\s*(?:id|编号)?\s*(?:不存在|已(?:经)?(?:被)?(?:手动|人工)?删除)|""" +
            """(?:找不到|未找到|不存在)$BILL)(?:[，,]\s*无法$OPERATION)?"""
    )
    private const val SUBJECT = """(?:(?:the|this) )?(?:(?:original|target|requested|specified) )?(?:bill|transaction)"""
    private val missingEnglish = Regex(
        """(?:(?:(?:update|delete|undo) failed|error):\s*)?""" +
            """(?:$SUBJECT(?: id)? (?:not found|does not exist|no longer exists|""" +
            """(?:(?:has (?:already )?been|was|is) )?(?:already )?(?:manually )?deleted)|""" +
            """(?:no such|cannot find|could not find) $SUBJECT)"""
    )
    private val explicitRefusal = setOf("denied", "refused", "rejected")
    private val protocolRejections = setOf("invalid request", "invalid params", "invalid parameters", "method not found", "parse error", "not found")
    private val modifiedBill = Regex(
        """(?:(?:${BILL}已(?:经)?(?:被)?(?:手动|人工)?|已(?:经)?(?:被)?(?:手动|人工))(?:修改|编辑|变更)(?:[，,]\s*(?:无法|拒绝)撤销)?|""" +
            """$SUBJECT (?:(?:has been|was|is) )?(?:manually )?(?:modified|changed|edited))"""
    )
    private val refusal = Regex(
        """(?:(?:操作|请求|写入|添加|新增|删除|修改|更新|撤销)?(?:被)?(?:拒绝|禁止)|权限不足|无权限|没有权限|拒绝访问|""" +
            """(?:拒绝|不允许|禁止)(?:写入|$OPERATION)(?:$BILL)?|(?:附件|$BILL)不可删除|""" +
            """(?:指定)?(?:账户|分类|账本|币种)不存在|(?:account|category|book|currency) not found|$SUBJECT cannot be deleted|""" +
            """重复(?:账单|请求|操作|写入)|账单重复|账单已存在|参数错误|参数无效|无效参数|""" +
            """(?:(?:access|permission|operation|request|write|tool|delete|update|undo) )?(?:denied|refused|rejected|forbidden|not allowed)|""" +
            """unauthorized|insufficient permissions?|invalid (?:token|parameters?|params)|duplicate(?: bill| request| entry)?|bill already exists)"""
    )

    private val rejected = setOf("error", "failed", "failure", "rejected", "refused", "denied", "conflict", "not_found", "not found")
    private val completed = setOf("ok", "success", "successful", "succeeded", "done", "completed", "applied")

    internal fun statusOutcome(status: String?): Boolean? = when (status) {
        in completed -> true
        in rejected -> false
        else -> null
    }

    private val errorFields = setOf("error", "failed", "errors", "failures")

    // error 可承载错误对象或文字。标量 0/false 表示未报错，不能反向作为成功凭证。
    internal fun veto(key: String, field: JsonElement): McpFlag = when (key) {
        "iserror", "refused" -> field.mcpFlag()
        in errorFields -> when {
            key == "error" && (field.isJsonNull || field.isJsonPrimitive && field.asString.isEmpty()) -> McpFlag.MISSING
            field.isJsonNull || field.isJsonPrimitive && field.asString.isBlank() -> McpFlag.INVALID
            field.isJsonArray && key != "error" && field.asJsonArray.size() == 0 -> McpFlag.NO
            !field.isJsonPrimitive -> McpFlag.YES
            else -> field.mcpFlag().let {
                if (it == McpFlag.INVALID && field.asJsonPrimitive.isString) McpFlag.YES else it
            }
        }
        else -> McpFlag.MISSING
    }

    internal fun isRejected(obj: JsonObject): Boolean = obj.entrySet().any { (name, field) ->
        when (val key = fieldKey(name)) {
            "success", "ok" -> field.mcpFlag() != McpFlag.YES
            "status" -> field.isJsonPrimitive && statusOutcome(field.asString.trim().lowercase()) == false
            "iserror", "refused", "error" -> when (veto(key, field)) {
                McpFlag.YES, McpFlag.INVALID -> true
                else -> false
            }
            else -> false
        }
    }

    internal fun toolData(result: JsonObject, inspectEnvelope: ((JsonObject) -> Unit)? = null): JsonElement {
        selectPayload(result)
        if (isRejected(result)) toolFailure(result)
        inspectEnvelope?.invoke(result)
        val text = result["content"]?.takeIf { it.isJsonArray }?.asJsonArray?.firstOrNull()
            ?.takeIf { it.isJsonObject }?.asJsonObject?.get("text")?.takeIf { it.isJsonPrimitive }?.asString
        var value = result.get("structuredContent")?.takeUnless { it.isJsonNull } ?: text?.let {
            try { JsonParser.parseString(it) } catch (_: Exception) { invalidResponse() }
        } ?: result
        // 外层 MCP 调用成功不代表工具业务成功。逐层检查信封，保留外层分页和写入元数据。
        repeat(12) {
            if (!value.isJsonObject) return value
            val obj = value.asJsonObject
            if (obj !== result) {
                if (isRejected(obj)) toolFailure(result)
                // 在同名字段被内层覆盖之前逐层收集声明，分页冲突不允许被静默覆盖。
                inspectEnvelope?.invoke(obj)
            }
            val data = obj["data"]?.takeUnless { it.isJsonNull } ?: return obj
            if (data.isJsonArray) return obj
            if (!data.isJsonObject) return data
            val nested = data.asJsonObject
            for ((key, item) in obj.entrySet()) {
                if (key != "data" && !nested.has(key)) nested.add(key, item)
            }
            value = nested
        }
        invalidResponse()
    }
}
