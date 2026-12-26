package org.ezbook.server.agent

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import org.ezbook.server.log.containsSensitiveText
import org.ezbook.server.log.credentialForms
import org.ezbook.server.log.redactSensitiveFields

private val numbers = Regex("""(?<!\d)(?:\d[ -]?){6,}""")
private val secrets = Regex("""(?i)bearer|authorization|api[_-]?key|token["']?\s*[:=：]|https?://|[\w.+-]@[\w.-]""")
private val userInfo = Regex("""(?i)https?://[^/\s，；]+@""")
private val part = Regex("""\S+""")
private val timestamp = Regex("""\d{4}-\d{2}-\d{2}( \d{2}:\d{2})?""")
private val instruction = Regex("""(?i)(ignore|disregard|override).{0,40}(instructions?|prompt)|忽略.{0,24}(指令|要求|提示)|<\s*/?(system|assistant|tool)\b|propose_rule_changes""")

internal fun sampleText(value: String): String {
    if (timestamp.matches(value)) return value
    if (secrets.containsMatchIn(value) || instruction.containsMatchIn(value)) return "***"
    return numbers.replace(value, "***").take(80).dropLastWhile { it.isHighSurrogate() }
}

/** 仅在本次调用内使用凭据做比对。先检查完整字段（包括嵌套 JSON 和百分号转义），再截短。 */
internal class AgentPrivacy(private val key: String, private val token: String) {
    private val registered = (fragmentsFor(key) + fragmentsFor(token) + listOf(key, token))
        .filter { it.length >= 6 }.flatMap { credentialForms(it) }.distinct()
        .sortedByDescending { it.length }

    // 很短的普通占位符可能恰好是邮箱名、网址或日常用词。仍按完整值或凭据字段处理，
    // 带分隔符的短值必须在切分字段前一起遮蔽。
    private val conversationSecrets = registered + listOf(key, token).filter {
        it.length in 1..5 && it.any { c -> !c.isLetterOrDigit() }
    }

    /** 对话需要保留问题和历史上下文。工具内容仍按独立字段和白名单处理。 */
    fun conversation(value: String): String {
        if (value.isNotBlank() && (value == key || value == token)) return "***"
        val safe = redactSensitiveFields(value, diagnostics = false, registered = conversationSecrets)
        return part.replace(userInfo.replace(safe, "***")) { match ->
            if (containsSensitiveText(match.value, userInfo::containsMatchIn)) "***" else match.value
        }
    }

    fun redact(value: String): String {
        // 极短的本地占位密钥只做整值匹配，以免把 keyword、expense 等协议字段误判为凭据。
        fun matches(text: String) = containsSensitiveText(text) { word ->
            registered.any { it in word } || secrets.containsMatchIn(word)
        }
        if (value.isNotEmpty() && (value == token || value == key || value in fragments || matches(value) ||
            " - " in value && matches(value.replace(" - ", "-")))) return "***"
        return value
    }

    // 镜像和手记账单可能只剩分词后的数组。先检查重组值和可能分隔的凭据，再取前 20 项或按名称聚合。
    private fun fragmentsFor(secret: String) = if (',' !in secret) emptyList()
        else secret.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    private val fragments = fragmentsFor(key) + fragmentsFor(token)

    fun tags(labels: List<String>): List<String> {
        val safe = labels.map(::redact)
        if (safe.size > 1 && redact(safe.joinToString(",")) == "***") return List(labels.size) { "***" }
        return safe
    }

    fun sensitive(node: JsonElement, depth: Int = 0): Boolean = when {
        depth > 8 -> true
        node.isJsonObject -> node.asJsonObject.entrySet().any { (k, v) -> redact(k) != k || sensitive(v, depth + 1) }
        node.isJsonArray -> node.asJsonArray.any { sensitive(it, depth + 1) }
        node.isJsonPrimitive && node.asJsonPrimitive.isString -> redact(node.asString) != node.asString
        else -> false
    }

    // 结果只使用工具定义的固定字段名，禁止将远端对象或动态键直接传给模型。
    fun samples(node: JsonElement): JsonElement = when {
        node.isJsonArray -> JsonArray().apply { node.asJsonArray.forEach { add(samples(it)) } }
        node.isJsonObject -> JsonObject().apply {
            node.asJsonObject.entrySet().forEach { (k, v) -> add(k, samples(v)) }
        }
        node.isJsonPrimitive && node.asJsonPrimitive.isString ->
            JsonPrimitive(if (node.asString.length > 16_384) "***" else sampleText(redact(node.asString)))
        else -> node
    }
}

internal const val MAX_TOOL_BYTES = 16 * 1024

/** 按实际 UTF-8 JSON 长度分配空间。只舍弃完整样本，保留汇总、降级状态和续查位置。 */
internal fun AgentPrivacy.result(
    header: JsonObject,
    groups: Map<String, List<JsonObject>> = emptyMap(),
    resumeAt: ((emitted: Int) -> Int?)? = null,
): String {
    val out = samples(header).asJsonObject
    val arrays = groups.keys.associateWith { JsonArray().also { rows -> out.add(it, rows) } }
    val count = groups.values.maxOfOrNull { it.size } ?: 0
    var remaining = MAX_TOOL_BYTES - out.toString().toByteArray().size - 160
    var cut = false
    // 各组轮流取样，避免大量待同步记录挤掉误分类等其它组。
    for (i in 0 until count) {
        for ((field, rows) in groups) {
            val row = rows.getOrNull(i) ?: continue
            val item = samples(row)
            val bytes = item.toString().toByteArray().size + 1
            if (bytes > remaining) {
                cut = true
                continue
            }
            remaining -= bytes
            arrays.getValue(field).add(item)
        }
        if (cut) break
    }
    val nextOffset = resumeAt?.invoke(arrays.getValue("items").size())
    if (nextOffset != null) out.addProperty("nextOffset", nextOffset)
    if (cut || nextOffset != null || header["truncated"]?.asBoolean == true) {
        out.addProperty("truncated", true)
        out.addProperty("hint", "Narrow filters or use nextOffset if present.")
    } else out.addProperty("truncated", false)
    return out.toString()
}
