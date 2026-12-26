package net.ankio.auto.ui.page

import android.os.Looper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.google.gson.JsonParser
import net.ankio.auto.R
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.page.settings.AgentSettings
import net.ankio.auto.ui.page.settings.AiConfigPage
import net.ankio.auto.ui.screen.intro.ai.AiFormTags
import net.ankio.auto.ui.screen.prefs.PrefsTags
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class AiConfigAdvancedTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()

    @Before fun configure() {
        ToastUtils.init(app)
        with(PrefManager) {
            apiProvider = "ChatGPT"
            apiUri = license.url("/base/v1").toString()
            apiModel = "base-model"
            apiKey = "base-fixture"
            agentApiProvider = "Gemini"
            agentApiUri = license.url("/independent/v1beta").toString()
            agentApiModel = "independent-model"
            agentApiKey = "independent-fixture"
        }
    }

    private fun row(name: String) = compose.onNodeWithTag(PrefsTags.item(name))
    private fun click(name: String) = row(name).performScrollTo().performClick()
    private fun edit(tag: String, value: String) {
        compose.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
            .performScrollTo().performTextReplacement(value)
    }

    private fun open() {
        val page = AiConfigPage()
        compose.setContent { page.Render(null) }
        row("agentContextLength").assertDoesNotExist()
        row("agentAdvanced").assertTextContains(app.getString(R.string.agent_advanced_summary, "128K", 8192, 85))
        click("agentAdvanced")
        row("agentFetchLimits").performScrollTo().assertIsDisplayed()
            .assertContentDescriptionEquals(app.getString(R.string.agent_limits_fetch))
        row("agentTrigger").assertTextContains(app.getString(R.string.agent_trigger_tokens, 101836))
        assertEquals(0, license.requestCount)
    }

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(8000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun request() = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS))

    private fun fetch(feedback: String) {
        click("agentFetchLimits")
        waitFor { ShadowToast.getTextOfLatestToast() == feedback }
        row("agentFetchLimits").assertIsEnabled()
    }

    @Config(qualifiers = "zh-rCN-w320dp-h640dp-night")
    @Test fun invalidDraftNeverPartlySavesAndBlankOutputUsesTheCoreReserve() {
        open()
        edit(PrefsTags.item("agentContextLength"), "4095")
        compose.onNodeWithText(app.getString(R.string.agent_context_invalid)).assertExists()
        edit(PrefsTags.item("agentContextLength"), "4096")
        compose.onNodeWithText(app.getString(R.string.agent_output_invalid)).assertExists()
        edit(PrefsTags.item("agentCompactThreshold"), "49")
        edit(PrefsTags.item("agentMaxOutputTokens"), "")
        compose.onNodeWithText(app.getString(R.string.agent_threshold_invalid)).assertExists()
        row("agentTrigger").assertDoesNotExist()
        row("agentProbe").assertIsNotEnabled()
        assertEquals(128000, PrefManager.agentContextLength)
        assertEquals(8192, PrefManager.agentMaxOutputTokens)
        assertEquals(85, PrefManager.agentCompactThreshold)

        edit(PrefsTags.item("agentCompactThreshold"), "50")
        row("agentTrigger").assertTextContains(app.getString(R.string.agent_trigger_tokens, 1536))
        row("agentProbe").assertIsEnabled()
        click("agentAdvanced")
        row("agentMaxOutputTokens").assertDoesNotExist()
        row("agentAdvanced").assertTextContains(app.getString(R.string.agent_advanced_summary, "4096", 0, 50))
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"OK"}}]}"""))
        click("agentProbe")
        waitFor { ShadowToast.getTextOfLatestToast() == app.getString(R.string.agent_react_ok) }
        assertFalse(JsonParser.parseString(request().body.readUtf8()).asJsonObject.has("max_tokens"))
        val profile = drive {
            PrefManager.syncAllToBackend()
            AgentSettings.client().profile
        }
        assertEquals("base-model", profile.model)
        assertEquals(4096, profile.contextLength)
        assertEquals(0, profile.maxOutputTokens)
        assertEquals(1024, profile.maxOutputReserve)
        assertEquals(50, profile.compactThreshold)
        assertEquals(1536, profile.compactTriggerTokens)
    }

    @Test fun sharedDraftFetchAndProbeUseTheSameUnsavedModelAndAllowManualOverride() {
        open()
        edit(AiFormTags.URI, license.url("/draft/v1").toString())
        edit(AiFormTags.TOKEN, "draft-fixture")
        edit(AiFormTags.MODEL, "draft-model")
        license.enqueue(MockResponse().setResponseCode(404))
        license.enqueue(MockResponse().setBody("""{"data":[{"id":"draft-model","context_length":32000,"max_output_tokens":12000}]}"""))
        fetch(app.getString(R.string.agent_limits_api, 32000))
        for (path in listOf("/draft/v1/models/draft-model", "/draft/v1/models")) {
            val req = request()
            assertEquals("GET", req.method)
            assertEquals(path, req.path)
            assertTrue(req.getHeader("Authorization") == "Bearer draft-fixture")
            assertNull(req.getHeader("x-goog-api-key"))
        }
        assertEquals(32000, PrefManager.agentContextLength)
        assertEquals(8000, PrefManager.agentMaxOutputTokens)
        edit(PrefsTags.item("agentMaxOutputTokens"), "1000")
        row("agentTrigger").assertTextContains(app.getString(R.string.agent_trigger_tokens, 26350))
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"OK"}}]}"""))
        click("agentProbe")
        waitFor { ShadowToast.getTextOfLatestToast() == app.getString(R.string.agent_react_ok) }
        val probe = request()
        assertEquals("/draft/v1/chat/completions", probe.path)
        val payload = JsonParser.parseString(probe.body.readUtf8()).asJsonObject
        assertEquals("draft-model", payload["model"].asString)
        assertEquals(1000, payload["max_tokens"].asInt)
        assertEquals("base-model", PrefManager.apiModel)
        assertEquals(license.url("/base/v1").toString(), PrefManager.apiUri)
        assertTrue(PrefManager.apiKey == "base-fixture")
        assertTrue(PrefManager.agentApiKey == "independent-fixture")
    }

    @Test fun activeIndependentModelWinsEvenWhenSharedMetadataIsDelayed() {
        val release = CountDownLatch(1)
        val completed = CountDownLatch(1)
        license.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/base/v1/models/base-model") {
                    release.await(10, TimeUnit.SECONDS)
                    completed.countDown()
                    return MockResponse().setBody("""{"context_length":12345}""")
                }
                return MockResponse().setBody("""{"inputTokenLimit":64000,"outputTokenLimit":2048}""")
            }
        }
        open()
        try {
            click("agentFetchLimits")
            waitFor { license.requestCount == 1 }
            row("agentFetchLimits").assertIsNotEnabled()
            click("agentCustom")
            edit(PrefsTags.item("agentModel"), "current-model")
            fetch(app.getString(R.string.agent_limits_api, 64000))
        } finally {
            release.countDown()
        }
        waitFor { completed.count == 0L }
        val shared = request()
        assertEquals("/base/v1/models/base-model", shared.path)
        assertTrue(shared.getHeader("Authorization") == "Bearer base-fixture")
        val gemini = request()
        assertEquals("/independent/v1beta/models/current-model", gemini.path)
        assertTrue(gemini.getHeader("x-goog-api-key") == "independent-fixture")
        assertNull(gemini.getHeader("Authorization"))
        assertEquals(2, license.requestCount)
        val profile = drive { AgentSettings.client().profile }
        assertTrue(profile.custom)
        assertEquals("current-model", profile.model)
        assertEquals(64000, profile.contextLength)
        assertEquals(2048, profile.maxOutputTokens)
        assertEquals("base-model", PrefManager.apiModel)
        assertEquals(app.getString(R.string.agent_limits_api, 64000), ShadowToast.getTextOfLatestToast())
    }

    @Test fun unavailableMetadataKeepsCurrentValuesAndIdentifiesSpecificationFallback() {
        open()
        edit(PrefsTags.item("agentContextLength"), "50000")
        edit(PrefsTags.item("agentMaxOutputTokens"), "0")
        repeat(4) { license.enqueue(MockResponse().setResponseCode(404)) }
        fetch(app.getString(R.string.agent_limits_none))
        assertEquals(50000, PrefManager.agentContextLength)
        assertEquals(0, PrefManager.agentMaxOutputTokens)
        edit(AiFormTags.MODEL, "gpt-4o")
        fetch(app.getString(R.string.agent_limits_spec, 128000))
        assertEquals(128000, PrefManager.agentContextLength)
        assertEquals(0, PrefManager.agentMaxOutputTokens)
        assertEquals(4, license.requestCount)
    }
}
