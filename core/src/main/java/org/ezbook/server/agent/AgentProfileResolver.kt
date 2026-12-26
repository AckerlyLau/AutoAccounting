package org.ezbook.server.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.ezbook.server.ai.AiManager
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.settings.SettingUtils
import java.security.MessageDigest

class AgentOptions(
    val custom: Boolean = false,
    val provider: String = "",
    val uri: String = "",
    val key: String = "",
    val model: String = "",
    val temperature: String = "0.2",
    val thinking: Boolean = true,
    val mode: String = "auto",
    val contextLength: Int = DefaultData.AGENT_CONTEXT_LENGTH,
    val maxOutputTokens: Int = DefaultData.AGENT_MAX_OUTPUT_TOKENS,
    val compactThreshold: Int = DefaultData.AGENT_COMPACT_THRESHOLD,
)

class AgentProfile(
    val provider: String, val endpoint: String, internal val key: String, val model: String,
    val custom: Boolean = false, val temperature: Double = 0.2,
    val thinking: Boolean = true, val mode: String = "auto",
    val contextLength: Int = DefaultData.AGENT_CONTEXT_LENGTH,
    val maxOutputTokens: Int = DefaultData.AGENT_MAX_OUTPUT_TOKENS,
    val compactThreshold: Int = DefaultData.AGENT_COMPACT_THRESHOLD,
) {
    internal val outputLimit = maxOutputTokens.takeIf { it in 1 until contextLength }
    val maxOutputReserve = outputReserve(contextLength, maxOutputTokens)
    val compactTriggerTokens = compactTriggerTokens(contextLength, maxOutputTokens, compactThreshold)

    val gemini = !endpoint.contains("/openai", true) &&
        !endpoint.contains("/chat/completions", true) && (provider.contains("gemini", true) ||
        endpoint.contains("generativelanguage.googleapis.com", true) || endpoint.contains(":generateContent", true) ||
        endpoint.contains(":streamGenerateContent", true))

    internal fun url(): HttpUrl {
        require(model.isNotBlank() && model.length < 300)
        val base = endpoint.trim().toHttpUrl()
        require(base.username.isEmpty() && base.password.isEmpty() && base.query == null && base.fragment == null)
        val path = base.encodedPath.trimEnd('/')
        val builder = base.newBuilder()
        if (gemini) {
            val prefix = path.substringBefore("/models/").ifEmpty { "/v1beta" }
            val name = model.removePrefix("models/")
            require(name.matches(Regex("[a-zA-Z0-9_.-]+")))
            builder.encodedPath("$prefix/models/$name:streamGenerateContent").addQueryParameter("alt", "sse")
        } else if (!path.endsWith("/chat/completions")) {
            val suffix = when {
                path.endsWith("/openai") -> ""
                path.substringAfterLast('/').matches(Regex("v\\d+(?:beta)?")) -> ""
                provider == "智谱清言" -> "/paas/v4"
                else -> "/v1"
            }
            builder.encodedPath("$path$suffix/chat/completions")
        }
        return builder.build()
    }

    internal fun cacheId(): String {
        val input = "${url()}\n$model".toByteArray()
        return MessageDigest.getInstance("SHA-256").digest(input).joinToString("") { "%02x".format(it) }
    }
}

private fun outputReserve(contextLength: Int, maxOutputTokens: Int): Int =
    maxOutputTokens.takeIf { it in 1 until contextLength } ?: minOf(8192, contextLength / 4).coerceAtLeast(256)

fun compactTriggerTokens(contextLength: Int, maxOutputTokens: Int, compactThreshold: Int): Int {
    val available = contextLength.toLong() - outputReserve(contextLength, maxOutputTokens)
    return (available * compactThreshold / 100L).coerceIn(1024L, Int.MAX_VALUE.toLong()).toInt()
}

object AgentProfileResolver {
    suspend fun resolve(options: AgentOptions = AgentOptions()): AgentProfile {
        val manager = AiManager.getInstance()
        val provider = if (options.custom) options.provider.trim() else SettingUtils.apiProvider()
        val defaults = if (provider in manager.getProviderNames()) manager.getProviderInfo(provider) else emptyMap()
        val endpoint = if (options.custom) options.uri else SettingUtils.apiUri("")
        val model = if (options.custom) options.model else SettingUtils.apiModel("")
        return AgentProfile(
            provider, endpoint.trim().ifBlank { defaults["apiUri"].orEmpty() },
            (if (options.custom) options.key else SettingUtils.boundApiKey(provider, endpoint)).trim(),
            model.trim().ifBlank { defaults["apiModel"].orEmpty() },
            options.custom, options.temperature.toDoubleOrNull()?.takeIf { it in 0.0..1.5 } ?: 0.2,
            options.thinking, options.mode.takeIf { it in listOf("auto", "native", "react") } ?: "auto",
            options.contextLength.takeIf { it in 4096..2_000_000 } ?: DefaultData.AGENT_CONTEXT_LENGTH,
            options.maxOutputTokens,
            options.compactThreshold.takeIf { it in 50..95 } ?: DefaultData.AGENT_COMPACT_THRESHOLD,
        )
    }
}

/** 缓存只含端点与模型的摘要、能力布尔值。由宿主提供 MMKV 读写。 */
class AgentCapabilities(
    private val load: () -> String = { "" }, private val save: (String) -> Unit = {},
) {
    private fun entries() = runCatching { JsonParser.parseString(load()).asJsonObject }.getOrNull() ?: JsonObject()

    fun supports(profile: AgentProfile): Boolean? = entries()[profile.cacheId()]?.takeIf {
        it.isJsonPrimitive && it.asJsonPrimitive.isBoolean
    }?.asBoolean

    @Synchronized
    fun record(profile: AgentProfile, supported: Boolean) {
        val map = entries()
        map.addProperty(profile.cacheId(), supported)
        while (map.size() > 64) map.remove(map.keySet().first())
        save(map.toString())
    }
}
