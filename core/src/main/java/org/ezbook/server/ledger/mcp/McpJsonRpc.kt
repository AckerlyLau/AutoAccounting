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
    enum class ToolFailure(internal val message: String) {
        NOT_FOUND("一木中找不到该账单，请在一木中核对"),
        MODIFIED("账单已在一木中手动修改，请在一木中核对"),
        TARGET_MISMATCH("一木回执与请求的账单不一致，请核对"),
        OTHER("一木拒绝操作，请检查工具权限及账单参数"),
    }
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

private fun JsonElement?.scalar() = this?.takeIf { it.isJsonPrimitive }?.asString?.trim()
internal fun jsonInt(value: JsonElement?) = value.scalar()?.toIntOrNull()
internal fun jsonBool(value: JsonElement?): Boolean? = when (value.scalar()?.lowercase()) {
    "true", "yes", "1", "是" -> true
    "false", "no", "0", "否" -> false
    else -> null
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

    internal fun result(response: JsonObject, id: Long, verifyTarget: ((JsonObject) -> Unit)? = null): JsonObject {
        if (response["jsonrpc"].scalar() != "2.0" || response["id"].scalar() != id.toString()) invalidResponse()
        response["error"]?.takeUnless { it.isJsonNull }?.let {
            if (!it.isJsonObject || response["result"]?.isJsonNull == false) invalidResponse()
            val code = jsonInt(it.asJsonObject["code"]) ?: invalidResponse()
            val message = it.asJsonObject["message"]
            if (code == -32603 || message.scalar().isNullOrBlank() || !message.asJsonPrimitive.isString) invalidResponse()
            verifyTarget?.invoke(response)
            toolFailure(response, writing = true)
        }
        val result = response["result"]?.takeIf { it.isJsonObject }?.asJsonObject ?: invalidResponse()
        verifyTarget?.invoke(result)
        return result
    }

    // 结构化结果优先。仅在缺失时使用首段文本，展示文案不能覆盖主回执。
    private fun selectPayload(result: JsonObject): JsonElement {
        result["structuredContent"]?.takeUnless { it.isJsonNull }?.let { return it }
        val part = result["content"]?.takeIf { it.isJsonArray }?.asJsonArray?.firstOrNull()
        val text = part?.takeIf { it.isJsonObject }?.asJsonObject?.get("text").scalar() ?: return result
        if (isRejected(result) && !text.startsWith('{')) return JsonObject().apply { addProperty("message", text) }
        return try { JsonParser.parseString(text) } catch (_: Exception) { invalidResponse() }
    }

    internal fun fieldKey(key: String) = key.replace("_", "").replace("-", "").lowercase()
    private val rejected = setOf("error", "failed", "failure", "rejected", "refused", "denied", "conflict", "not_found", "not found")
    internal val completed = setOf("ok", "success", "successful", "succeeded", "done", "completed", "applied",
        "created", "saved", "added", "updated", "deleted", "undone")

    internal fun isRejected(obj: JsonObject) = obj.entrySet().any { (name, value) ->
        when (fieldKey(name)) {
            "success", "ok" -> !(jsonBool(value) ?: invalidResponse())
            "iserror", "refused" -> jsonBool(value) ?: invalidResponse()
            "failed" -> jsonBool(value) == true
            "status" -> value.scalar()?.lowercase() in rejected
            "error" -> value.isJsonObject || !value.scalar().isNullOrBlank() && jsonBool(value) != false
            else -> false
        }
    }

    // 在 data 拆包覆盖同名字段之前，核对工具信封、主结果和 RPC 错误详情。
    internal fun envelopes(root: JsonObject, writing: Boolean = true): List<JsonObject> = buildList {
        fun collect(obj: JsonObject) {
            if (size >= 12) invalidResponse()
            // 超时和内部错误不证明写入失败。状态码不能当作账单缺失的原因。
            if (writing) for ((name, value) in obj.entrySet()) {
                if (fieldKey(name) !in outcomeFields) continue
                if (uncertain.containsMatchIn(value.scalar().orEmpty())) invalidResponse()
            }
            add(obj)
            for (name in listOf("data", "result", "error")) {
                obj[name]?.takeIf { it.isJsonObject }?.let { collect(it.asJsonObject) }
            }
        }
        collect(root)
        val payload = selectPayload(root)
        if (payload !== root && payload.isJsonObject) collect(payload.asJsonObject)
    }

    private val uncertain = Regex("""(?i)timed?[\s_-]*out|超时|internal[\s_-]+(?:server[\s_-]+)?error|内部错误""")
    private val messages = setOf("error", "message", "msg", "reason", "detail", "details", "cause", "data",
        "errormessage", "errortext")
    private val outcomeFields = messages + setOf("status", "code", "errorcode")

    internal fun toolFailure(
        obj: JsonObject, writing: Boolean = false, parts: List<JsonObject> = envelopes(obj, writing), conflict: Boolean = false,
    ): Nothing {
        val code = parts.firstNotNullOfOrNull { jsonInt(it["code"]) }
        val reasons = parts.flatMap { it.entrySet() }
            .filter { fieldKey(it.key) in messages && jsonBool(it.value) == null }
            .mapNotNull { it.value.scalar()?.lowercase()?.replace('_', ' ') }
            .map { it.replace(spaces, " ").trimEnd('。', '.', '!', '！') }.filter(String::isNotBlank)
        if (writing && code == -32603) invalidResponse()
        // 拒绝由协议标志确认。只有每条原因都明确指向原账单，才允许清理关联。
        val kind = when {
            reasons.isEmpty() || code in -32602..-32600 || code == -32700 -> McpException.ToolFailure.OTHER
            reasons.all { missingChinese.matches(it) || missingEnglish.matches(it) } -> McpException.ToolFailure.NOT_FOUND
            reasons.all { modifiedBill.matches(it) || !writing && it in setOf("modified", "changed", "edited") } ->
                McpException.ToolFailure.MODIFIED
            else -> McpException.ToolFailure.OTHER
        }
        if (conflict) {
            val message = if (kind == McpException.ToolFailure.MODIFIED) "手动修改提示与写入凭证冲突" else "一木回执冲突"
            throw McpException(McpException.Kind.PROTOCOL, "$message，请核对一木账单")
        }
        if (code == 401 || code == 403) throw McpException(McpException.Kind.AUTH, "MCP 授权失败", code)
        throw McpException(McpException.Kind.TOOL, kind.message, code, toolFailure = kind)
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
    private val modifiedBill = Regex(
        """(?:(?:${BILL}已(?:经)?(?:被)?(?:手动|人工)?|已(?:经)?(?:被)?(?:手动|人工))(?:修改|编辑|变更)(?:[，,]\s*(?:无法|拒绝)撤销)?|""" +
            """$SUBJECT (?:(?:has been|was|is) )?(?:manually )?(?:modified|changed|edited))"""
    )

    internal fun toolData(result: JsonObject, inspectEnvelope: ((JsonObject) -> Unit)? = null): JsonElement {
        fun inspect(obj: JsonObject) {
            if (isRejected(obj)) toolFailure(result)
            inspectEnvelope?.invoke(obj)
        }
        inspect(result)
        var payload = selectPayload(result)
        repeat(12) {
            if (!payload.isJsonObject) return payload
            val obj = payload.asJsonObject
            if (obj !== result) inspect(obj)
            val data = obj["data"]?.takeUnless { it.isJsonNull || it.isJsonArray } ?: return obj
            if (!data.isJsonObject) return data
            for ((key, value) in obj.entrySet()) {
                if (key != "data" && !data.asJsonObject.has(key)) data.asJsonObject.add(key, value)
            }
            payload = data
        }
        invalidResponse()
    }
}
