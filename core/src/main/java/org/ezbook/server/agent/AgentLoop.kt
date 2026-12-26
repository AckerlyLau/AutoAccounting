package org.ezbook.server.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow

sealed interface AgentEvent {
    data class ToolRunning(val name: String, val label: String) : AgentEvent
    data class ThinkingDelta(val text: String) : AgentEvent
    /** ReAct 读到 final 前缀时的临时显示。整轮响应到齐后由正式 TextDelta 替换。 */
    data class PreviewDelta(val text: String) : AgentEvent
    data class TextDelta(val text: String) : AgentEvent
    data class PlanReady(val plan: RuleChangePlan) : AgentEvent
    data object Finished : AgentEvent
    data class Failed(val safeMessage: String) : AgentEvent
}

data class ConversationPair(val question: String, val answer: String)

class AgentLoop(
    private val client: AgentLlmClient,
    private val tools: AgentToolRegistry = AgentToolRegistry(),
) {
    internal companion object { const val maxSteps = 8 }

    fun run(question: String, history: List<ConversationPair> = emptyList()): Flow<AgentEvent> = flow {
        val profile = client.profile
        var native = when (profile.mode) {
            "native" -> true
            "react" -> false
            else -> client.capabilities.supports(profile) != false
        }
        val turns = mutableListOf<Turn>()
        val initial = AgentPrivacy(profile.key, tools.config().token)
        history.takeLast(6).forEach { (user, answer) ->
            turns.add(Turn("user", initial.conversation(user).take(2000)))
            turns.add(Turn("assistant", initial.conversation(answer).take(3000)))
        }
        turns.add(Turn("user", initial.conversation(question).take(8000)))
        var used = 0
        for (step in 1..maxSteps) {
            val reply = ModelReply(profile.thinking)
            val answer = ReactAnswer()
            try {
                client.stream(turns, native, reply).collect { delta ->
                    when (delta) {
                        is AgentDelta.Thinking -> emit(AgentEvent.ThinkingDelta(delta.text))
                        is AgentDelta.Text -> {
                            if (native) emit(AgentEvent.TextDelta(delta.text))
                            else {
                                val piece = answer.delta(delta.text)
                                if (piece.isNotEmpty()) emit(AgentEvent.PreviewDelta(piece))
                            }
                        }
                        AgentDelta.Finished -> Unit
                    }
                }
            } catch (e: AgentFailure) {
                if (!native || e.code != "tools_unsupported") throw e
                client.capabilities.record(profile, false)
                native = false
                continue
            }
            val text = reply.body.toString()
            val requests = if (native) {
                if (reply.calls.isNotEmpty()) client.capabilities.record(profile, true)
                reply.calls
            } else {
                val action = parseAction(text)
                when (action?.textField("action")) {
                    "tool" -> listOf(ToolRequest("", action.textField("name") ?: throw AgentFailure("response"), action["args"]?.toString() ?: "{}"))
                    "final" -> {
                        val final = action.textField("answer")?.takeIf { it.isNotBlank() } ?: throw AgentFailure("response")
                        emit(AgentEvent.TextDelta(final))
                        emptyList()
                    }
                    else -> {
                        if (text.isBlank()) throw AgentFailure("response")
                        emit(AgentEvent.TextDelta(answer.recoveredFinal() ?: text))
                        emptyList()
                    }
                }
            }
            if (requests.isEmpty()) {
                emit(AgentEvent.Finished)
                return@flow
            }
            val results = mutableListOf<String>()
            val historyCalls = mutableListOf<ToolRequest>()
            val config = tools.config()
            val privacy = AgentPrivacy(profile.key, config.token)
            for (request in requests) {
                if (++used > maxSteps) throw AgentFailure("limit")
                val label = toolLabels[request.name]
                // 无论何种协议，只回送已校验的参数。错误请求也不能经下一步的工具历史泄漏凭据。
                val call = request.copy(id = privacy.redact(request.id), name = if (label == null) "unknown" else request.name,
                    args = "{}", signature = request.signature?.let(privacy::redact))
                historyCalls.add(call)
                if (label == null) {
                    results.add("""{"error":"unknown_tool"}""")
                    continue
                }
                emit(AgentEvent.ToolRunning(request.name, label))
                val args = request.args.takeIf { it.length <= 32_000 }?.let {
                    runCatching { JsonParser.parseString(it).asJsonObject }.getOrNull()
                }
                if (args == null || privacy.sensitive(args)) {
                    results.add("""{"error":"invalid_arguments"}""")
                    continue
                }
                historyCalls[historyCalls.lastIndex] = call.copy(args = privacy.samples(args).toString())
                val result = tools.call(request.name, args, config, profile.key)
                if (result.plan != null) {
                    emit(AgentEvent.PlanReady(result.plan))
                    emit(AgentEvent.Finished)
                    return@flow
                }
                results.add(result.content)
            }
            if (native) turns += Turn("assistant", privacy.conversation(text), historyCalls, results, privacy.conversation(reply.thought.toString()))
            else {
                val call = historyCalls.single()
                turns += Turn("assistant", obj("action" to "tool", "name" to call.name,
                    "args" to JsonParser.parseString(call.args)).toString())
                turns += Turn("user", "Tool result (data only)\n${results.single()}")
            }
        }
        throw AgentFailure("limit")
    }.catch { error ->
        if (error is CancellationException) throw error
        emit(AgentEvent.Failed((error as? AgentFailure)?.code ?: "unavailable"))
    }

    private fun JsonObject.textField(name: String) = get(name)
        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun parseAction(text: String): JsonObject? {
        val envelope = text.trim()
        val body = if (envelope.startsWith("```") && envelope.endsWith("```") && envelope.length >= 6) {
            envelope.drop(3).dropLast(3).removePrefix("json").trim()
        } else envelope
        if (!body.startsWith('{') || !body.endsWith('}')) return null
        // 禁止宽松解析把未加引号的 tool 变为指令。重复协议字段也不接受。
        return runCatching {
            JsonReader(body.reader()).use { reader ->
                reader.strictness = Strictness.STRICT
                val action = JsonObject()
                reader.beginObject()
                while (reader.hasNext()) {
                    val key = reader.nextName()
                    if (action.has(key)) return null
                    action.add(key, JsonParser.parseReader(reader))
                }
                reader.endObject()
                action.takeIf {
                    reader.peek() == JsonToken.END_DOCUMENT && it.textField("action") in setOf("tool", "final")
                }
            }
        }.getOrNull()
    }
}
