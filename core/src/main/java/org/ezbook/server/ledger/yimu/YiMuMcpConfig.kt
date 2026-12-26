package org.ezbook.server.ledger.yimu

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import org.ezbook.server.ledger.mcp.McpHttpClient

data class YiMuMcpConfig(
    val endpoint: String = McpHttpClient.DEFAULT_ENDPOINT,
    val token: String = "",
    val enabled: Boolean = false,
    val loopbackOnly: Boolean = true,
    val silentWrite: Boolean = true,
    val fallbackUri: Boolean = true,
    val refundCategory: String = "退款",
    val refundTag: String = "退款",
    val reviewMode: String = "suggest",
    val refundAiEnabled: Boolean = true,
    val refundStrategy: String = "strategy_b",
    val refundDoneTag: String = "已退款",
    val partialRefundTag: String = "部分退款",
) {
    override fun toString() = "YiMuMcpConfig(***)"

    /** 非明文连接标签。仅比较连接，不能凭相同账单编号继承其他连接的关联。 */
    fun bindingLabel(): String = "bind:" + McpHttpClient(endpoint, token, loopbackOnly).connectionId.take(16)

    val suggestedLoopback: String?
        get() {
            val url = McpHttpClient.validateEndpoint(endpoint, false)
            if (!McpHttpClient.isPrivateIpv4(url.host)) return null
            return "http://127.0.0.1:${url.port}/mcp"
        }
}

object YiMuMcpConfigParser {
    private val url = Regex("""https?://[^\s"'<>，,}]+""", RegexOption.IGNORE_CASE)
    private val bearer = Regex("""(?i)\bBearer\s+([^\s"',;}]+)""")
    private val tokenField = Regex("""(?i)\b(?:token|access_token|api_key)\b["']?\s*[:=：]\s*["']?([^\s"',;}]+)""")

    private fun invalid(): Nothing = throw IllegalArgumentException("请检查一木 MCP 配置中的地址和令牌")

    fun parse(input: String): YiMuMcpConfig {
        val text = input.trim()
        if (text.length > 128_000) invalid()
        val (endpoint, value) = if (text.startsWith('{') || text.startsWith('[')) {
            try { find(JsonParser.parseString(text), 0) ?: invalid() } catch (_: Exception) { invalid() }
        } else extract(text) ?: invalid()
        McpHttpClient.validateEndpoint(endpoint, false)
        val token = value.trim().removePrefix("Bearer ").trim()
        if (token.isEmpty() || token.any { it.code !in 33..126 }) invalid()
        return YiMuMcpConfig(endpoint = endpoint, token = token)
    }

    // 凭证只能与同一个 server 配置的地址配对。
    private fun find(element: JsonElement, depth: Int): Pair<String, String>? {
        if (depth > 14) return null
        if (element.isJsonArray) return element.asJsonArray.firstNotNullOfOrNull { find(it, depth + 1) }
        if (!element.isJsonObject) return null
        val obj = element.asJsonObject
        val fields = obj.entrySet().associate { it.key.lowercase() to it.value }
        val address = fields["url"] ?: fields["endpoint"]
        val headers = fields["headers"]?.takeIf { it.isJsonObject }?.asJsonObject
        val auth = headers?.entrySet()?.find { it.key.equals("Authorization", true) }?.value
            ?: fields["authorization"] ?: fields["token"]
        if (address?.isJsonPrimitive == true && auth?.isJsonPrimitive == true) {
            return address.asString to (bearer.find(auth.asString)?.groupValues?.get(1) ?: auth.asString)
        }
        fields["args"]?.takeIf { it.isJsonArray }?.let { args ->
            extract(args.asJsonArray.filter { it.isJsonPrimitive }.joinToString(" ") { it.asString })?.let { return it }
        }
        val candidates = fields.entries.sortedByDescending { (key, _) -> "yimu" in key || "一木" in key }
        return candidates.firstNotNullOfOrNull { find(it.value, depth + 1) }
    }

    private fun extract(text: String): Pair<String, String>? {
        val address = url.find(text)?.value ?: return null
        val token = (bearer.find(text) ?: tokenField.find(text))?.groupValues?.get(1) ?: return null
        return address to token
    }
}
