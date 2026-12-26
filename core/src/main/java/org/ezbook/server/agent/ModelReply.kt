package org.ezbook.server.agent

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

private fun JsonElement?.objectOrNull() = this?.takeIf { it.isJsonObject }?.asJsonObject
private fun JsonObject.str(field: String) = get(field)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
private fun JsonObject.list(field: String) = get(field)?.takeIf { it.isJsonArray }?.asJsonArray ?: com.google.gson.JsonArray()

/** 单次请求的解码器。工具参数可能跨多个 SSE 块，按 index 拼齐后才交给调度器。 */
internal class ModelReply(private val thinking: Boolean) {
    private class Function {
        var id = ""
        var name = ""
        var signature: String? = null
        val args = StringBuilder()
    }
    private val functions = sortedMapOf<Int, Function>()
    val calls get() = functions.values.mapIndexed { i, f ->
        ToolRequest(f.id.ifBlank { "call_$i" }, f.name, f.args.toString().ifBlank { "{}" }, f.signature)
    }
    var promptTokens: Int? = null
        private set
    var completionTokens: Int? = null
        private set
    val body = StringBuilder()
    val thought = StringBuilder()
    private var thinkingTag = false
    private var pending = ""

    fun frame(frame: JsonObject, emit: (AgentDelta) -> Unit) {
        if (frame["error"]?.isJsonNull == false) throw AgentFailure("response")
        // OpenAI 的最后一个 SSE 事件可能仅含 usage，Gemini 则可能在各分片更新累计值。
        val usage = frame["usage"].objectOrNull() ?: frame["usageMetadata"].objectOrNull()
        if (usage != null) {
            val prompt = usage.str("prompt_tokens").ifEmpty { usage.str("promptTokenCount") }
            val completion = usage.str("completion_tokens").ifEmpty { usage.str("candidatesTokenCount") }
            prompt.toIntOrNull()?.takeIf { it > 0 }?.let { promptTokens = it }
            completion.toIntOrNull()?.takeIf { it >= 0 }?.let { completionTokens = it }
        }
        frame.list("choices").firstOrNull().objectOrNull()?.let { choice ->
            val row = choice["delta"].objectOrNull() ?: choice["message"].objectOrNull() ?: return@let
            reasoning(row.str("reasoning_content").ifBlank { row.str("reasoning") }, emit)
            accept(row.str("content"), emit)
            row.list("tool_calls").forEachIndexed { index, element ->
                val call = element.objectOrNull() ?: return@forEachIndexed
                val fn = functions.getOrPut(call.str("index").toIntOrNull() ?: index) { Function() }
                call.str("id").takeIf { it.isNotEmpty() }?.let { fn.id = it }
                call["function"].objectOrNull()?.let {
                    fn.name += it.str("name")
                    it["arguments"]?.takeUnless(JsonElement::isJsonNull)?.let { value ->
                        fn.args.append(if (value.isJsonPrimitive) value.asString else value.toString())
                    }
                }
            }
        }

        frame.list("candidates").firstOrNull().objectOrNull()?.get("content").objectOrNull()?.list("parts")?.forEach {
            val part = it.objectOrNull() ?: return@forEach
            if (part.str("thought") == "true") reasoning(part.str("text"), emit) else accept(part.str("text"), emit)
            part["functionCall"].objectOrNull()?.let { call ->
                functions[functions.size] = Function().apply {
                    name = call.str("name")
                    args.append(call["args"].objectOrNull()?.toString() ?: "{}")
                    signature = part.str("thoughtSignature").ifBlank { null }
                }
            }
        }
        if (functions.size > AgentLoop.maxSteps || body.length + thought.length > 256_000) throw AgentFailure("limit")
    }

    private fun reasoning(piece: String, emit: (AgentDelta) -> Unit) {
        if (piece.isEmpty()) return
        thought.append(piece)
        if (thinking) emit(AgentDelta.Thinking(piece))
    }

    private fun accept(piece: String, emit: (AgentDelta) -> Unit, end: Boolean = false) {
        var text = pending + piece
        pending = ""
        while (text.isNotEmpty()) {
            val tag = if (thinkingTag) "</think>" else "<think>"
            val index = text.indexOf(tag, ignoreCase = true)
            val tail = if (index >= 0 || end) 0 else (1 until tag.length).lastOrNull {
                text.endsWith(tag.take(it), true)
            } ?: 0
            val chunk = text.take(if (index >= 0) index else text.length - tail)
            if (thinkingTag) reasoning(chunk, emit) else if (chunk.isNotEmpty()) {
                body.append(chunk)
                emit(AgentDelta.Text(chunk))
            }
            if (index < 0) {
                pending = text.takeLast(tail)
                break
            }
            thinkingTag = !thinkingTag
            text = text.drop(index + tag.length)
        }
    }

    fun finish(emit: (AgentDelta) -> Unit) {
        accept("", emit, end = true)
        if (body.isBlank() && functions.isEmpty()) throw AgentFailure("empty")
        emit(AgentDelta.Finished)
    }
}

/** JSON ReAct 的 final.answer 已到达的部分可直接显示，不把工具调用 JSON 画进气泡。 */
internal class ReactAnswer {
    private val raw = StringBuilder()
    private val decoded = StringBuilder()
    private var cursor = -1
    private var closed = false

    fun delta(piece: String): String {
        raw.append(piece)
        if (closed) return ""
        if (cursor == -1) {
            cursor = answer.find(raw)?.range?.last?.plus(1) ?: return ""
        }
        val previous = decoded.length
        while (cursor < raw.length) {
            when (val c = raw[cursor]) {
                '"' -> { closed = true; break }
                '\\' -> {
                    if (cursor + 1 == raw.length) break
                    val unicode = raw[cursor + 1] == 'u'
                    val end = cursor + if (unicode) 6 else 2
                    if (end > raw.length && unicode && raw.substring(cursor + 2).all { it.isDigit() || it in "abcdefABCDEF" }) break
                    val stop = if (unicode && (end > raw.length || raw.substring(cursor + 2, end).toIntOrNull(16) == null))
                        cursor + 2 else end
                    val escape = raw.substring(cursor, stop)
                    val value = if (escape[1] in "\"\\/bfnrtu") {
                        runCatching { JsonParser.parseString("\"" + escape + "\"").asString }.getOrNull()
                    } else null
                    decoded.append(value ?: escape)
                    cursor = stop
                }
                else -> { decoded.append(c); cursor++ }
            }
        }
        return decoded.substring(previous)
    }

    val completed get() = closed && decoded.isNotBlank()

    // 只容忍 final 正文中的错误转义。若闭引号之后还有说明文字或第二个对象，
    // 整段都是普通回答，不能把前面的示例当成协议包。
    fun recoveredFinal(): String? {
        if (!completed) return null
        val suffix = raw.substring(cursor + 1).trim()
        if (!suffix.startsWith('}')) return null
        val fence = if (raw.trimStart().startsWith("```")) "```" else ""
        return decoded.toString().takeIf { suffix.drop(1).trim() == fence }
    }

    companion object {
        private val answer = Regex("""^\s*(?:```(?:json)?\s*)?\{\s*"action"\s*:\s*"final"\s*,\s*"answer"\s*:\s*"""")
    }
}
