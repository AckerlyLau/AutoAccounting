package org.ezbook.server.agent

import androidx.room.withTransaction
import com.google.gson.Gson
import com.google.gson.JsonParser
import org.ezbook.server.log.redactSensitiveFields
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import okhttp3.Dns
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.*
import org.ezbook.server.ledger.yimu.*
import org.ezbook.server.refund.RefundExecutor
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.time.YearMonth
import java.util.concurrent.TimeUnit

class AgentBoundariesTest : CoreTestBase() {
    private val time = System.currentTimeMillis() - 2
    private val month = YearMonth.now()
    private val row = BillInfoModel(money = 10.0, type = BillType.Expend, time = time,
        cateName = "原分类", bookName = "日常", shopName = "咖啡店", accountNameFrom = "私密账户",
        remark = "测试人甲住示例路9号，取件码123456", tags = "甲", state = BillState.Synced)
    private val reader = YiMuLedgerReader(YiMuMcpConfig(enabled = false))
    private suspend fun overview() = JsonParser.parseString(AgentToolRegistry(db)
        .call(STATS, obj("metric" to "overview", "month" to month.toString())).content).asJsonObject
    private suspend fun rows() = reader.listGrouped(year = month.year, month = month.monthValue)
        .also { assertTrue(it.degraded) }.groups.flatMap { it.bills }

    @Test fun offlineProjectionRespectsExclusionAndDistinctTagSets() = runBlocking<Unit> {
        db.billInfoDao().insert(row)
        db.externalBillDao().insert(row.localRow().copy(source = "yimu_mcp", remoteId = "Y1", isExcluded = true))
        assertEquals(2, rows().size)
        assertEquals(1, overview()["count"].asInt)
        db.externalBillDao().insert(row.localRow().copy(source = "yimu_mcp", remoteId = "Y2", tagsJson = """["乙"]"""))
        assertEquals(3, rows().size)
        assertEquals(20.0, overview()["expense"].asDouble, 0.0)
        assertEquals(20.0, reader.monthlyStats(month.year, month.monthValue)["expense"]!!, 0.0)
    }

    @Test fun adjustedRefundIsSubtractedOnceAndFullAdjustmentDisappears() = runBlocking<Unit> {
        val original = row.localRow().copy(source = "yimu_mcp", remoteId = "X", money = 80.0, refundedAmount = 20.0)
        db.externalBillDao().insert(original)
        db.billInfoDao().insert(row.copy(type = BillType.IncomeRefund, id = 42, money = 20.0))
        val first = RefundMatchModel(strategy = RefundExecutor.A, status = "applied", refundAmount = 20.0,
            localBillId = 42, targetRemoteId = "X", matchType = "partial")
        db.refundMatchDao().insert(first)
        assertEquals(60.0, rows().single().money, 0.0)
        assertEquals(60.0, overview()["expense"].asDouble, 0.0)
        assertEquals(60.0, reader.monthlyStats(month.year, month.monthValue)["expense"]!!, 0.0)
        db.refundMatchDao().insert(first.copy(localBillId = 43, matchType = "full", refundAmount = 60.0))
        assertEquals(0, rows().size)
        assertEquals(0, overview()["count"].asInt)
        assertEquals(80.0, db.externalBillDao().find("yimu_mcp", "X")!!.money, 0.0)
    }

    @Test fun noRawCurrencyMixOrPrivateBodyInModelSamples() = runBlocking<Unit> {
        val foreign = row.copy(currency = """{"code":"USD","baseCurrency":"CNY","rate":7.0}""")
        val wrong = row.copy(currency = """{"code":"USD","baseCurrency":"EUR","rate":0.9}""")
        db.billInfoDao().insert(row)
        db.billInfoDao().insert(foreign)
        db.billInfoDao().insert(wrong)
        val result = overview()
        assertEquals(80.0, result["expense"].asDouble, 0.0)
        assertEquals(1, result["missingRateCount"].asInt)
        assertEquals(80.0, reader.monthlyStats(month.year, month.monthValue)["expense"]!!, 0.0)
        for (name in listOf(BILLS, RECONCILE, "search_recent_bills")) {
            val text = AgentToolRegistry(db).call(name, obj()).content
            for (marker in listOf("示例路", "123456", row.accountNameFrom)) assertFalse(text.contains(marker))
        }
        FakeYiMuMcpServer().use { server ->
            val ledger = YiMuAdapter { server.config() }
            val options = org.ezbook.server.ledger.LedgerSyncOptions()
            assertTrue(ledger.syncBill(foreign, options) { false }.success)
            assertEquals(70.0, server.last("add_bill").number("amount"), 0.0)
            assertFalse(ledger.syncBill(wrong, options) { false }.success)
            assertEquals(1, server.calls.size)
        }
    }

    @Test fun harmlessUrlsAndMentionsSurviveButCredentialsAreMaskedInline() {
        val privacy = AgentPrivacy("secret+key", "private-token")
        val safe = "联系 a@company.test 或 @客服 查询 https://bank.invalid/help"
        assertEquals(safe, privacy.conversation(safe))
        for (piece in listOf("Authorization: Basic Sj3def=", "Authorization: Bearer Sj3def=",
            "password=Sj3def=", "https://user:Sj3def=@bank.invalid/", "https://bank.invalid/?token=Sj3def=",
            "secret%2Bkey", "private-token", "api_key=Sj3def=")) {
            val text = privacy.conversation("核对 $piece 消费")
            assertTrue(text.startsWith("核对") && text.endsWith("消费"))
            assertFalse(listOf("Sj3def", "user:", "secret", "private-token").any { it in text })
        }
        assertEquals("验证码 ***", sampleText("验证码 123456"))
    }

    @Test fun diagnosticFieldsKeepOnlyTheSafeSurroundingTextAcrossEncodingLayers() {
        val gson = Gson()
        val safe = "app%20startup+time=50% +foo%20message mixed\\u0020escapes"
        assertEquals(safe, redactSensitiveFields(safe, true))
        for (name in listOf("password", "apiKey", "token", "口令", "密钥", "令牌",
            "sms", "rawText", "remark", "accountNameFrom", "shop_item", "商户", "短信正文")) {
            val plain = gson.toJson(mapOf(name to "alpha+\\\"b TailMarker"))
            val percent = plain.replace("\"", "%22").replace(":", "%3A")
            for (item in listOf(plain, gson.toJson(plain), gson.toJson(gson.toJson(plain)),
                percent, "$name=a%20value TailMarker", "$name='foo\\' TailMarker'")) {
                val result = redactSensitiveFields("step=1 $item; status=ok", true)
                assertTrue(result.startsWith("step=1 ") && result.endsWith("; status=ok"))
                assertFalse(name, "TailMarker" in result || "alpha" in result)
            }
        }
    }

    @Test fun conversationPreservesQuestionAndBenignAccountsAfterInlineCredentials() {
        val privacy = AgentPrivacy("synthetic+known", "synthetic-two")
        val safe = "查询账户:信用卡，备注=饭钱 参见 https://bank.invalid/help 与 a@company.test"
        assertEquals(safe, privacy.conversation(safe))
        for (input in listOf("Authorization: Bearer TailMarker", "Basic TailMarker",
            "Bearer+TailMarker", "api+key%3DTailMarker", "token='alpha\\' TailMarker'",
            "密钥：TailMarker", "口令=TailMarker", "令牌:TailMarker",
            """%7B%22password%22%3A%22a b TailMarker%22%7D""")) {
            val result = privacy.conversation("对比 $input，本月支出变化")
            assertTrue(result.startsWith("对比 ") && result.endsWith("，本月支出变化"))
            assertFalse("TailMarker" in result)
        }
    }

    @Test fun registeredSecretsAndFieldMasksAreUnionedBeforeEitherCanCutTheOther() {
        for (separator in listOf(" ", ",", ";", "+", "&")) {
            for (secret in listOf("leftPart${separator}TailMarker", "x${separator}ZY")) {
                val privacy = AgentPrivacy(secret, "")
                val forms = org.ezbook.server.log.credentialForms(secret)
                for (prefix in listOf("Bearer ", "Authorization: Bearer ", "password=")) {
                    val text = "核对 $prefix$secret，本月消费"
                    assertEquals("核对 ***，本月消费", privacy.conversation(text))
                }
                for (prefix in listOf("Bearer ", "Authorization: Bearer ", "remark=")) {
                    val text = "step=1 $prefix$secret; status=ok"
                    assertEquals("step=1 ***; status=ok", redactSensitiveFields(text, true, forms))
                }
            }
        }
        val secret = "synthetic-percent%20=\"mark\\word"
        val encoded = java.net.URLEncoder.encode(Gson().toJson(secret), "UTF-8")
        assertEquals("***", redactSensitiveFields(encoded, true, org.ezbook.server.log.credentialForms(secret)))
        val harmless = "联系 a@example.org，查看 https://key.example/help 的关键字"
        assertEquals(harmless, AgentPrivacy("a", "key").conversation(harmless))
        assertEquals("longP7Rtext ***", redactSensitiveFields("longP7Rtext P7R", true, listOf("P7R")))
    }

    @Test fun escapedFieldTailsNeverReachTheModelFromAnyConversationRole() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ok"}}]}"""))
            val profile = AgentProfile("openai", server.url("/v1").toString(), "synthetic-secret", "model")
            val gson = Gson()
            fun field(name: String) = gson.toJson(mapOf(name to "first\"value TailMarker"))
            val history = ConversationPair("旧问题 ${gson.toJson(field("token"))} 结束",
                "旧回复 ${field("password")} 继续")
            AgentLoop(AgentLlmClient(profile), AgentToolRegistry(db))
                .run("新问题 ${field("apiKey")}，请查询", listOf(history)).toList()
            val sent = server.takeRequest(3, TimeUnit.SECONDS)!!.body.readUtf8()
            for (word in listOf("旧问题", "结束", "旧回复", "继续", "新问题", "，请查询")) {
                assertTrue(word in sent)
            }
            assertFalse("TailMarker" in sent || "first\\\"" in sent)
        }
    }

    @Test fun nestedQuotedDiagnosticsAndAuthorizationObjectsStayMaskedOnTheWire() = runBlocking<Unit> {
        val gson = Gson()
        val body = mapOf("nested" to listOf(mapOf("token" to "AlphaMarker\\\", comma; space TailMarker")))
        val json = gson.toJson(body)
        for (field in listOf(json, gson.toJson(json), java.net.URLEncoder.encode(json, "UTF-8"))) {
            val diagnostic = redactSensitiveFields("before body=message $field; status=ok", true)
            assertTrue(diagnostic.startsWith("before ") && diagnostic.endsWith("; status=ok"))
            assertFalse("AlphaMarker" in diagnostic || "TailMarker" in diagnostic)
        }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ok"}}]}"""))
            val profile = AgentProfile("openai", server.url("/v1").toString(), "synthetic-secret", "model")
            val history = ConversationPair("旧问题 Authorization: $json，继续", "旧回复 Authorization: ${gson.toJson(json)}，结束")
            AgentLoop(AgentLlmClient(profile), AgentToolRegistry(db))
                .run("新问题 ${gson.toJson(mapOf("authorization" to body))}，请查询", listOf(history)).toList()
            val text = server.takeRequest(3, TimeUnit.SECONDS)!!.body.readUtf8()
            for (word in listOf("旧问题", "，继续", "旧回复", "，结束", "新问题", "，请查询")) assertTrue(word in text)
            assertFalse("AlphaMarker" in text || "TailMarker" in text)
        }
    }

    @Test fun dualStackPrefersTheIpv4MockAndStopImmediatelyAllowsNextRequest() = runBlocking<Unit> {
        val ipv4 = InetAddress.getByName("127.0.0.1")
        val v6 = InetAddress.getByName("::1")
        val dns = AgentDns(object : Dns {
            override fun lookup(hostname: String) = listOf(v6, ipv4)
        })
        assertEquals(listOf(ipv4), dns.lookup("localhost"))
        assertEquals(listOf(v6, ipv4), dns.lookup("example.invalid"))
        MockWebServer().use { server ->
            server.start(ipv4, 0)
            val client = AgentLlmClient(AgentProfile("ChatGPT", "http://localhost:${server.port}", "fake", "m"))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ready"}}]}"""))
            val first = launch(Dispatchers.IO) { client.stream("one").toList() }
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            withTimeout(5000) {
                first.cancelAndJoin()
                assertTrue(AgentDelta.Text("ready") in client.stream("two").toList())
            }
        }
    }

    @Test fun nullableToolFragmentsDoNotBreakEitherProtocol() {
        val reply = ModelReply(true)
        for (line in listOf("""{"error":null,"choices":[null],"candidates":[null]}""",
            """{"choices":[{"delta":null,"message":{"tool_calls":[null,{"index":null,"function":{"name":"catalog","arguments":null}}]}}]}""",
            """{"candidates":[{"content":{"parts":[null,{"functionCall":null},{"text":"ok","thought":null}]}}]}""")) {
            reply.frame(JsonParser.parseString(line).asJsonObject) {}
        }
        assertEquals("catalog", reply.calls.single().name)
        assertEquals("ok", reply.body.toString())
    }

    @Test fun invalidExistingScriptIsIsolatedFromTheOtherRules() = runBlocking<Unit> {
        db.seedDirectory()
        for (source in listOf("throw new Error('old')", "if (")) db.categoryRuleDao().insert(CategoryRuleModel().apply { js = source })
        db.billInfoDao().insert(row)
        val plan = RuleChangeValidator(db, DryRunEvaluator(hostJs)).propose("增加", listOf(createRule()))
        assertEquals(1, plan.changes.single().impact.hits)
    }

    @Test fun quickJsNeverHoldsTheWriteLockAndRacingRuleChangesAbortCommit() = runBlocking<Unit> {
        db.seedDirectory()
        db.billInfoDao().insert(row)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var slow = false
        val validator = RuleChangeValidator(db, DryRunEvaluator(RuleScriptEngine { code, data ->
            if (slow) { entered.complete(Unit); release.await() }
            hostJs.evaluate(code, data)
        }))
        val plan = validator.propose("试跑", listOf(createRule()))
        slow = true
        val apply = async(Dispatchers.IO) { runCatching { RuleChangeExecutor(db, validator).apply(plan, setOf(1)) } }
        try {
            withTimeout(5000) { entered.await() }
            withTimeout(2000) { db.withTransaction {
                db.billInfoDao().insert(row.copy(money = 4.0))
                db.categoryMapDao().insert(CategoryMapModel().apply { name = "A"; mapName = "B" })
            } }
        } finally { release.complete(Unit) }
        assertEquals("stale", (apply.await().exceptionOrNull() as RuleValidationError).field)
        assertTrue(db.ruleChangeAuditDao().list(10, 0).isEmpty())
    }
}
