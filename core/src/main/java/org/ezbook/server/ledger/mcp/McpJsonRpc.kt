package org.ezbook.server.ledger.mcp

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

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
    internal val uncertainWrite get() = kind == Kind.CONNECTION && !safeToFallback
}

internal fun invalidResponse(): Nothing =
    throw McpException(McpException.Kind.PROTOCOL, "MCP 响应格式无效")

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
        response["error"]?.takeUnless { it.isJsonNull }?.asJsonObject?.let {
            if (response["result"]?.isJsonNull == false) invalidResponse()
            val code = it.get("code")?.asInt
            if (code == 401 || code == 403) throw McpException(McpException.Kind.AUTH, "MCP 授权失败", code)
            // 将 JSON-RPC 的错误标志也交给校验器，不能让内层成功字段掩盖外层拒绝。
            verifyTarget?.invoke(response)
            toolFailure(errorText(it), code)
        }
        val result = response.getAsJsonObject("result") ?: invalidResponse()
        verifyTarget?.invoke(result)
        return result
    }

    // 只沿协议容器和结果字段下钻。判定目标和判定失败原因须检查同一组位置。
    internal val responseFields = setOf(
        "structuredcontent", "content", "text", "data", "result", "results", "items", "records", "rows",
        "error", "errors", "message", "messages", "msg", "reason", "errormessage", "detail", "details",
        "cause", "failures", "failed", "successes", "payload",
    )
    internal fun fieldKey(key: String) = key.replace("_", "").replace("-", "").lowercase()

    /**
     * 汇总整个错误信封再分类。内层若有两个互相矛盾的原因，外层不能把它们当作「没有原因」忽略。
     * 只解析错误描述和协议容器，不从备注、商户或 before/after 快照推断账单缺失。
     */
    private fun errorText(root: JsonObject): String? {
        val reasons = mutableSetOf<String>()
        fun collect(node: JsonElement?, depth: Int) {
            if (node == null || node.isJsonNull || reasons.size > 1) return
            if (depth > 16) invalidResponse()
            when {
                node.isJsonArray -> node.asJsonArray.forEach { collect(it, depth + 1) }
                node.isJsonObject -> {
                    for ((key, value) in node.asJsonObject.entrySet()) {
                        val name = fieldKey(key)
                        if (name in responseFields || name == "bills") collect(value, depth + 1)
                    }
                }
                node.isJsonPrimitive && node.asJsonPrimitive.isString -> {
                    val text = node.asString.trim()
                    if (text.startsWith("{") || text.startsWith("[")) {
                        val nested = runCatching { JsonParser.parseString(text) }.getOrNull()
                        if (nested != null) collect(nested, depth + 1) else reasons.add(text)
                    } else if (text.isNotBlank()) reasons.add(text.lowercase())
                }
            }
        }
        collect(root, 0)
        return reasons.singleOrNull()
    }

    internal fun toolFailure(obj: JsonObject): Nothing {
        val error = obj["error"]?.takeIf { it.isJsonObject }?.asJsonObject
        val code = (error?.get("code") ?: obj["code"])?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull()
        toolFailure(errorText(obj), code)
    }

    private fun toolFailure(reason: String?, code: Int? = null): Nothing {
        val text = reason.orEmpty().lowercase().replace('_', ' ').replace(spaces, " ")
            .trim().trimEnd('。', '.', '!', '！')
        val kind = when {
            // 只有明确指向账单的缺失才允许清除关联。未知对象和否定句必须保留本地账单。
            code != null && code in -32603..-32600 -> McpException.ToolFailure.OTHER
            text in bareMissing || missingChinese.matches(text) || missingEnglish.matches(text) ->
                McpException.ToolFailure.NOT_FOUND
            modified.containsMatchIn(text) -> McpException.ToolFailure.MODIFIED
            else -> McpException.ToolFailure.OTHER
        }
        toolFailure(kind, code)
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

    private val bareMissing = setOf("不存在", "找不到", "未找到", "已删除", "已被删除", "找不到记录",
        "未找到记录", "记录不存在", "记录已删除", "not found", "deleted", "no such", "already deleted")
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
    private val modified = Regex("""修改|编辑|变更|\b(modified|changed|edited)\b""")

    private val rejected = setOf("error", "failed", "failure", "rejected", "refused", "denied", "conflict", "not_found", "not found")
    private val completed = setOf("ok", "success", "successful", "succeeded", "done", "completed", "applied")

    internal fun statusOutcome(status: String?): Boolean? = when (status) {
        in completed -> true
        in rejected -> false
        else -> null
    }

    private val negative = setOf("false", "0", "0.0", "no")
    private val positive = setOf("true", "1", "1.0", "yes")

    internal fun isRejected(obj: JsonObject): Boolean {
        fun flag(key: String) = obj[key]?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase()
        val error = obj["error"]?.takeUnless { it.isJsonNull }
        return flag("isError") in positive || flag("is_error") in positive || flag("refused") in positive ||
            flag("success") in negative || flag("ok") in negative || statusOutcome(flag("status")) == false ||
            (error != null && error.toString() !in listOf("false", "\"\"", "0"))
    }

    internal fun toolData(result: JsonObject, inspectEnvelope: ((JsonObject) -> Unit)? = null): JsonElement {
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
