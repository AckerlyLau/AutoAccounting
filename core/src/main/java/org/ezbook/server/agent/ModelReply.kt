package org.ezbook.server.agent

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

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
    val body = StringBuilder()
    val thought = StringBuilder()
    private var thinkingTag = false
    private var pending = ""

    fun frame(frame: JsonObject, emit: (AgentDelta) -> Unit) {
        if (frame.has("error")) throw AgentFailure("response")
        frame.list("choices").firstOrNull()?.asJsonObject?.let { choice ->
            val row = (choice["delta"] ?: choice["message"])?.asJsonObject ?: return@let
            reasoning(row.str("reasoning_content").ifBlank { row.str("reasoning") }, emit)
            accept(row.str("content"), emit)
            row.list("tool_calls").forEachIndexed { index, element ->
                val call = element.asJsonObject
                val fn = functions.getOrPut(call["index"]?.asInt ?: index) { Function() }
                call.str("id").takeIf { it.isNotEmpty() }?.let { fn.id = it }
                call["function"]?.asJsonObject?.let {
                    fn.name += it.str("name")
                    it["arguments"]?.takeUnless(JsonElement::isJsonNull)?.let { value ->
                        fn.args.append(if (value.isJsonPrimitive) value.asString else value.toString())
                    }
                }
            }
        }

        frame.list("candidates").firstOrNull()?.asJsonObject?.get("content")?.asJsonObject?.list("parts")?.forEach {
            val part = it.asJsonObject
            if (part.str("thought") == "true") reasoning(part.str("text"), emit) else accept(part.str("text"), emit)
            part["functionCall"]?.asJsonObject?.let { call ->
                functions[functions.size] = Function().apply {
                    name = call.str("name")
                    args.append(call["args"]?.toString() ?: "{}")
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
        if (closed) return ""
        raw.append(piece)
        if (cursor == -1) {
            cursor = answer.find(raw)?.range?.last?.plus(1) ?: return ""
        }
        val previous = decoded.length
        while (cursor < raw.length) {
            when (val c = raw[cursor]) {
                '"' -> { closed = true; break }
                '\\' -> {
                    if (cursor + 1 == raw.length) break
                    val end = cursor + if (raw[cursor + 1] == 'u') 6 else 2
                    if (end > raw.length) break
                    decoded.append(JsonParser.parseString("\"" + raw.substring(cursor, end) + "\"").asString)
                    cursor = end
                }
                else -> { decoded.append(c); cursor++ }
            }
        }
        return decoded.substring(previous)
    }

    fun remaining(text: String) = text.removePrefix(decoded.toString())

    companion object {
        private val answer = Regex(""""action"\s*:\s*"final"\s*,\s*"answer"\s*:\s*"""")
    }
}
