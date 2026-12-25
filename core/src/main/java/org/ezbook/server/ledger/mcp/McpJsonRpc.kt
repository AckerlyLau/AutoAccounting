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
) : Exception(message) {
    enum class Kind { CONNECTION, AUTH, PROTOCOL, TOOL, AUDIT }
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

    internal fun result(response: JsonObject, id: Long): JsonObject {
        if (response.get("jsonrpc")?.asString != "2.0" || response.get("id")?.asString != id.toString()) {
            invalidResponse()
        }
        response["error"]?.takeUnless { it.isJsonNull }?.asJsonObject?.let {
            val code = it.get("code")?.asInt
            if (code == 401 || code == 403) throw McpException(McpException.Kind.AUTH, "MCP 授权失败", code)
            toolFailure(it.get("message")?.asString, code)
        }
        return response.getAsJsonObject("result") ?: invalidResponse()
    }

    internal fun toolFailure(reason: String?, code: Int? = null): Nothing {
        val modified = reason?.contains(Regex("修改|编辑|变更|modified|changed|edited", RegexOption.IGNORE_CASE)) == true
        val message = if (modified) "账单已在一木中手动修改，无法撤销，请在一木中核对" else "一木拒绝操作，请检查工具权限及账单参数"
        throw McpException(McpException.Kind.TOOL, message, code)
    }

    private val rejected = setOf("error", "failed", "failure", "rejected", "refused", "denied", "conflict")
    private val negative = setOf("false", "0", "0.0", "no")
    private val positive = setOf("true", "1", "1.0", "yes")

    private fun checkStatus(obj: JsonObject) {
        fun flag(key: String) = obj[key]?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase()
        val error = obj["error"]?.takeUnless { it.isJsonNull }
        if (flag("isError") in positive || flag("is_error") in positive || flag("refused") in positive ||
            flag("success") in negative || flag("ok") in negative || flag("status") in rejected ||
            (error != null && error.toString() !in listOf("false", "\"\"", "0"))
        ) toolFailure(obj.toString())
    }

    internal fun toolData(result: JsonObject, validate: (JsonObject) -> Unit = {}): JsonElement {
        checkStatus(result)
        validate(result)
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
                checkStatus(obj)
                validate(obj)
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
