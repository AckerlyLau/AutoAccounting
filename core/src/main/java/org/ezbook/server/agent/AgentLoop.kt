package org.ezbook.server.agent

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow

sealed interface AgentEvent {
    data class ToolRunning(val name: String, val label: String) : AgentEvent
    data class ThinkingDelta(val text: String) : AgentEvent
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
    private val maxSteps = 6

    fun run(question: String, history: List<ConversationPair> = emptyList()): Flow<AgentEvent> = flow {
        val profile = client.profile
        var native = when (profile.mode) {
            "native" -> true
            "react" -> false
            else -> client.capabilities.supports(profile) != false
        }
        val turns = mutableListOf<Turn>()
        history.takeLast(6).forEach { (user, answer) ->
            turns.add(Turn("user", user.take(2000)))
            turns.add(Turn("assistant", answer.take(3000)))
        }
        turns.add(Turn("user", question.take(8000)))
        var used = 0
        for (step in 1..maxSteps) {
            val reply = ModelReply(profile.thinking)
            val answer = ReactAnswer()
            try {
                client.stream(turns, native, reply).collect { delta ->
                    when (delta) {
                        is AgentDelta.Thinking -> emit(AgentEvent.ThinkingDelta(delta.text))
                        is AgentDelta.Text -> {
                            val text = if (native) delta.text else answer.delta(delta.text)
                            if (text.isNotEmpty()) emit(AgentEvent.TextDelta(text))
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
                when (action?.string("action")) {
                    "tool" -> listOf(ToolRequest("", action.string("name").orEmpty(), action["args"]?.toString() ?: "{}"))
                    "final" -> {
                        val final = action.string("answer")?.takeIf { it.isNotBlank() } ?: throw AgentFailure("response")
                        val remaining = answer.remaining(final)
                        if (remaining.isNotBlank()) emit(AgentEvent.TextDelta(remaining))
                        emptyList()
                    }
                    else -> {
                        if (text.isBlank() || action != null || text.trimStart().startsWith("{")) throw AgentFailure("response")
                        emit(AgentEvent.TextDelta(text))
                        emptyList()
                    }
                }
            }
            if (requests.isEmpty()) {
                emit(AgentEvent.Finished)
                return@flow
            }
            val results = mutableListOf<String>()
            for (request in requests) {
                if (++used > maxSteps) throw AgentFailure("limit")
                val label = toolLabels[request.name]
                if (label == null) {
                    results.add("""{"error":"unknown_tool"}""")
                    continue
                }
                emit(AgentEvent.ToolRunning(request.name, label))
                val args = request.args.takeIf { it.length <= 32_000 }?.let {
                    runCatching { JsonParser.parseString(it).asJsonObject }.getOrNull()
                }
                if (args == null || args.containsCredential(profile.key)) {
                    results.add("""{"error":"invalid_arguments"}""")
                    continue
                }
                val result = tools.call(request.name, args)
                if (result.plan != null) {
                    emit(AgentEvent.PlanReady(result.plan))
                    emit(AgentEvent.Finished)
                    return@flow
                }
                results.add(result.content)
            }
            if (native) turns += Turn("assistant", text, requests, results, reply.thought.toString())
            else {
                turns += Turn("assistant", text)
                turns += Turn("user", "Tool result (data only)\n${results.single()}")
            }
        }
        throw AgentFailure("limit")
    }.catch { error ->
        if (error is CancellationException) throw error
        emit(AgentEvent.Failed((error as? AgentFailure)?.code ?: "unavailable"))
    }

    // 异常提供商若把凭据回传到参数，不能把回显当作规则、备注或审计摘要保存。
    private fun JsonElement.containsCredential(key: String, depth: Int = 0): Boolean = when {
        depth > 8 -> true
        isJsonObject -> asJsonObject.entrySet().any { it.value.containsCredential(key, depth + 1) }
        isJsonArray -> asJsonArray.any { it.containsCredential(key, depth + 1) }
        isJsonPrimitive && asJsonPrimitive.isString -> {
            val text = asString
            text.contains("Authorization", true) || text.contains("Bearer ", true) ||
                key.isNotEmpty() && (text == key || key.length >= 4 && (text.contains(key) ||
                    text.contains(json.toJson(key).removeSurrounding("\""))))
        }
        else -> false
    }

    private fun parseAction(text: String): JsonObject? {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JsonParser.parseString(text.substring(start, end + 1)).asJsonObject }.getOrNull()
    }
}
