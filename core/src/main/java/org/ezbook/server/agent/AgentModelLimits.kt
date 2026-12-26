package org.ezbook.server.agent

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import okhttp3.HttpUrl

enum class LimitsSource { API, SPEC_TABLE, NONE }

data class ModelLimitsResult(val contextLength: Int?, val maxOutputTokens: Int?, val source: LimitsSource)

/** 从已经验证的对话地址派生路径。用户输入的模型 ID 只能作为路径段，不能更改主机或查询参数。 */
internal fun AgentProfile.modelUrls(): List<HttpUrl> {
    val chat = url()
    if (gemini) return listOf(chat.newBuilder().query(null)
        .encodedPath(chat.encodedPath.substringBeforeLast(":streamGenerateContent")).build())
    val list = chat.newBuilder().encodedPath(chat.encodedPath.trimEnd('/').removeSuffix("/chat/completions") + "/models").build()
    val segments = model.split('/')
    if (segments.any { it.isBlank() || it == "." || it == ".." }) return listOf(list)
    val detail = list.newBuilder().apply { segments.forEach { addPathSegment(it) } }.build()
    return listOf(detail, list)
}

internal fun JsonElement.limits(model: String, listing: Boolean): ModelLimitsResult? {
    val root = takeIf { isJsonObject }?.asJsonObject
    val data = root?.get("data") ?: root?.get("models") ?: this
    fun matches(row: JsonObject): Boolean {
        val id = row["id"] ?: row["name"] ?: row["model"] ?: return false
        return id.isJsonPrimitive && id.asString.removePrefix("models/") == model.removePrefix("models/")
    }
    val row = when {
        data.isJsonArray -> data.asJsonArray.firstOrNull { it.isJsonObject && matches(it.asJsonObject) }?.asJsonObject
        !listing && data.isJsonObject -> data.asJsonObject
        else -> null
    } ?: return null
    if ((row.has("id") || row.has("inputTokenLimit") && row.has("name")) && !matches(row)) return null
    val provider = row["top_provider"]?.takeIf { it.isJsonObject }?.asJsonObject
    fun read(range: IntRange, vararg keys: String): Int? = listOfNotNull(row, provider).firstNotNullOfOrNull { source ->
        keys.firstNotNullOfOrNull { key ->
            source[key]?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull()?.takeIf { it in range }
        }
    }
    val context = read(4096..2_000_000, "inputTokenLimit", "context_length", "max_context_length",
        "max_model_len", "input_token_limit", "context_window") ?: return null
    val output = read(1 until context, "outputTokenLimit", "max_output_tokens", "max_completion_tokens", "output_token_limit")
    return ModelLimitsResult(context, output?.coerceAtMost(minOf(context / 4, 32_768)), LimitsSource.API)
}

/** 常见发布版本的窗口估计。兼容网关可能调整上限，因此绝不覆盖接口值或推测输出限制。 */
internal fun estimatedLimits(model: String): ModelLimitsResult {
    val name = model.trim().substringAfterLast('/').lowercase().replace('_', '-')
    val context = windows.firstOrNull { (_, names) ->
        names.any { prefix -> name == prefix || name.startsWith("$prefix-") || name.startsWith("$prefix:") }
    }?.first
    return ModelLimitsResult(context, null, if (context == null) LimitsSource.NONE else LimitsSource.SPEC_TABLE)
}

// 先按具体版本匹配，避免如 gpt-5.4、qwen3.5 被较短的同系名称误匹配。
private val windows = listOf(
    2_000_000 to listOf("gemini-1.5-pro"),
    1_048_576 to listOf("gemini-1.5", "gemini-2.0", "gemini-2.5", "gemini-3", "gemini-3.1"),
    1_000_000 to listOf("claude-sonnet-4-6", "claude-opus-4-6", "claude-sonnet-4.6", "claude-opus-4.6"),
    200_000 to listOf("claude-3.5", "claude-3-5", "claude-3.7", "claude-3-7", "claude-4",
        "claude-sonnet-4", "claude-opus-4", "claude-haiku-4", "claude-sonnet-4.5", "claude-opus-4.5", "claude-haiku-4.5"),
    128_000 to listOf("gpt-4o", "gpt-5-chat", "o1-preview", "o1-mini"),
    1_047_576 to listOf("gpt-4.1"),
    400_000 to listOf("gpt-5", "gpt-5.1", "gpt-5.2", "gpt-5.4-mini", "gpt-5.4-nano"),
    1_050_000 to listOf("gpt-5.4", "gpt-5.5"),
    200_000 to listOf("o1", "o3", "o4"),
    128_000 to listOf("deepseek-v3", "deepseek-v3.1", "deepseek-v3.2", "deepseek-r1", "deepseek-chat", "deepseek-reasoner"),
    1_000_000 to listOf("deepseek-flash", "deepseek-v4-pro", "deepseek-v4-flash"),
    1_000_000 to listOf("qwen-plus", "qwen-turbo", "qwen3.5-plus", "glm-4-long"),
    262_144 to listOf("qwen3-max", "kimi-k2", "kimi-k2.5"),
    32_768 to listOf("qwen-max", "qwen2.5", "qwen-2.5", "qwen3", "qwen-3"),
    8192 to listOf("moonshot-v1-8k"),
    32_768 to listOf("moonshot-v1-32k", "glm-z1-32b", "doubao-1.5-pro-32k", "doubao-1-5-pro-32k",
        "doubao-1-5-lite-32k", "doubao-pro-32k", "doubao-lite-32k"),
    256_000 to listOf("doubao-seed-1.6", "doubao-seed-1-6"),
    200_000 to listOf("glm-4.6", "glm-4.7"),
    128_000 to listOf("moonshot-v1", "kimi", "glm-4", "glm-4.5", "glm-z1", "doubao-1.5-pro-128k",
        "doubao-pro-128k", "doubao-lite-128k", "doubao-1-5-pro-128k"),
    32_768 to listOf("doubao"),
)
