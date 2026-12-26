package net.ankio.auto.ui.page

import android.app.LocaleManager
import android.os.Bundle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import net.ankio.auto.R
import net.ankio.auto.http.license.ActivateAPI
import net.ankio.auto.storage.CacheManager
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.ui.nav.AppNavigator
import net.ankio.auto.ui.nav.NavDest
import net.ankio.auto.ui.nav.NavRegistry
import net.ankio.auto.ui.page.settings.AIAssistantPreferencePage
import net.ankio.auto.ui.page.settings.AiConfigPage
import net.ankio.auto.ui.page.settings.SystemPreferencePage
import net.ankio.auto.ui.page.settings.UiSettingsPage
import net.ankio.auto.ui.page.settings.YiMuMcpPage
import net.ankio.auto.ui.screen.bill.BillTags
import net.ankio.auto.ui.screen.bill.LedgerTestServer
import net.ankio.auto.ui.screen.common.BackTopBarTags
import net.ankio.auto.ui.screen.intro.IntroViewModel
import net.ankio.auto.ui.screen.intro.ai.AiFormTags
import net.ankio.auto.ui.screen.intro.ai.AiScreen
import net.ankio.auto.ui.screen.intro.ai.AiTestResult
import net.ankio.auto.ui.screen.intro.ai.AiViewModel
import net.ankio.auto.ui.screen.prefs.PrefsTags
import net.ankio.auto.ui.screen.setting.SettingTags
import net.ankio.auto.ui.screen.setting.SettingViewModel
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.MockResponse
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.Db
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers.getField

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class SettingsLifecycleTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()

    private var destination = 0
    private var returned = false
    private val nav = object : AppNavigator {
        override fun navigate(dest: Int, args: Bundle?) { destination = dest }
        override fun back() { returned = true }
    }

    private fun item(key: String) = compose.onNodeWithTag(PrefsTags.item(key))

    @Test fun assistantSettingsLinkToOneConfigAndChatEvenWhenAiIsOff() {
        PrefManager.featureAiAvailable = false
        val page = AIAssistantPreferencePage()
        compose.setContent { page.Render(nav) }
        item("agentConfig").assertDoesNotExist()
        item("aiConfig").performClick()
        assertEquals(R.id.aiConfigPage, destination)
        for (id in listOf(destination, R.id.aiAgentConfigPage)) {
            assertTrue((NavRegistry.destOf(id) as NavDest.Page).create() is AiConfigPage)
        }
        item("agentOpen").performClick()
        assertEquals(R.id.aiAssistantChatPage, destination)
    }

    @Test fun onboardingKeepsOnlyTheGeneralModelFormAndCanFetchModels() {
        PrefManager.agentUseCustomModel = true
        PrefManager.agentApiModel = "separate"
        PrefManager.apiProvider = "ChatGPT"
        PrefManager.apiUri = license.url("/intro/v1").toString()
        PrefManager.apiModel = "current"
        val intro = IntroViewModel()
        val vm = AiViewModel()
        var next = false
        compose.setContent {
            TestTheme { AiScreen(intro, onBack = { returned = true }, onNext = { next = true }, aiVm = vm) }
        }
        item("agentCustom").assertDoesNotExist()
        item("agentFetch").assertDoesNotExist()
        license.enqueue(MockResponse().setBody("""{"data":[{"id":"from-list"}]}"""))
        compose.onNodeWithTag(AiFormTags.FETCH).performScrollTo().performClick()
        drive { withTimeout(5000) { while (vm.isLoading) delay(10) } }
        compose.onNodeWithText("from-list").performClick()
        assertEquals("/intro/v1/models", license.takeRequest().path)
        assertEquals("from-list", vm.model)
        assertEquals("current", PrefManager.apiModel)
        assertEquals("separate", PrefManager.agentApiModel)
        compose.onNodeWithText(app.getString(R.string.action_back)).performClick()
        compose.onNodeWithText(app.getString(R.string.action_next)).performClick()
        assertTrue(returned && next)
    }

    @Test fun unifiedPageSavesOnlyTheBaseConfigurationThatPassedTesting() {
        PrefManager.agentUseCustomModel = true
        PrefManager.agentApiModel = "separate"
        PrefManager.apiProvider = "ChatGPT"
        PrefManager.apiUri = license.url("/").toString()
        PrefManager.apiModel = "previous"
        PrefManager.featureAiAvailable = false
        val page = AiConfigPage()
        compose.setContent { page.Render(nav) }
        val vm = compose.runOnIdle { ViewModelProvider(page.requireActivity())[AiViewModel::class.java] }
        fun awaitLoad() = drive { withTimeout(5000) { while (vm.isLoading) delay(10) } }
        awaitLoad()
        assertEquals(license.url("/").toString(), vm.apiUri)
        compose.runOnIdle { vm.updateModel("tested") }
        license.enqueue(MockResponse().setHeader("Content-Type", "application/json")
            .setBody("""{"choices":[{"message":{"role":"assistant","content":"OK"}}]}"""))
        compose.onNodeWithText(app.getString(R.string.ai_test_text)).performScrollTo().performClick()
        awaitLoad()
        assertTrue(vm.testResult is AiTestResult.Success)
        compose.runOnIdle { vm.updateModel("untested") }
        compose.onNodeWithTag(BackTopBarTags.BACK).performClick()
        assertTrue(returned)
        assertTrue(PrefManager.featureAiAvailable)
        assertEquals("tested", PrefManager.apiModel)
        assertEquals("separate", PrefManager.agentApiModel)
    }

    @Test fun yimuGroupsAndAvailabilityFollowTheSwitchImmediately() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        PrefManager.yimuMcpEnabled = false
        PrefManager.yimuSyncWorkEnabled = false
        PrefManager.yimuMcpSilentWrite = false
        val page = YiMuMcpPage()
        compose.setContent { page.Render(nav) }
        val order = listOf("loopback", "probe", "silent", "fallback", "localBillCacheDays", "sentinel")
        val positions = order.map { item(it).fetchSemanticsNode().positionInRoot.y }
        assertTrue(positions.zipWithNext().all { (first, second) -> first < second })
        val dependent = listOf("probe", "silent", "fallback", "localBillCacheDays", "sentinel", "pay",
            "open", "worker", "mode", "pull", "refundAi", "strategy", "done", "partial",
            "refundCategory", "refundTag", "sync")
        for (key in dependent) item(key).assertIsNotEnabled()
        for (key in listOf("enabled", "paste", "endpoint", "token", "loopback", "reviews")) {
            item(key).assertIsEnabled()
        }
        item("silent").performScrollTo().performClick()
        assertFalse(PrefManager.yimuMcpSilentWrite)
        item("enabled").performScrollTo().performClick()
        for (key in dependent) item(key).assertIsEnabled()
        item("hours").assertIsNotEnabled()
        item("worker").performScrollTo().performClick()
        item("hours").assertIsEnabled()
        item("silent").performScrollTo().performClick()
        assertTrue(PrefManager.yimuMcpSilentWrite)
        item("enabled").performScrollTo().performClick()
        item("hours").assertIsNotEnabled()
        item("probe").assertIsNotEnabled()
        item("reviews").performScrollTo().performClick()
        assertEquals(R.id.billBufferPage, destination)
    }

    @Test fun bufferIsAlwaysAvailableAndClearFollowsLedgerCapabilities() {
        LedgerTestServer(license)
        PrefManager.yimuMcpEnabled = false
        val page = BillPage()
        compose.setContent { page.Render(nav) }
        val buffer = compose.onNodeWithTag(BillTags.BUFFER)
        buffer.assertIsDisplayed().assertContentDescriptionEquals(app.getString(R.string.buffer_title))
        compose.onNodeWithTag(BillTags.CLEAR).assertExists()
        compose.runOnIdle {
            PrefManager.yimuMcpEnabled = true
            page.onResume()
        }
        compose.onNodeWithTag(BillTags.CLEAR).assertDoesNotExist()
        buffer.performClick()
        assertEquals(R.id.billBufferPage, destination)
        compose.runOnIdle {
            PrefManager.bookApp = "other.test.book"
            page.onResume()
        }
        buffer.assertIsDisplayed()
        compose.onNodeWithTag(BillTags.CLEAR).assertExists()
    }

    @Test fun upstreamAttributionStaysVisibleWhenEnteringTheActivationCode() {
        val page = SettingPage()
        compose.setContent { page.Render(nav) }
        val provider = "AutoAccounting"
        val domain = "ez-book.org"
        for (id in listOf(R.string.pro_activate_click_to_enter, R.string.pro_rule_service_notice,
            R.string.setting_auto_check_rule_update_summary)) {
            val text = app.getString(id)
            assertTrue(provider in text && domain in text)
        }
        compose.onNodeWithText(app.getString(R.string.pro_activate_click_to_enter)).assertIsDisplayed()
        compose.onNodeWithTag(SettingTags.PRO).performClick()
        compose.onNodeWithText(app.getString(R.string.pro_rule_service_notice)).assertIsDisplayed()
        compose.onNodeWithTag(SettingTags.CODE).assertIsDisplayed()
        compose.onNodeWithTag(SettingTags.ACTIVATE).assertIsDisplayed().assertHasClickAction()
        assertEquals(0, license.requestCount)
    }

    @Test fun detachedSettingsStillReportsActivationFailure() {
        val visible = mutableStateOf(true)
        val page = SettingPage()
        compose.setContent { if (visible.value) page.Render(null) }
        val vm = compose.runOnIdle { getField<SettingViewModel>(page, "vm") }
        compose.runOnIdle { visible.value = false }
        compose.runOnIdle {
            assertTrue(runCatching { page.requireActivity() }.isFailure)
            vm.openActivate()
            vm.activate("invalid")
        }
        compose.waitUntil(5000) { !vm.activating }
        assertTrue(vm.showActivate)
        assertTrue(PrefManager.token.isBlank())
    }

    @Test fun emptyOrMalformedRepliesNeverImplyActivation() {
        val code = "ak-00000000-0000-0000-0000-000000000000"
        for (response in listOf(MockResponse().setResponseCode(503), MockResponse().setBody("{"),
                MockResponse().setBody("""{"code":200,"data":null}"""))) {
            license.enqueue(response)
            assertFalse(drive { ActivateAPI.active(code) }.isNullOrBlank())
            assertTrue(PrefManager.token.isEmpty())
        }
    }

    @Test fun failedDraftIsIsolatedFromTheActiveAiProfile() {
        PrefManager.apiProvider = "ChatGPT"
        PrefManager.apiModel = "active"
        PrefManager.apiKey = "saved"
        PrefManager.featureAiAvailable = true
        drive { PrefManager.syncAllToBackend() }
        val vm = AiViewModel()
        drive { withTimeout(5000) { while (vm.isLoading) delay(10) } }
        assertTrue(vm.providerList.contains("ChatGPT"))
        license.enqueue(MockResponse().setResponseCode(401))
        vm.updateApiUri(license.url("/").toString())
        vm.updateToken("draft")
        vm.updateModel("draft-model")
        vm.testTextAi()
        drive { withTimeout(5000) { while (vm.testResult == null) delay(10) } }
        assertTrue(vm.testResult is AiTestResult.Failed)
        assertTrue(PrefManager.featureAiAvailable)
        assertEquals("active", PrefManager.apiModel)
        assertNull(drive { db.settingDao().query(Setting.API_KEY) })
        assertEquals("saved", PrefManager.apiKey)
    }

    @Test fun clearRestartsRuleDiscoveryAndResynchronizesAnEmptyVersion() {
        PrefManager.ruleVersion = "v1.2.3"
        PrefManager.ruleUpdate = "date"
        drive { PrefManager.syncAllToBackend() }
        assertEquals("v1.2.3", drive { db.settingDao().query(Setting.RULE_VERSION)?.value })
        val keys = listOf("throttle:pref_sync", "rule_version")
        keys.forEach { CacheManager.putStringForever(it, "cached") }
        val page = SystemPreferencePage()
        drive { page.resetLocalDatabase() }
        keys.forEach { assertNull(CacheManager.getString(it)) }
        assertEquals("", PrefManager.ruleVersion)
        assertEquals("", PrefManager.ruleUpdate)
        drive { PrefManager.syncAllToBackend() }
        assertEquals("", drive { Db.get().settingDao().query(Setting.RULE_VERSION)?.value })
    }

    @Test fun languageFollowsSystemAfterExplicitSelection() {
        val manager = app.getSystemService(LocaleManager::class.java)
        app.applyLocale("en")
        assertEquals("en", manager.applicationLocales.toLanguageTags())
        app.applyLocale("SYSTEM")
        assertTrue(manager.applicationLocales.isEmpty)
    }

    @Test fun appearancePageCanScroll() {
        val page = UiSettingsPage()
        compose.setContent { page.Render(null) }
        compose.onNode(hasScrollAction()).assertExists()
    }
}
