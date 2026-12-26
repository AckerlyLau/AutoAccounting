package org.ezbook.server.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.AssetsMapModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.ledger.yimu.FakeYiMuMcpServer

import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.rule.CategoryRuleCompiler
import org.ezbook.server.rule.CategoryRuleSpec
import org.ezbook.server.testing.CoreTestBase
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.robolectric.shadows.ShadowLog
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.TimeUnit

class AgentLoopTest : CoreTestBase() {
    private val server = MockWebServer()
    private val key = "mock-credential-\"slash\\segment=="
    private var saved = ""
    private val capabilities = AgentCapabilities({ saved }, { saved = it })
    private lateinit var registry: AgentToolRegistry

    @Before fun start() = runBlocking {
        server.start()
        db.seedDirectory()
        registry = AgentToolRegistry(db, RuleChangeValidator(db, DryRunEvaluator(hostJs)))
    }
    @After fun end() = server.shutdown()

    private fun client(mode: String = "auto", provider: String = "DeepSeek", thought: Boolean = true) =
        AgentLlmClient(AgentProfile(provider, server.url("/v1").toString(), key, "model-A", true, 0.3, thought, mode),
            capabilities)

    private fun choice(delta: JsonObject) = obj("choices" to listOf(obj("index" to 0, "delta" to delta)))
    private fun reply(text: String) = choice(obj("content" to text))
    private fun enqueue(vararg frames: JsonObject) {
        val sse = frames.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setChunkedBody(sse, 7))
    }
    private fun call(name: String, args: String = "{}", index: Int = 0) =
        obj("index" to index, "id" to "fn$index", "type" to "function",
            "function" to obj("name" to name, "arguments" to args))
    private fun next() = JsonParser.parseString(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()).asJsonObject

    @Test fun profileUsesAccountingDefaultsOverridesAndIndependentGemini() = runBlocking {
        db.settingDao().set(Setting.API_PROVIDER, "DeepSeek")
        org.ezbook.server.runtime.CoreRuntime.setApiKeyProvider { "fast" }
        val default = AgentProfileResolver.resolve()
        assertEquals("fast", default.key)
        assertEquals("https://api.deepseek.com/v1/chat/completions", default.url().toString())
        db.settingDao().set(Setting.API_URI, "https://example.invalid/compatible/v1/")
        db.settingDao().set(Setting.API_MODEL, "override")
        val shared = AgentProfileResolver.resolve(AgentOptions(false, "Gemini", "unused", key, "own", thinking = false))
        assertEquals("override", shared.model)
        assertEquals("/compatible/v1/chat/completions", shared.url().encodedPath)
        assertFalse(shared.thinking)
        val independent = AgentProfileResolver.resolve(AgentOptions(true, "Gemini", key = key))
        assertTrue(independent.gemini && independent.thinking)
        assertEquals(key, independent.key)
        assertTrue(independent.url().encodedPath.startsWith("/v1beta/models/gemini"))
        assertFalse(independent.toString().contains("mock-credential"))
        assertNull(db.settingDao().query(Setting.API_KEY))
        assertEquals(0.2, independent.temperature, 0.0)
        assertNotEquals(independent.cacheId(), shared.cacheId())
    }

    @Test fun realReadOnlyToolsRedactLimitAndNeverSendJsOrReceiptIds() = runBlocking {
        val rule = CategoryRuleSpec(listOf(CategoryRuleCompiler.text("shopItem", false, "茶", "茶")), "日常", "餐饮")
        db.categoryRuleDao().insert(CategoryRuleModel().apply {
            js = "RAW_SCRIPT"
            element = rule.build().second
        })
        for (i in 1..2) db.assetsMapDao().insert(AssetsMapModel().apply { name = "卡$i"; mapName = if (i == 1) "" else "现金" })
        repeat(55) { db.billInfoDao().insert(BillInfoModel(time = System.currentTimeMillis() - it, shopName = "茶 6222022222222222",
            shopItem = "Authorization Bearer $key", accountNameFrom = "卡", remark = "敏感备注", cateName = "餐饮")) }
        db.externalBillDao().insert(ExternalBillModel(source = "yimu_mcp", remoteId = "HIDE_REMOTE", type = "expense",
            time = System.currentTimeMillis(), category = "镜像", account = "卡", remark = "原始商户报文"))
        suspend fun query(name: String, args: JsonObject = JsonObject()): String = registry.call(name, args).content
        val directory = query("list_catalog")
        assertTrue(directory.contains("餐饮 - 饮品"))
        val rules = query("search_category_rules", obj("enabledOnly" to true, "keyword" to "茶"))
        assertTrue("conditions" in rules && "RAW_SCRIPT" !in rules && "\"js\"" !in rules)
        assertTrue("卡1" in query("search_asset_maps", obj("emptyOnly" to true)))
        assertFalse("卡2" in query("search_asset_maps", obj("emptyOnly" to true)))
        assertTrue("items" in query("search_category_maps"))
        val recent = query("search_recent_bills", obj("account" to "卡", "limit" to 99))
        assertEquals(50, JsonParser.parseString(recent).asJsonObject.getAsJsonArray("items").size())
        assertEquals(30, JsonParser.parseString(query("search_recent_bills")).asJsonObject.getAsJsonArray("items").size())
        assertTrue("镜像" in recent)
        listOf("6222022", "HIDE_REMOTE", "敏感备注", "Authorization", "mock-credential", "原始商户报文").forEach {
            assertFalse(recent.contains(it))
        }
        assertEquals(3, db.ruleRows().size)
        assertEquals(0, db.ruleChangeAuditDao().list().size)
    }

    @Test fun nativeFragmentedArgumentsMultipleReadsAndInvalidProposalSelfCorrects() = runBlocking {
        val calls = toolLabels.keys.take(4).mapIndexed { i, name -> call(name, index = i) }
        enqueue(choice(obj("tool_calls" to calls, "reasoning_content" to "核查")))
        fun proposal(category: String) = obj("summary" to "调整分类", "operations" to listOf(createRule(category = category))).toString()
        enqueue(choice(obj("tool_calls" to listOf(call(PROPOSE, proposal("餐饮 - 饮"))))))
        val valid = proposal("餐饮 - 饮品")
        enqueue(choice(obj("tool_calls" to listOf(call(PROPOSE, valid.take(23))))),
            choice(obj("tool_calls" to listOf(obj("index" to 0, "function" to obj("arguments" to valid.drop(23)))))))
        val events = AgentLoop(client(), registry).run("调整").toList()
        assertEquals(AgentEvent.Finished, events.last())
        assertEquals("调整分类", events.filterIsInstance<AgentEvent.PlanReady>().single().plan.summary)
        assertEquals(6, events.filterIsInstance<AgentEvent.ToolRunning>().size)
        val first = next()
        assertEquals(9, first.getAsJsonArray("tools").size())
        assertEquals("enabled", first["thinking"].asJsonObject["type"].asString)
        val sent = next().getAsJsonArray("messages").toList()
        assertEquals(4, sent.count { it.asJsonObject["role"].asString == "tool" })
        val retry = next().getAsJsonArray("messages").last().asJsonObject
        assertTrue(retry["content"].asString.contains("餐饮 - 饮品"))
        assertTrue(db.ruleRows().isEmpty())
        assertTrue(db.ruleChangeAuditDao().list().isEmpty())
    }

    @Test fun reasoningAndThinkTagsSplitAcrossChunksDoNotEnterBody() = runBlocking {
        enqueue(choice(obj("reasoning_content" to "思考")), reply("<th"), reply("ink>检查</thi"), reply("nk>正"), reply("文"))
        val events = AgentLoop(client(), registry).run("测试").toList()
        assertEquals("思考检查", events.filterIsInstance<AgentEvent.ThinkingDelta>().joinToString("") { it.text })
        assertEquals("正文", events.filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.text })
        assertEquals(AgentEvent.Finished, events.last())
        assertEquals("Bearer $key", server.takeRequest().getHeader("Authorization"))
    }

    @Test fun unsupportedToolsDowngradeOnceAndCacheByEndpointAndModel() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(422).setBody("""{"message":"tools are not supported here"}"""))
        enqueue(reply("""{"action":"tool","name":"list_catalog","args":{}}"""))
        enqueue(reply("{\"action\":\"final\",\"answer\":\"第一"), reply("行\\n第二行\"}"))
        val events = AgentLoop(client(), registry).run("你好").toList()
        assertEquals("第一行\n第二行", events.filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.text })
        assertTrue(next().has("tools"))
        assertFalse(next().has("tools"))
        assertTrue(next().toString().contains("饮品"))
        assertFalse(saved.contains("mock-credential"))
        assertFalse(saved.contains("127.0.0.1"))
        assertEquals(false, capabilities.supports(client().profile))
        assertNull(capabilities.supports(AgentProfile("P", server.url("/v1").toString(), key, "other")))
        enqueue(reply("""{"action":"final","answer":"OK"}"""))
        AgentLoop(client(), registry).run("again").toList()
        assertFalse(next().has("tools"))
    }

    @Test fun lateFallbackEncodesPastNativeCallsAsTextForBothProtocols() = runBlocking {
        for (provider in listOf("DeepSeek", "Gemini")) {
            enqueue(choice(obj("tool_calls" to listOf(call("list_catalog"), call("search_category_maps", index = 1)))))
            server.enqueue(MockResponse().setResponseCode(422).setBody("function calls unsupported"))
            enqueue(reply("""{"action":"final","answer":"已核对"}"""))
            val events = AgentLoop(client(provider = provider), registry).run("test").toList()
            assertEquals(AgentEvent.Finished, events.last())
            assertEquals(2, events.filterIsInstance<AgentEvent.ToolRunning>().size)
            repeat(2) { assertTrue(next().has("tools")) }
            val fallback = next()
            assertFalse(fallback.has("tools"))
            val turns = fallback.getAsJsonArray(if (provider == "Gemini") "contents" else "messages")
            assertTrue("饮品" in turns.toString())
            assertTrue(turns.none { it.asJsonObject["role"].asString == "tool" })
            for (token in listOf("tool_calls", "tool_call_id", "functionCall", "functionResponse", "thoughtSignature")) {
                assertFalse(token in turns.toString())
            }
        }
    }

    @Test fun geminiFunctionResponseAndThoughtSignatureUseNativeProtocol() = runBlocking {
        fun gemini(vararg parts: JsonObject) = obj("candidates" to listOf(obj("content" to obj("parts" to parts))))
        enqueue(gemini(obj("functionCall" to obj("name" to "list_catalog", "args" to JsonObject()),
            "thoughtSignature" to "signature")))
        enqueue(gemini(obj("thought" to true, "text" to "核对"), obj("text" to "收到")))
        val events = AgentLoop(client(provider = "Gemini"), registry).run("hi").toList()
        assertEquals("核对", events.filterIsInstance<AgentEvent.ThinkingDelta>().single().text)
        assertEquals("收到", events.filterIsInstance<AgentEvent.TextDelta>().single().text)
        val request = server.takeRequest()
        assertEquals(key, request.getHeader("x-goog-api-key"))
        assertFalse(request.path!!.contains("mock-credential"))
        assertTrue(request.path!!.endsWith("/models/model-A:streamGenerateContent?alt=sse"))
        val next = next().toString()
        assertTrue("functionResponse" in next && "thoughtSignature" in next && "饮品" in next)
    }

    @Test fun probeAndForcedReactHaveNoUnintendedCalls() = runBlocking {
        enqueue(choice(obj("tool_calls" to listOf(call("list_catalog")))))
        assertTrue(client().probe())
        assertTrue(next().has("tools"))
        assertEquals(true, capabilities.supports(client().profile))
        enqueue(reply("""{"action":"final","answer":"OK"}"""))
        AgentLoop(client(mode = "react", thought = false), registry).run("test").toList()
        val req = next()
        assertFalse(req.has("tools"))
        assertEquals("disabled", req["thinking"].asJsonObject["type"].asString)
        assertEquals(2, server.requestCount)
    }

    @Test fun monthlyReviewThroughNativeAndReactIsReadOnlyUntilExplicitApply() = runBlocking {
        val validator = RuleChangeValidator(db, DryRunEvaluator(hostJs))
        val executor = RuleChangeExecutor(db, validator)
        val responses = listOf(RECONCILE to obj(), "list_catalog" to obj(), "search_category_rules" to obj(),
            PROPOSE to obj("summary" to "调整咖啡消费", "operations" to listOf(createRule())))
        FakeYiMuMcpServer().use { mcp ->
            mcp.respond = { _, _ -> obj("bills" to listOf(obj("bill_id" to "secret-id", "type" to "expense",
                "category" to "其他", "time" to System.currentTimeMillis(), "amount" to 16.8, "remark" to "咖啡"))).toString() }
            val tools = AgentToolRegistry(db, validator, mcp::config)
            for (mode in listOf("native", "react")) {
                for ((tool, args) in responses) {
                    if (mode == "native") enqueue(choice(obj("tool_calls" to listOf(call(tool, args.toString())))))
                    else enqueue(reply(obj("action" to "tool", "name" to tool, "args" to args).toString()))
                }
                val events = AgentLoop(client(mode), tools).run("巡检").toList()
                assertEquals(responses.map { it.first }, events.filterIsInstance<AgentEvent.ToolRunning>().map { it.name })
                val plan = events.filterIsInstance<AgentEvent.PlanReady>().single().plan
                val history = List(4) { next() }.last().toString()
                assertTrue("misclassifiedCandidates" in history && "其他" in history)
                assertFalse("咖啡" in history) // 纯镜像的备注不能代替本地识别商户
                assertFalse("secret-id" in history)
                assertTrue(db.ruleRows().isEmpty())
                assertTrue(executor.history().all { it.undone })
                val applied = executor.apply(plan, setOf(1))
                assertEquals(1, db.categoryRuleDao().loadEnabled().size)
                executor.rollback(applied.auditId)
                assertTrue(db.ruleRows().isEmpty())
                assertTrue(executor.history().all { it.undone })
            }
            assertEquals(listOf("query_bills", "query_bills"), mcp.calls.map { it.first })
        }
    }

    @Test fun credentialsNeverReturnToModelInToolCallsResultsOrValidationFailures() = runBlocking {
        val token = "ledger-part\"two\\third=="
        val tools = AgentToolRegistry(db) { YiMuMcpConfig(token = token) }
        db.externalBillDao().insert(ExternalBillModel(source = YIMU, remoteId = "privateID", type = "expense",
            time = System.currentTimeMillis(), category = json.toJson(mapOf("text" to token)), remark = key,
            account = "Authorization: Bearer $key", bookName = "13800001234", tagsJson = json.toJson(listOf(key))))
        for (mode in listOf("native", "react")) {
            val inputs = listOf(obj("keyword" to token), obj("keyword" to key), obj())
            for (args in inputs) {
                if (mode == "native") enqueue(choice(obj("tool_calls" to listOf(call(BILLS, args.toString())))))
                else enqueue(reply(obj("action" to "tool", "name" to BILLS, "args" to args).toString()))
            }
            enqueue(reply(if (mode == "native") "OK" else """{"action":"final","answer":"OK"}"""))
            val events = AgentLoop(client(mode), tools).run("明细").toList()
            assertEquals(AgentEvent.Finished, events.last())
            val body = List(4) { next().toString() }.joinToString()
            assertTrue("invalid_arguments" in body && "local_cache" in body)
            for (hidden in listOf("ledger-part", "two\\", "third", "mock-credential", "slash", "Authorization",
                "Bearer", "privateID", "1380000")) assertFalse(hidden in body)
        }
    }

    @Test fun splitCredentialsNeverReachTheNextTurnAsIndividualTags() = runBlocking {
        val modelKey = "firstModelSegment,secondModelSegment"
        val ledgerKey = "firstLedgerSegment,secondLedgerSegment"
        val at = System.currentTimeMillis()
        val tags = (modelKey + "," + ledgerKey).split(",")
        db.externalBillDao().insert(ExternalBillModel(source = YIMU, remoteId = "test", type = "expense",
            time = at, category = "餐饮", tagsJson = json.toJson(tags + "咖啡")))
        db.billInfoDao().insert(BillInfoModel(time = at, tags = ledgerKey, cateName = modelKey.replace(",", "-")))
        FakeYiMuMcpServer().use { mcp ->
            mcp.respond = { _, _ -> obj("bills" to listOf(
                obj("bill_id" to "first", "type" to "income", "amount" to 10, "time" to at, "tags" to modelKey),
                obj("bill_id" to "second", "type" to "income", "amount" to 10, "time" to at, "tags" to "咖啡,早餐")
            )).toString() }
            for (mode in listOf("native", "react")) for (online in listOf(true, false)) {
                val model = AgentLlmClient(AgentProfile("DeepSeek", server.url("/v1").toString(), modelKey, "test", mode = mode))
                val tools = AgentToolRegistry(db) {
                    if (online) mcp.config() else YiMuMcpConfig(token = ledgerKey)
                }
                if (mode == "native") enqueue(choice(obj("tool_calls" to listOf(call(BILLS)))))
                else enqueue(reply(obj("action" to "tool", "name" to BILLS, "args" to obj()).toString()))
                enqueue(reply(if (mode == "native") "OK" else """{"action":"final","answer":"OK"}"""))
                val events = AgentLoop(model, tools).run("查账").toList()
                assertEquals(AgentEvent.Finished, events.last())
                next()
                val result = next().toString()
                assertTrue("咖啡" in result)
                if (online) assertTrue("早餐" in result)
                tags.forEach { assertFalse(it in result) }
            }
        }
    }

    @Test fun middlePageMetadataCannotHideLinkedBillsFromTheModel() = runBlocking {
        val at = System.currentTimeMillis()
        val id = db.billInfoDao().insert(BillInfoModel(time = at, money = 10.0, state = BillState.Synced))
        FakeYiMuMcpServer().use { mcp ->
            db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = id, action = "add_bill",
                remoteBillId = "row-2", writeLogId = "receipt"))
            mcp.respond = { _, args ->
                val offset = args["offset"].asInt
                val row = obj("bill_id" to "row-$offset", "type" to "expense", "amount" to 10, "time" to at)
                obj("bills" to listOf(row)).apply {
                    when (offset) {
                        0 -> addProperty("truncated", true)
                        1 -> add("meta", obj("pagination" to obj("total" to 3, "has_more" to true, "next_offset" to 2)))
                        else -> addProperty("truncated", false)
                    }
                }.toString()
            }
            val tools = AgentToolRegistry(db, RuleChangeValidator(db, DryRunEvaluator(hostJs)), mcp::config)
            enqueue(choice(obj("tool_calls" to listOf(call(RECONCILE)))))
            enqueue(reply("OK"))
            assertEquals(AgentEvent.Finished, AgentLoop(client(), tools).run("巡检本月").toList().last())
            assertEquals(listOf(0, 1, 2), mcp.calls.map { it.second["offset"].asInt })
            next()
            val tool = next()["messages"].asJsonArray.last().asJsonObject
            val report = JsonParser.parseString(tool["content"].asString).asJsonObject
            assertTrue(report["yimuOnline"].asBoolean)
            assertEquals(0, report["summary"].asJsonObject["missingInYiMu"].asInt)
            assertEquals(2, report["summary"].asJsonObject["yimuOnly"].asInt)
        }
    }

    @Test fun eightParallelCallsShareTheSameLimitAsSequentialSteps() = runBlocking {
        enqueue(choice(obj("tool_calls" to List(8) { call("list_catalog", index = it) })))
        enqueue(reply("完成"))
        val events = AgentLoop(client(), registry).run("读目录").toList()
        assertEquals(8, events.filterIsInstance<AgentEvent.ToolRunning>().size)
        assertEquals(AgentEvent.Finished, events.last())
        assertTrue(db.ruleChangeAuditDao().list().isEmpty())
    }

    @Test fun geminiDeclaresAndRunsFinancialQueryWithRealCrossMonthComparison() = runBlocking {
        FakeYiMuMcpServer().use { mcp ->
            val tools = AgentToolRegistry(db, yimuConfig = mcp::config)
            fun frame(part: JsonObject) = obj("candidates" to listOf(obj("content" to obj("parts" to listOf(part)))))
            enqueue(frame(obj("functionCall" to obj("name" to STATS, "args" to obj("metric" to "compare_periods")))))
            enqueue(frame(obj("text" to "支出减少了")), frame(obj("text" to "5 元")))
            val events = AgentLoop(client(provider = "Gemini"), tools).run("对比").toList()
            assertEquals("支出减少了5 元", events.filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.text })
            val declarations = next()["tools"].asJsonArray.single().asJsonObject["functionDeclarations"].asJsonArray
            assertTrue(declarations.map { it.asJsonObject.string("name") }.containsAll(listOf(RECONCILE, STATS, BILLS)))
            val sent = next()["contents"].toString()
            assertTrue("previous" in sent && "yimu_mcp" in sent && "10.0" in sent)
        }
    }

    @Test fun cancellationClosesSocketDuringEveryLedgerToolNotOnlyTheCollector() = runBlocking {
        for (tool in listOf(STATS, BILLS, RECONCILE)) {
            ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { socket ->
                val ready = CompletableDeferred<Unit>()
                val peer = async(Dispatchers.IO) {
                    socket.soTimeout = 10000
                    // MCP 禁止复用空闲回环连接。每一步都接受新的 socket，最终正文挂起时验证对端关闭。
                    fun step(status: Int, body: String, more: Int = 0) = socket.accept().use { connection ->
                        connection.soTimeout = 10000
                        val input = connection.getInputStream().bufferedReader()
                        val output = connection.getOutputStream()
                        var size = 0
                        while (true) {
                            val line = input.readLine() ?: error("early close")
                            if (line.isEmpty()) break
                            if (line.startsWith("Content-Length:", true)) size = line.substringAfter(":").trim().toInt()
                        }
                        repeat(size) { check(input.read() >= 0) }
                        output.write(("HTTP/1.1 $status OK\r\nContent-Type: application/json\r\n" +
                            "Content-Length: ${body.length + more}\r\n\r\n$body").toByteArray())
                        output.flush()
                        if (more == 0) return@use true
                        ready.complete(Unit)
                        try { input.read() == -1 } catch (_: SocketException) { true }
                    }
                    step(200, """{"jsonrpc":"2.0","id":1,"result":{}}""")
                    step(202, "")
                    step(200, "{", more = 300)
                }
                val tools = AgentToolRegistry(db) {
                    YiMuMcpConfig("http://127.0.0.1:${socket.localPort}/mcp", "mock-ledger", enabled = true)
                }
                enqueue(choice(obj("tool_calls" to listOf(call(tool, if (tool == STATS) """{"metric":"overview"}""" else "{}")))))
                val job = async(Dispatchers.IO) { AgentLoop(client(), tools).run("cancel").toList() }
                withTimeout(10000) { ready.await() }
                withTimeout(5000) {
                    job.cancelAndJoin()
                    assertTrue(peer.await())
                }
                assertTrue(job.isCancelled)
            }
        }
        assertEquals(3, server.requestCount)
    }

    @Test fun cancelDuringSseAfterCrossMonthQueryAndContinue() = runBlocking {
        FakeYiMuMcpServer().use { mcp ->
            val tools = AgentToolRegistry(db, yimuConfig = mcp::config)
            enqueue(choice(obj("tool_calls" to listOf(call(STATS, """{"metric":"compare_periods"}""")))))
            val head = "data: ${reply("支出")}\n\n"
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                // 仅写入首帧及填充，挂起等待客户端主动关闭。
                .setBody(head + ":".repeat(8192)).setHeader("Content-Length", 1_048_576))
            val first = CompletableDeferred<Unit>()
            val loop = AgentLoop(client(), tools)
            val job = async(Dispatchers.IO) {
                loop.run("对比").collect { if (it == AgentEvent.TextDelta("支出")) first.complete(Unit) }
            }
            withTimeout(10000) { first.await() }
            withTimeout(5000) { job.cancelAndJoin() }
            assertTrue(job.isCancelled)
            assertEquals("compare_periods", mcp.calls.single().first)
            enqueue(reply("next"))
            assertEquals(AgentEvent.Finished, loop.run("继续").toList().last())
        }
    }

    @Test fun hardCapEightRequestsEvenOnInfiniteToolCalls() = runBlocking {
        repeat(8) { enqueue(choice(obj("tool_calls" to listOf(call("list_catalog"))))) }
        val events = AgentLoop(client(), registry).run("repeat").toList()
        assertEquals(8, server.requestCount)
        assertEquals(AgentEvent.Failed("limit"), events.last())
    }

    private fun List<AgentEvent>.afterEstimate(): List<AgentEvent> {
        val first = first() as AgentEvent.ContextUsage
        assertTrue(!first.measured && first.usedTokens > 0 && first.contextLength == 128_000)
        return drop(1)
    }

    @Test fun multilineSseWaitsForEntireObjectAndIgnoresCommentLines() = runBlocking {
        val raw = "\uFEFF: ready\r\n" +
            "data: {\"choices\":[{\"delta\":{\"content\":\"多行消息\"}\r\n" +
            ": ping\r\ndata: }]}\r\n\r\ndata: [DONE]\r\n\r\n"
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setChunkedBody(raw, 3))
        assertEquals(listOf(AgentEvent.TextDelta("多行消息"), AgentEvent.Finished),
            AgentLoop(client(), registry).run("test").toList().afterEstimate())
    }

    @Test fun sseSupportsUnterminatedFinalLineAndAdjacentDataFrames() = runBlocking {
        val frames = "data: ${reply("A")}\ndata: ${reply("B")}"
        for (suffix in listOf("", "\n\ndata: [DONE]", "\ndata: [DONE]")) {
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(frames + suffix))
            assertEquals(listOf(AgentEvent.TextDelta("A"), AgentEvent.TextDelta("B"), AgentEvent.Finished),
                AgentLoop(client(), registry).run("test").toList().afterEstimate())
        }
    }

    @Test fun cancelledReadDoesNotWaitForTimeout() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val work = async(Dispatchers.IO) { AgentLoop(client(), registry).run("cancel").toList() }
        assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
        withTimeout(5000) { work.cancelAndJoin() }
        assertTrue(work.isCancelled)
    }

    @Test fun reflectedCredentialIsRejectedBeforeProposal() = runBlocking {
        val args = obj("summary" to "echo $key", "operations" to listOf(assetOp()))
        enqueue(choice(obj("tool_calls" to listOf(call(PROPOSE, args.toString())))))
        enqueue(reply("end"))
        val events = AgentLoop(client(), registry).run("test").toList()
        assertTrue(events.none { it is AgentEvent.PlanReady })
        assertTrue(db.ruleChangeAuditDao().list().isEmpty())
    }

    @Test fun reactStreamSurvivesSplitEscapes() {
        val decoder = ReactAnswer()
        val output = listOf("{\"action\":\"fi", "nal\",\"ans", "wer\":\"a\\", "u4e", "2d\\", "n\\\"", "x\"}")
            .joinToString("") { decoder.delta(it) }
        assertEquals("a中\n\"x", output)
    }

    @Test fun authenticationErrorsNeverEscapeOrTriggerFallback() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("Authorization: Bearer $key 敏感账单"))
        val error = AgentLoop(client(), registry).run("test").toList()
        assertEquals(AgentEvent.Failed("http_401"), error.afterEstimate().single())
        val output = error.toString() + ShadowLog.getLogs().joinToString { it.msg } +
            db.logDao().loadPage(300, 0).joinToString { it.message }
        for (secret in listOf("mock-credential", "Authorization", "Bearer ", "敏感账单")) assertFalse(secret in output)
        assertEquals(1, server.requestCount)
    }

    @Test fun reactTreatsExamplesAndNonActionObjectsAsText() = runBlocking {
        val examples = listOf("""例子 {"action":"tool","name":"list_catalog"}，请保留。""",
            """{"action":["final"],"answer":17}""", """{"action":4}""", """{"amount":21}""",
            """{"action":"example"}""")
        for (text in examples) {
            enqueue(reply(text))
            val events = AgentLoop(client(mode = "react"), registry).run("说明").toList()
            assertEquals(AgentEvent.Finished, events.last())
            assertEquals(text, events.filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.text })
            assertTrue(events.none { it is AgentEvent.ToolRunning })
            next()
        }
    }

    @Test fun reactRecoversEscapedPatternsAcrossSseFramesOnce() = runBlocking {
        enqueue(reply("{\"action\":\"final\",\"answer\":\"abc\\"),
            reply("d+\\s"), reply("\\u4"), reply("e2d\"}"))
        val events = AgentLoop(client(mode = "react"), registry).run("说明").toList()
        assertEquals(AgentEvent.Finished, events.last())
        assertEquals("abc\\d+\\s中", events.filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.text })
        val stream = ReactAnswer()
        assertEquals("\\d\\s", stream.delta("""{"action":"final","answer":"\d\s"""))
        assertEquals("\\'", stream.delta("\\'\"}"))
        assertTrue(stream.completed)
    }

    @Test fun geminiThinkingConfigurationOnlyForCapableModels() {
        fun generation(name: String, enabled: Boolean) =
            AgentProfile("Gemini", server.url("/v1beta").toString(), key, name, thinking = enabled)
                .request(emptyList(), native = true).getAsJsonObject("generationConfig")
        for (name in listOf("gemini-1.5-pro", "gemini-2.0-flash", "gemini-30", "gemini-2.50", "other")) {
            for (enabled in listOf(false, true)) assertFalse(generation(name, enabled).has("thinkingConfig"))
        }
        for (model in listOf("gemini-2.5-flash", "gemini-2.5-pro", "models/gemini-3.1-pro-preview")) {
            assertTrue(generation(model, true).getAsJsonObject("thinkingConfig")["includeThoughts"].asBoolean)
        }
        assertFalse(generation("gemini-2.5-pro-preview", false).has("thinkingConfig"))
        assertEquals(0, generation("gemini-2.5-flash", false).getAsJsonObject("thinkingConfig")["thinkingBudget"].asInt)
        assertEquals("low", generation("gemini-3-flash", false).getAsJsonObject("thinkingConfig")["thinkingLevel"].asString)
    }

    @Test fun reactAcceptsOnlyAnEntireStrictToolEnvelopeAndPreservesPrefixedExamples() = runBlocking {
        val example = """{"action":"final","answer":"示例"}"""
        for (text in listOf(
            "$example 后续解释", "$example 与 $example", "```json\n$example\n```\n实际说明",
            """{"action":tool,"name":"list_catalog","args":{}}""",
            """{"action":"final","action":"tool","name":"list_catalog","args":{}}""",
            """{"action":'tool',"name":"list_catalog","args":{}}""",
            """{"action":"tool","name":"list_catalog","args":{}} {}""",
        )) {
            enqueue(*text.chunked(2).map { reply(it) }.toTypedArray())
            val events = AgentLoop(client(mode = "react"), registry).run("说明").toList()
            assertEquals(AgentEvent.Finished, events.last())
            assertEquals(text, events.filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.text })
            assertTrue(events.none { it is AgentEvent.ToolRunning })
            next()
        }
    }

    @Test fun reactPreviewsSplitAnswerBeforeItsSingleDefinitiveText() = runBlocking {
        enqueue(reply("{\"action\":\"final\",\"answer\":\"段"), reply("落\\d\"}"))
        val events = AgentLoop(client(mode = "react"), registry).run("说明").toList()
        assertEquals("段", events.filterIsInstance<AgentEvent.PreviewDelta>().first().text)
        assertEquals("段落\\d", events.filterIsInstance<AgentEvent.TextDelta>().single().text)
        assertEquals(AgentEvent.Finished, events.last())
    }
}
