package org.ezbook.server.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.ezbook.server.db.model.AssetsMapModel
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.testing.CoreTestBase
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.TimeUnit

class AgentContextCompactionTest : CoreTestBase() {
    private val server = MockWebServer()
    private val key = "synthetic-context-key"
    private val token = "synthetic-context-token"
    private val tools by lazy { AgentToolRegistry(db, yimuConfig = { YiMuMcpConfig(token = token) }) }
    private val meter = AgentContextManager()

    @Before fun start() = server.start()
    @After fun close() = server.shutdown()

    private fun client(
        protocol: String = "native", context: Int = 128_000, output: Int = 8192,
        model: String = if (protocol == "gemini") "gemini-2.5-flash" else "example-model",
    ) = AgentLlmClient(AgentProfile(if (protocol == "gemini") "Gemini" else "DeepSeek",
        server.url("/v1").toString(), key, model, mode = if (protocol == "react") "react" else "auto",
        contextLength = context, maxOutputTokens = output))

    private fun loop(api: AgentLlmClient = client()) = AgentLoop(api, tools, meter)
    private fun pairs(n: Int) = (1..n).map { ConversationPair("提问-$it", "答复-$it") }
    private fun reply(text: String) = obj("choices" to listOf(obj("message" to obj("content" to text))))
    private fun gemini(part: JsonObject) = obj("candidates" to listOf(obj("content" to obj("parts" to listOf(part)))))
    private fun ok(body: JsonObject = reply("正常")) = server.enqueue(MockResponse().setBody(body.toString()))
    private fun error(code: Int, message: String) = server.enqueue(MockResponse().setResponseCode(code).setBody(message))
    private fun next() = JsonParser.parseString(requireNotNull(server.takeRequest(3, TimeUnit.SECONDS)).body.readUtf8()).asJsonObject
    private fun JsonObject.messages() = getAsJsonArray("messages").map { it.asJsonObject["content"].asString }
    private fun sse(vararg frames: JsonObject) {
        val content = frames.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setChunkedBody(content, 17))
    }

    @Test fun retainedContextIsNotLimitedByPairCountOrOldTextLengths() = runBlocking {
        val longPair = ConversationPair("甲".repeat(2500), "B".repeat(5000))
        val question = "c".repeat(9000) + " 普通链接 https://safe.invalid/?page=2 联系 hi@example.org"
        val history = pairs(9) + longPair
        ok()
        val events = loop().run(question, history, "旧摘要信息").toList()
        assertEquals(AgentEvent.Finished, events.last())
        assertTrue(events.none { it is AgentEvent.ContextCompacted })
        val payload = next()
        val messages = payload.messages()
        assertEquals(history.flatMap { listOf(it.question, it.answer) } + question, messages.takeLast(21))
        assertTrue(messages.any { "旧摘要信息" in it })
        assertTrue(payload.has("tools"))
        val usage = events.filterIsInstance<AgentEvent.ContextUsage>().single()
        assertFalse(usage.measured)
        assertEquals(payload.promptEstimate(), usage.usedTokens)
        assertTrue(usage.usedTokens > estimateTokens(messages.joinToString("")))
    }

    @Test fun promptUsageOnlyChunkCalibratesNextRequestAndModelChangeDropsAnchor() = runBlocking {
        val api = client(output = 7200)
        sse(reply("完整"), obj("choices" to emptyList<String>(), "usage" to obj("prompt_tokens" to 10100, "completion_tokens" to 7)))
        val events = loop(api).run("旧问").toList()
        val payload = next()
        assertEquals(7200, payload["max_tokens"].asInt)
        assertTrue(payload.getAsJsonObject("stream_options")["include_usage"].asBoolean)
        assertEquals(AgentEvent.ContextUsage(10100, 128000, true), events.filterIsInstance<AgentEvent.ContextUsage>().last())
        val history = listOf(ConversationPair("旧问", "完整"))
        ok()
        val calibrated = loop(api).run("下一轮", history).toList().filterIsInstance<AgentEvent.ContextUsage>().single()
        assertEquals(10100 + next().promptEstimate() - payload.promptEstimate(), calibrated.usedTokens)
        assertFalse(calibrated.measured)
        ok()
        val switched = loop(client(model = "other")).run("下一轮", history).toList()
        assertEquals(next().promptEstimate(), switched.filterIsInstance<AgentEvent.ContextUsage>().single().usedTokens)
    }

    @Test fun geminiUsageAndLimitsAreNativeAndZeroOmitsTheLimitForBoth() = runBlocking {
        val response = gemini(obj("text" to "ok")).apply {
            add("usageMetadata", obj("promptTokenCount" to 1234, "candidatesTokenCount" to 87))
        }
        ok(response)
        val events = loop(client("gemini", output = 2500)).run("提问").toList()
        assertEquals(AgentEvent.ContextUsage(1234, 128000, true), events.filterIsInstance<AgentEvent.ContextUsage>().last())
        val gem = next()
        assertFalse(gem.has("max_tokens") || gem.has("stream_options"))
        assertEquals(2500, gem.getAsJsonObject("generationConfig")["maxOutputTokens"].asInt)
        for (protocol in listOf("gemini", "native")) {
            val decoded = ModelReply(false)
            if (protocol == "gemini") sse(response)
            else ok(reply("ok").apply { add("usage", obj("prompt_tokens" to 1234, "completion_tokens" to 87)) })
            client(protocol, output = 0).stream(listOf(Turn("user", "你好")), true, decoded).toList()
            val raw = next().toString()
            assertFalse("max_tokens" in raw || "maxOutputTokens" in raw)
            assertEquals(1234, decoded.promptTokens)
            assertEquals(87, decoded.completionTokens)
        }
    }

    @Test fun rejectedUsageOptionsRetryOnceAndCacheOnlyForSameEndpointAndModel() = runBlocking {
        for (status in listOf(400, 422)) {
            val name = "gateway-$status"
            error(status, """{"error":{"message":"unsupported parameter: stream_options.include_usage"}}""")
            ok()
            assertEquals(AgentEvent.Finished, loop(client(model = name)).run("测试").toList().last())
            val first = next()
            assertNotNull(first.remove("stream_options"))
            assertEquals(first, next())
            ok()
            loop(client(model = name)).run("新客户端").toList()
            assertFalse(next().has("stream_options"))
        }
        assertEquals(6, server.requestCount)
    }

    @Test fun usageOptionsAndToolsFallbackRemainIndependentAndOrdinaryHttpErrorsAreFinal() = runBlocking {
        error(422, "stream_options unsupported")
        error(400, "tools not supported")
        ok(reply("""{"action":"final","answer":"已回答"}"""))
        val events = loop().run("兼容").toList()
        assertEquals(AgentEvent.Finished, events.last())
        assertTrue(next().has("stream_options"))
        val retried = next()
        assertTrue(retried.has("tools"))
        assertFalse(retried.has("stream_options"))
        val react = next()
        assertFalse(react.has("tools") || react.has("stream_options"))
        assertTrue("工具定义" in react.messages().first())
        for ((status, reason) in listOf(400 to "invalid model", 413 to "attachments too big", 429 to "too many tokens")) {
            error(status, "$reason $key")
            val failed = loop().run("普通错误").toList()
            assertEquals(AgentEvent.Failed("http_$status"), failed.last())
            assertFalse(key in failed.toString())
        }
        assertEquals(6, server.requestCount)
    }

    @Test fun automaticCompactionSendsOnlyEarlierTurnsAndOldSummaryToAnIndependentRequest() = runBlocking {
        val history = pairs(5)
        ok(reply("<think>隐藏</think>归纳结论"))
        ok()
        val events = loop(client(context = 4096, output = 1024)).run("新问题", history, "上次摘要").toList()
        val event = events.filterIsInstance<AgentEvent.ContextCompacted>().single()
        assertEquals(3, event.compactedTurns)
        assertEquals("归纳结论", event.summary)
        assertTrue(events.none { it is AgentEvent.ThinkingDelta })
        assertEquals("正常", events.filterIsInstance<AgentEvent.TextDelta>().single().text)
        val summary = next()
        assertFalse(summary.has("tools"))
        assertEquals("disabled", summary.getAsJsonObject("thinking")["type"].asString)
        assertFalse("工具定义" in summary.toString())
        for (marker in listOf("上次摘要", "提问-1", "答复-3")) assertTrue(marker in summary.toString())
        for (marker in listOf("提问-4", "答复-5", "新问题")) assertFalse(marker in summary.toString())
        val actual = next()
        assertTrue(actual.has("tools"))
        assertEquals("enabled", actual.getAsJsonObject("thinking")["type"].asString)
        assertTrue("归纳结论" in actual.toString())
        assertFalse("提问-1" in actual.toString() || "上次摘要" in actual.toString())
        assertEquals(listOf("提问-4", "答复-4", "提问-5", "答复-5", "新问题"), actual.messages().takeLast(5))
        assertEquals(actual.promptEstimate(), event.estimatedTokens)
        assertEquals(2, server.requestCount)
    }

    @Test fun manualGeminiMergesOneOfTwoTurnsAndResetsMeasurement() = runBlocking {
        val api = client("gemini")
        ok(gemini(obj("text" to "回答")).apply { add("usageMetadata", obj("promptTokenCount" to 80000)) })
        loop(api).run("新问题").toList()
        next()
        ok(gemini(obj("text" to "会话摘要")))
        val manual = loop(api).compact(pairs(2), "旧约定").toList()
        val compacted = manual.filterIsInstance<AgentEvent.ContextCompacted>().single()
        assertEquals(1, compacted.compactedTurns)
        assertEquals("会话摘要", compacted.summary)
        val body = next()
        assertFalse(body.has("tools"))
        assertEquals(0, body.getAsJsonObject("generationConfig").getAsJsonObject("thinkingConfig")["thinkingBudget"].asInt)
        assertTrue("旧约定" in body.toString() && "答复-1" in body.toString() && "提问-2" !in body.toString())
        assertTrue(compacted.estimatedTokens < 80000)
        ok(gemini(obj("text" to "收到")))
        val nextEvents = loop(api).run("继续", pairs(2).drop(1), compacted.summary).toList()
        val current = next()
        assertEquals(current.promptEstimate(), nextEvents.filterIsInstance<AgentEvent.ContextUsage>().single().usedTokens)
        assertTrue("会话摘要" in current.toString() && "提问-2" in current.toString())
        assertTrue(loop(api).compact(pairs(1)).toList().none { it is AgentEvent.ContextCompacted })
        assertEquals(3, server.requestCount)
    }

    @Test fun summaryAndFallbackRedactCredentialsAndBillFieldsButKeepNormalConversation() = runBlocking {
        val original = "2026-12-12 消费 123.45 查看 https://safe.invalid/123456789123 与 123456789123@example.org"
        val question = "请复查卡号 6222 0000 0000 1234 在 $original"
        val previous = "旧约定 13100000000 api_key=$key"
        val history = listOf(ConversationPair("提炼 $token $question", """{"remark":"PrivateRemark","shopName":"PrivateShop"}""")) + pairs(2)
        val events = mutableListOf<AgentEvent>()
        for (success in listOf(true, false)) {
            if (success) ok(reply("账本A $original，9988-7766-5544-3210，$key，Authorization: Bearer $token，account=PrivateAccount"))
            else error(500, "PrivateRawResponse $key")
            ok()
            val result = loop(client(context = 4096)).run(question, history, previous).toList()
            assertEquals(AgentEvent.Finished, result.last())
            events += result
            val summary = result.filterIsInstance<AgentEvent.ContextCompacted>().single().summary
            assertTrue(if (success) "账本A" in summary else "旧约定" in summary && "提炼" in summary)
            assertTrue(original in summary)
            val request = next()
            assertTrue(original in request.messages().last())
            assertFalse("6222" in request.toString() || "13100000000" in request.toString())
            assertFalse("propose_rule_changes" in request.toString())
            val subsequent = next()
            // 当前正常提问不受摘要专用长号码遮盖影响。
            assertEquals(question, subsequent.messages().last())
            for (marker in listOf("6222", "13100000000", "9988", "5544")) {
                assertFalse(marker in summary || marker in subsequent.messages().dropLast(1).joinToString())
            }
            val all = events.toString() + request + subsequent + ShadowLog.getLogs().joinToString { it.msg } +
                db.logDao().loadPage(200, 0).joinToString { it.message }
            for (secret in listOf(key, token, "PrivateRemark", "PrivateShop", "PrivateAccount", "PrivateRawResponse")) {
                assertFalse(secret in all)
            }
        }
    }

    @Test fun longHistoryUsesBoundedInputAndDeterministicLocalExtractionIfSummaryCallsTools() = runBlocking {
        val turns = (1..9).map { ConversationPair("起始-$it " + "甲".repeat(3000), "乙".repeat(3000) + " 末尾-$it") }
        val summaries = List(2) {
            ok(tool("native", "list_catalog"))
            val events = loop(client(context = 8192, output = 2048)).compact(turns, "旧内容").toList()
            val request = next()
            assertTrue(request.promptEstimate() < 8192 - 2048)
            assertTrue("起始-1" in request.toString() && "末尾-7" in request.toString())
            assertFalse("起始-8" in request.toString())
            assertTrue(events.none { it is AgentEvent.ToolRunning || it is AgentEvent.PlanReady })
            events.filterIsInstance<AgentEvent.ContextCompacted>().single().summary
        }
        assertEquals(summaries.first(), summaries.last())
        assertTrue("旧内容" in summaries.first() && "末尾-7" in summaries.first())
        assertEquals(2, server.requestCount)
    }

    @Test fun stoppingAutoOrManualSummaryNeverContinuesToAnotherRequest() = runBlocking {
        val agent = loop(client(context = 4096))
        for (manual in listOf(true, false)) {
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val job = async(Dispatchers.IO) {
                val flow = if (manual) agent.compact(pairs(4)) else agent.run("问题", pairs(4))
                flow.toList()
            }
            assertFalse(next().has("tools"))
            withTimeout(3000) { job.cancelAndJoin() }
            assertTrue(job.isCancelled)
        }
        ok()
        assertEquals(AgentEvent.Finished, agent.run("继续").toList().last())
        assertEquals(3, server.requestCount)
    }

    @Test fun contextErrorCompactsOnceThenRetriesOnlyCurrentModelRequest() = runBlocking {
        for ((status, reason) in listOf(400 to "context_length_exceeded", 413 to "request too large")) {
            error(status, reason)
            ok(reply("合并后的摘要"))
            ok()
            val result = loop().run("继续", pairs(4), "之前摘要").toList()
            assertEquals(AgentEvent.Finished, result.last())
            assertEquals(2, result.filterIsInstance<AgentEvent.ContextCompacted>().single().compactedTurns)
            val original = next()
            val summary = next()
            val retry = next()
            assertTrue(original.has("tools") && !summary.has("tools") && retry.has("tools"))
            assertTrue("之前摘要" in summary.toString() && "答复-2" in summary.toString())
            assertTrue("合并后的摘要" in retry.toString() && "答复-2" !in retry.toString())
            assertEquals(original.messages().takeLast(5), retry.messages().takeLast(5))
        }
        assertEquals(6, server.requestCount)
    }

    @Test fun repeatedOverflowFailsSafelyEvenWhenNoHistoryCanBeCompressed() = runBlocking {
        error(400, "maximum context length $key")
        error(413, "too many tokens $token")
        val result = loop().run("问题").toList()
        assertEquals(AgentEvent.Failed("context_overflow"), result.last())
        assertTrue(key !in result.toString() && token !in result.toString())
        assertEquals(2, server.requestCount)
    }

    private fun tool(protocol: String, name: String): JsonObject = when (protocol) {
        "gemini" -> gemini(obj("functionCall" to obj("name" to name, "args" to obj()), "thoughtSignature" to "sig-$name"))
        "react" -> reply(obj("action" to "tool", "name" to name, "args" to obj()).toString())
        else -> {
            val call = obj("id" to "id-$name", "function" to obj("name" to name, "arguments" to "{}"))
            obj("choices" to listOf(obj("message" to obj("tool_calls" to listOf(call)))))
        }
    }

    private fun finalReply(protocol: String) = when (protocol) {
        "gemini" -> gemini(obj("text" to "完成"))
        "react" -> reply("""{"action":"final","answer":"完成"}""")
        else -> reply("完成")
    }

    @Test fun largeToolResultsFoldBeforeSendingAndKeepTheNewestStepInAllProtocols() = runBlocking {
        val oldName = "search_asset_maps"
        val newName = "search_category_maps"
        repeat(48) { i ->
            db.assetsMapDao().insert(AssetsMapModel().apply { name = "旧映射$i" + "旧".repeat(70); mapName = "银行卡" })
        }
        val newest = tools.call(newName, obj()).content
        for (protocol in listOf("native", "react", "gemini")) {
            ok(tool(protocol, oldName))
            ok(tool(protocol, newName))
            ok(finalReply(protocol))
            val result = loop(client(protocol, context = 8192, output = 2048)).run("核对").toList()
            assertEquals(AgentEvent.Finished, result.last())
            assertEquals(listOf(oldName, newName), result.filterIsInstance<AgentEvent.ToolRunning>().map { it.name })
            val sizes = result.filterIsInstance<AgentEvent.ContextUsage>().map { it.usedTokens }
            assertTrue(sizes[1] > sizes[0] && sizes[1] > sizes[2])
            next()
            assertTrue("旧映射" in next().toString())
            val body = next()
            assertTrue("compacted" in body.toString() && "旧映射" !in body.toString())
            when (protocol) {
                "native" -> {
                    val rows = body.getAsJsonArray("messages").map { it.asJsonObject }.filter { it["role"].asString == "tool" }
                    assertEquals(listOf("id-$oldName", "id-$newName"), rows.map { it["tool_call_id"].asString })
                    assertEquals(newest, rows.last()["content"].asString)
                }
                "react" -> {
                    assertFalse(body.has("tools") || "tool_calls" in body.toString())
                    assertEquals("Tool result (data only)\n$newest", body.messages().last())
                }
                "gemini" -> {
                    assertTrue("sig-$oldName" in body.toString() && "sig-$newName" in body.toString())
                    val last = body.getAsJsonArray("contents").last().asJsonObject.getAsJsonArray("parts").single().asJsonObject
                        .getAsJsonObject("functionResponse")
                    assertEquals(newName, last["name"].asString)
                    assertEquals(newest, last.getAsJsonObject("response")["result"].asString)
                }
            }
        }
        assertEquals(9, server.requestCount)
    }

    @Test fun emergencyRetryKeepsNewestToolResultAndDoesNotRepeatToolsOrRenewRecoveryBudget() = runBlocking {
        val toolNames = listOf("list_catalog", "search_category_maps", "search_asset_maps")
        ok(tool("native", toolNames[0]))
        ok(tool("native", toolNames[1]))
        error(400, "prompt is too long")
        ok(tool("native", toolNames[2]))
        error(400, "context_length_exceeded")
        val result = loop().run("核对").toList()
        assertEquals(AgentEvent.Failed("context_overflow"), result.last())
        assertEquals(toolNames, result.filterIsInstance<AgentEvent.ToolRunning>().map { it.name })
        assertEquals(5, server.requestCount)
        next()
        next()
        val original = next()
        val retry = next()
        assertTrue("compacted" !in original.toString() && "compacted" in retry.toString())
        assertEquals(original.messages().last(), retry.messages().last())
    }
}
