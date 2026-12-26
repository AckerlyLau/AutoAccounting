package net.ankio.auto.ui.screen.agent

import android.os.Bundle
import android.os.Looper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import net.ankio.auto.R
import net.ankio.auto.storage.Logger
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.field
import net.ankio.auto.ui.nav.AppNavigator
import net.ankio.auto.ui.page.AiAssistantChatPage
import net.ankio.auto.ui.page.settings.AgentSettings
import net.ankio.auto.ui.page.settings.AiConfigPage
import net.ankio.auto.ui.screen.common.ConfirmTags
import net.ankio.auto.ui.screen.intro.ai.AiFormTags
import net.ankio.auto.ui.screen.intro.ai.AiViewModel
import net.ankio.auto.ui.screen.mapping.MappingTab
import net.ankio.auto.ui.screen.prefs.PrefsTags
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.AssetsModel
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class AgentChatPageTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()
    private var destination = 0
    private val nav = object : AppNavigator {
        override fun navigate(dest: Int, args: Bundle?) { destination = dest }
        override fun back() {}
    }

    @Before fun prepare() {
        ToastUtils.init(app)
        PrefManager.agentUseCustomModel = true
        PrefManager.agentApiModel = "custom-m"
        PrefManager.agentApiUri = license.url("/v1").toString()
        PrefManager.agentApiKey = "test-agent-\"credential\\escape=="
        runBlocking { db.assetsDao().insert(AssetsModel().apply { name = "现金" }) }
    }

    private fun open(tab: MappingTab? = null) {
        val page = AiAssistantChatPage()
        if (tab != null) page.arguments = AiAssistantChatPage.args(tab)
        compose.setContent { page.Render(nav) }
        waitUntil { compose.onAllNodesWithText("custom-m", substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun waitUntil(test: () -> Boolean) = compose.waitUntil(8000) {
        shadowOf(Looper.getMainLooper()).idle()
        test()
    }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun click(tag: String) {
        waitUntil { exists(tag) }
        compose.onNodeWithTag(tag).performScrollTo().performClick()
    }

    private fun proposalResponse(): MockResponse {
        val args = """{"summary":"映射测试","operations":[
            {"type":"UPSERT_ASSET_MAP","name":"银联","mapName":"现金"},
            {"type":"UPSERT_ASSET_MAP","name":"离线卡","mapName":"现金"}]}"""
        val call = """{"id":"t1","type":"function","function":{"name":"propose_rule_changes","arguments":${Gson().toJson(args)}}}"""
        return MockResponse().setBody("""{"choices":[{"message":{"reasoning_content":"仅测试推理块","tool_calls":[$call]}}]}""")
    }

    private fun sendProposal(enqueue: Boolean = true) {
        if (enqueue) license.enqueue(proposalResponse())
        compose.field("agent:input").performTextInput("帮我调一下")
        compose.onNodeWithTag("agent:send").performClick()
        waitUntil { exists("agent:apply") }
    }

    private fun tool(name: String) {
        val args = if (name == "query_yimu_stats") """{"metric":"compare_periods"}""" else "{}"
        val call = """{"id":"t1","type":"function","function":{"name":"$name","arguments":${Gson().toJson(args)}}}"""
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"tool_calls":[$call]}}]}"""))
    }

    private fun example(resource: Int) {
        val prompt = app.getString(resource)
        compose.onNodeWithText(prompt).performScrollTo().performClick()
        compose.field("agent:input").assertTextContains(prompt)
    }

    @Test fun bothFinanceExamplesPopulateTheDraftAndUseTheSameChat() {
        open()
        for ((name, resource) in listOf("query_yimu_stats" to R.string.agent_example_compare,
            "reconcile_ledger" to R.string.agent_example_reconcile)) {
            val before = license.requestCount
            example(resource)
            assertEquals(before, license.requestCount)
            tool(name)
            license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"本地缓存"}}]}"""))
            compose.onNodeWithTag("agent:send").performClick()
            waitUntil {
                compose.onAllNodesWithText("本地缓存").fetchSemanticsNodes().isNotEmpty() && exists("agent:send")
            }
            compose.onNodeWithText("本地缓存").assertExists()
            assertTrue(requireNotNull(license.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8().contains(app.getString(resource)))
            assertTrue(requireNotNull(license.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8().contains("local_cache"))
            compose.onNodeWithTag("agent:clear").performClick()
        }
    }

    @Test fun eachLedgerLookupShowsProgressAndStopsWithoutAFollowUpRequest() {
        open()
        PrefManager.yimuMcpEnabled = true
        PrefManager.yimuMcpUrl = license.url("/mcp").toString()
        for ((name, status) in listOf("query_yimu_stats" to R.string.agent_stats,
            "query_yimu_bills" to R.string.agent_bills, "reconcile_ledger" to R.string.agent_reconcile)) {
            PrefManager.yimuMcpToken = "mock-$name"
            tool(name)
            license.enqueue(MockResponse().setBody("""{"id":1,"jsonrpc":"2.0","result":{}}"""))
            license.enqueue(MockResponse().setResponseCode(202))
            // 持续发送未完成的正文，避免把 MCP 读超时错认成主动取消。
            license.enqueue(MockResponse().setBody(" ".repeat(256 * 1024)).throttleBody(8192, 500, TimeUnit.MILLISECONDS))
            val before = license.requestCount
            compose.field("agent:input").performTextInput("巡检")
            compose.onNodeWithTag("agent:send").performClick()
            waitUntil {
                license.requestCount == before + 4 &&
                    compose.onAllNodesWithText(app.getString(status)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(app.getString(status)).assertExists()
            compose.onNodeWithTag("agent:stop").performClick()
            waitUntil { exists("agent:send") }
            compose.onNodeWithText(app.getString(status)).assertDoesNotExist()
            assertEquals(before + 4, license.requestCount)
        }
        sendProposal()
    }

    @Test fun stopAfterFirstFinancialSseChunkAllowsNewMessage() {
        open()
        example(R.string.agent_example_compare)
        tool("query_yimu_stats")
        val frame = """data: {"choices":[{"delta":{"content":"对比结果"}}]}""" + "\n\n"
        license.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
            // 只发首帧并保持连接，剩余字节永远不会到达。
            .setBody(frame + ":".repeat(8192)).setHeader("Content-Length", 1_048_576))
        compose.onNodeWithTag("agent:send").performClick()
        waitUntil { compose.onAllNodesWithText("对比结果").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("agent:stop").performClick()
        waitUntil { exists("agent:send") }
        sendProposal()
    }

    @Test fun contextualPromptModelChipAndVoiceUnavailable() {
        open(MappingTab.Asset)
        compose.field("agent:input").assertTextContains(app.getString(MappingTab.Asset.title), substring = true)
        compose.onNodeWithTag("agent:voice").performClick()
        assertEquals(app.getString(R.string.agent_voice_error), ShadowToast.getTextOfLatestToast())
        compose.onNodeWithTag("agent:model").performClick()
        assertEquals(R.id.aiConfigPage, destination)
        assertEquals(0, license.requestCount)
    }

    @Test fun proposalIsReadOnlyUntilConfirmedSelectionAndCardRollback() {
        open()
        sendProposal()
        compose.onNodeWithText("仅测试推理块").assertDoesNotExist()
        click("agent:thinking")
        compose.onNodeWithText("仅测试推理块").assertExists()
        click("agent:thinking")
        assertTrue(runBlocking { db.assetsMapDao().list().isEmpty() })
        click("agent:select:2")
        click("agent:apply")
        waitUntil { exists("agent:undo") }
        assertEquals("银联", runBlocking { db.assetsMapDao().list().single().name })
        click("agent:undo")
        waitUntil { exists("agent:undone") }
        assertTrue(runBlocking { db.assetsMapDao().list().isEmpty() && db.ruleChangeAuditDao().list().single().undone })
    }

    @Test fun historyOutlivesSessionAndCanUndoBatch() {
        open()
        sendProposal()
        click("agent:apply")
        waitUntil { exists("agent:undo") }
        compose.onNodeWithTag("agent:clear").performClick()
        compose.onNodeWithTag("agent:history").performClick()
        val audit = runBlocking { db.ruleChangeAuditDao().list().single() }
        click("agent:rollback:${audit.id}")
        compose.onNodeWithTag(ConfirmTags.OK).performClick()
        waitUntil { runBlocking { db.ruleChangeAuditDao().get(audit.id)!!.undone } }
        assertTrue(runBlocking { db.assetsMapDao().list().isEmpty() })
    }

    @Test fun stopCancelsUnresponsiveConnectionAndAllowsAnotherMessage() = cancelAndResend(false)

    @Test fun laterRequestDispatchedBeforeCancelledRequestReturns() = cancelAndResend(true)

    private fun cancelAndResend(reverse: Boolean) {
        // The server listens only on 127.0.0.1. Exercise hostname resolution and classify
        // requests by the latest user turn, even when the first call is still in dispatch.
        PrefManager.agentApiUri = "http://localhost:${license.port}/v1"
        PrefManager.agentApiKey = "test-agent-key"
        val arrived = java.util.concurrent.CountDownLatch(1)
        val second = java.util.concurrent.CountDownLatch(1)
        val completed = java.util.concurrent.CountDownLatch(1)
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        license.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val body = com.google.gson.JsonParser.parseString(request.body.clone().readUtf8()).asJsonObject
                val user = body.getAsJsonArray("messages").last { it.asJsonObject["role"].asString == "user" }
                return when (user.asJsonObject["content"].asString) {
                    "取消这个请求" -> {
                        arrived.countDown()
                        if (reverse) check(second.await(8, java.util.concurrent.TimeUnit.SECONDS))
                        events.add("first")
                        completed.countDown()
                        MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                    }
                    "帮我调一下" -> {
                        events.add("second")
                        second.countDown()
                        proposalResponse()
                    }
                    else -> MockResponse().setResponseCode(400)
                }
            }
        }
        try {
            open()
            compose.field("agent:input").performTextInput("取消这个请求")
            compose.onNodeWithTag("agent:send").performClick()
            waitUntil { arrived.count == 0L && (reverse || completed.count == 0L) }
            compose.onNodeWithTag("agent:stop").performClick()
            waitUntil { exists("agent:send") }
            sendProposal(enqueue = false)
            waitUntil { completed.count == 0L }
            assertEquals(if (reverse) listOf("second", "first") else listOf("first", "second"), events.toList())
        } finally {
            second.countDown()
        }
    }

    @Test fun ordinaryLinksAndEmailSurviveChatRedactionInCurrentAndPreviousTurns() {
        open()
        val reference = "https://example.invalid/help?lang=zh 和 support@example.invalid"
        val question = "请解释 $reference，凭据 api_key=CHAT_SECRET"
        for ((index, prompt) in listOf(question, "继续").withIndex()) {
            val answer = "答复$index"
            license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"$answer"}}]}"""))
            compose.field("agent:input").performTextInput(prompt)
            compose.onNodeWithTag("agent:send").performClick()
            waitUntil { exists("agent:send") && compose.onAllNodesWithText(answer).fetchSemanticsNodes().isNotEmpty() }
            val body = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
            val turns = com.google.gson.JsonParser.parseString(body).asJsonObject.getAsJsonArray("messages")
            val first = turns.first { it.asJsonObject["role"].asString == "user" }.asJsonObject
            assertTrue(reference in first["content"].asString)
            assertFalse("CHAT_SECRET" in body)
        }
    }

    private fun editSetting(tag: String, value: String) {
        compose.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(PrefsTags.item(tag))), useUnmergedTree = true)
            .performScrollTo().performTextReplacement(value)
    }

    private fun chooseSetting(tag: String, option: String) {
        click(PrefsTags.item(tag))
        selectOption(option)
    }

    private fun selectOption(option: String) {
        waitUntil { compose.onAllNodesWithText(option).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(option).performClick()
    }

    @Config(qualifiers = "zh-rCN-w320dp-h640dp-night")
    @Test fun independentCustomEndpointListsSelectsPersistsAndProbesOnlyItsOwnModel() {
        PrefManager.apiProvider = "ChatGPT"
        PrefManager.apiUri = license.url("/base/v1").toString()
        PrefManager.apiModel = "base-model"
        PrefManager.apiKey = "base-test-key"
        val page = AiConfigPage()
        compose.setContent { page.Render(nav) }
        chooseSetting("agentProvider", "DeepSeek")
        assertTrue(PrefManager.agentApiKey.isEmpty())
        chooseSetting("agentProvider", app.getString(R.string.agent_custom_endpoint))
        click(PrefsTags.item("agentFetch"))
        compose.onNodeWithText(app.getString(R.string.ai_endpoint_required)).assertExists()
        assertEquals(0, license.requestCount)

        val url = license.url("/assistant/v1").toString()
        val key = "loopback-key-custom"
        editSetting("agentUri", url)
        editSetting("agentKey", key)
        editSetting("agentModel", "manual")
        assertTrue(PrefManager.agentApiKey == key)
        assertEquals("manual", PrefManager.agentApiModel)
        compose.onNodeWithText(key, substring = true, useUnmergedTree = true).assertDoesNotExist()
        license.enqueue(MockResponse().setBody("""{"data":[{"id":"small"},{"id":"assistant-2"},{"id":"$key"}]}"""))
        click(PrefsTags.item("agentFetch"))
        selectOption("assistant-2")
        assertEquals("assistant-2", PrefManager.agentApiModel)
        val list = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS))
        assertEquals("/assistant/v1/models", list.path)
        assertTrue(list.getHeader("Authorization") == "Bearer $key")
        compose.onNodeWithContentDescription(app.getString(R.string.ai_choose_model)).performClick()
        compose.onNodeWithText(key, substring = true, useUnmergedTree = true).assertDoesNotExist()
        selectOption("small")

        editSetting("agentTemp", "2.0")
        compose.onNodeWithTag(PrefsTags.item("agentProbe")).assertIsNotEnabled()
        assertEquals("0.2", PrefManager.agentTemperature)
        editSetting("agentTemp", "0.7")
        click(PrefsTags.item("agentThinking"))
        chooseSetting("agentMode", app.getString(R.string.agent_native))
        tool("list_catalog")
        click(PrefsTags.item("agentProbe"))
        waitUntil { compose.onAllNodesWithText(app.getString(R.string.agent_native_ok)).fetchSemanticsNodes().isNotEmpty() }
        val probe = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS))
        assertEquals("/assistant/v1/chat/completions", probe.path)
        assertTrue(probe.getHeader("Authorization") == "Bearer $key")
        val body = probe.body.readUtf8()
        assertFalse(key in body)
        assertEquals("small", com.google.gson.JsonParser.parseString(body).asJsonObject["model"].asString)
        val active = drive { AgentSettings.client().profile }
        assertTrue(active.custom)
        assertEquals(url, active.endpoint)
        assertEquals("small", active.model)
        assertEquals("native", active.mode)
        assertFalse(active.thinking)
        assertEquals(0.7, active.temperature, 0.0)
        assertEquals("base-model", PrefManager.apiModel)
        assertEquals(license.url("/base/v1").toString(), PrefManager.apiUri)
        assertTrue(PrefManager.apiKey == "base-test-key")
        editSetting("agentUri", "http://127.0.0.1:1/v1")
        assertTrue(PrefManager.agentApiKey.isEmpty())
        compose.onNodeWithText(app.getString(R.string.agent_probe_note)).assertExists()
    }

    @Test fun changingEndpointDropsLateModelsAndAllowsImmediateRefresh() {
        PrefManager.agentApiProvider = "ChatGPT"
        val release = CountDownLatch(1)
        license.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val old = request.path == "/v1/models"
                if (old) release.await(10, TimeUnit.SECONDS)
                val id = if (old) "old-model" else "current-model"
                return MockResponse().setBody("""{"data":[{"id":"$id"}]}""")
            }
        }
        val page = AiConfigPage()
        compose.setContent { page.Render(nav) }
        click(PrefsTags.item("agentFetch"))
        waitUntil { license.requestCount == 1 }
        val firstLoad = compose.runOnIdle {
            ViewModelProvider(page.requireActivity())["assistant", AiViewModel::class.java]
                .viewModelScope.coroutineContext.job.children.single()
        }
        try {
            compose.onNodeWithTag(PrefsTags.item("agentFetch")).assertIsNotEnabled()
            editSetting("agentUri", license.url("/new/v1").toString())
            click(PrefsTags.item("agentFetch"))
            selectOption("current-model")
        } finally {
            release.countDown()
        }
        drive { firstLoad.join() }
        assertTrue(firstLoad.isCancelled)
        assertEquals(2, license.requestCount)
        assertEquals("/v1/models", license.takeRequest().path)
        assertEquals("/new/v1/models", license.takeRequest().path)
        compose.onNodeWithContentDescription(app.getString(R.string.ai_choose_model)).performClick()
        compose.onNodeWithText("old-model").assertDoesNotExist()
        assertEquals("current-model", PrefManager.agentApiModel)
    }

    @Test fun switchingToSharedWhileProbingDropsOldResultAndAllowsReactFallback() {
        PrefManager.apiProvider = "ChatGPT"
        PrefManager.apiUri = license.url("/base/v1").toString()
        PrefManager.apiModel = "shared"
        val page = AiConfigPage()
        compose.setContent { page.Render(nav) }
        license.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        click(PrefsTags.item("agentProbe"))
        waitUntil { license.requestCount == 1 }
        compose.onNodeWithTag(PrefsTags.item("agentProbe")).assertIsNotEnabled()
        click(PrefsTags.item("agentCustom"))
        compose.onNodeWithText(app.getString(R.string.agent_probe_note)).assertExists()
        license.enqueue(MockResponse().setResponseCode(400).setBody("tools not supported"))
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"OK"}}]}"""))
        click(PrefsTags.item("agentProbe"))
        waitUntil { compose.onAllNodesWithText(app.getString(R.string.agent_react_ok)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals("/v1/chat/completions", license.takeRequest().path)
        repeat(2) {
            val current = license.takeRequest()
            assertEquals("/base/v1/chat/completions", current.path)
            assertNull(current.getHeader("Authorization"))
        }
        assertEquals("custom-m", PrefManager.agentApiModel)
        assertFalse(PrefManager.agentUseCustomModel)
        assertTrue(PrefManager.agentToolsCapabilityCache.contains("false"))
    }

    @Test fun sharedProbeUsesUnsavedFormAndSwitchingPreservesBothProfiles() {
        val independentKey = PrefManager.agentApiKey
        PrefManager.agentUseCustomModel = false
        PrefManager.apiProvider = "ChatGPT"
        PrefManager.apiUri = license.url("/saved/v1").toString()
        PrefManager.apiModel = "saved-model"
        PrefManager.apiKey = "saved-test-key"
        PrefManager.featureAiAvailable = false
        val page = AiConfigPage()
        compose.setContent { page.Render(nav) }
        val vm = compose.runOnIdle { ViewModelProvider(page.requireActivity())[AiViewModel::class.java] }
        waitUntil { !vm.isLoading }
        val fields = listOf("agentProvider", "agentUri", "agentKey", "agentModel")
        fun checkFields(visible: Boolean) {
            for (key in fields) assertEquals(key, visible, exists(PrefsTags.item(key)))
            for (key in listOf("agentTemp", "agentThinking", "agentMode", "agentProbe")) {
                compose.onNodeWithTag(PrefsTags.item(key)).assertIsEnabled()
            }
        }
        fun probe(path: String, model: String, key: String) {
            tool("list_catalog")
            click(PrefsTags.item("agentProbe"))
            val ok = app.getString(R.string.agent_native_ok)
            waitUntil { compose.onAllNodesWithText(ok).fetchSemanticsNodes().isNotEmpty() }
            val request = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS))
            assertEquals(path, request.path)
            assertTrue(request.getHeader("Authorization") == "Bearer $key")
            val body = request.body.readUtf8()
            assertFalse(key in body)
            assertEquals(model, com.google.gson.JsonParser.parseString(body).asJsonObject["model"].asString)
        }
        fun field(tag: String) = compose.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
        checkFields(false)
        field(AiFormTags.URI).performTextReplacement(license.url("/draft/v1").toString())
        field(AiFormTags.TOKEN).performTextReplacement("draft-test-key")
        field(AiFormTags.MODEL).performTextReplacement("draft-model")
        assertEquals(license.url("/draft/v1").toString(), vm.apiUri)
        probe("/draft/v1/chat/completions", "draft-model", "draft-test-key")
        click(PrefsTags.item("agentCustom"))
        checkFields(true)
        compose.onNodeWithText(app.getString(R.string.agent_probe_note)).assertExists()
        probe("/v1/chat/completions", "custom-m", independentKey)
        click(PrefsTags.item("agentCustom"))
        checkFields(false)
        assertEquals("draft-model", vm.model)
        assertFalse(PrefManager.featureAiAvailable)
        assertEquals("saved-model", PrefManager.apiModel)
        assertTrue(PrefManager.apiKey == "saved-test-key")
        assertEquals("custom-m", PrefManager.agentApiModel)
        assertTrue(PrefManager.agentApiKey == independentKey)
        val active = drive {
            PrefManager.syncAllToBackend()
            AgentSettings.client().profile
        }
        assertFalse(active.custom)
        assertEquals("saved-model", active.model)
        assertEquals(license.url("/saved/v1").toString(), active.endpoint)
    }

    @Test fun configMasksKeyAndProbeDoesNotCopyCredentialsToDatabaseOrDiagnostics() {
        val page = AiConfigPage()
        compose.setContent { page.Render(nav) }
        compose.onNodeWithText("test-agent-", substring = true).assertDoesNotExist()
        license.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"银行敏感标记"}}"""))
        click(PrefsTags.item("agentFetch"))
        waitUntil { compose.onAllNodesWithText(app.getString(R.string.ai_models_unavailable)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("银行敏感标记", substring = true).assertDoesNotExist()
        assertEquals("custom-m", PrefManager.agentApiModel)
        editSetting("agentModel", "manual-after-failure")
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"tool_calls":[{"id":"t","function":{"name":"list_catalog","arguments":"{}"}}]}}]}"""))
        click(PrefsTags.item("agentProbe"))
        waitUntil { PrefManager.agentToolsCapabilityCache.contains("true") }
        assertFalse(PrefManager.agentToolsCapabilityCache.contains("127.0.0.1"))
        assertFalse(PrefManager.agentToolsCapabilityCache.contains("test-agent"))
        drive { PrefManager.syncAllToBackend() }
        assertNull(runBlocking { db.settingDao().query(Setting.AGENT_API_KEY) })
        license.enqueue(MockResponse().setResponseCode(500).setBody("Authorization: Bearer ${PrefManager.agentApiKey} 银行敏感标记"))
        click(PrefsTags.item("agentProbe"))
        waitUntil { ShadowToast.getTextOfLatestToast() == app.getString(R.string.agent_connection_error) }
        compose.onNodeWithText(app.getString(R.string.agent_connection_error)).assertExists()
        compose.onNodeWithText("银行敏感标记", substring = true).assertDoesNotExist()
        val report = drive { Logger.packageLogs(app).readText() } +
            ShadowLog.getLogs().joinToString { it.msg } + runBlocking { db.logDao().loadPage(1000, 0).joinToString { it.message } }
        for (s in listOf("test-agent", "credential\\escape", "银行敏感标记", "Authorization", "Bearer ")) assertFalse(s in report)
    }

    @Test fun trimAndClearNeverRecycleChatTurnIdentity() {
        val vm = AgentChatViewModel()
        val ids = List(42) {
            val turn = ChatTurn("重复问题")
            vm.turns.add(turn)
            if (vm.turns.size > 40) vm.turns.removeAt(0)
            turn.id
        }
        assertTrue(ids.zipWithNext().all { (a, b) -> b > a })
        vm.turns.clear()
        assertTrue(ChatTurn("重复问题").id > ids.last())
    }

    @Test fun reactReplacesItsStreamingPreviewWithTheAuthoritativeReply() {
        PrefManager.agentToolMode = "react"
        open()
        val answer = """{"action":"final","answer":"一段示例"}"""
        for ((response, visible) in listOf(answer to "一段示例", "$answer 之后是解释" to "$answer 之后是解释")) {
            val stream = response.chunked(3).joinToString("") {
                """data: {"choices":[{"delta":{"content":${Gson().toJson(it)}}}]}""" + "\n\n"
            }
            license.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody(stream + "data: [DONE]\n\n"))
            example(R.string.agent_example_reconcile)
            compose.onNodeWithTag("agent:send").performClick()
            waitUntil { exists("agent:send") && compose.onAllNodesWithText(visible).fetchSemanticsNodes().size == 1 }
            compose.onNodeWithTag("agent:clear").performClick()
        }
        assertEquals(2, license.requestCount)
    }
}
