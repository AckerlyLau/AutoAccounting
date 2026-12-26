package net.ankio.auto.ui.page

import android.app.LocaleManager
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import net.ankio.auto.http.license.ActivateAPI
import net.ankio.auto.storage.CacheManager
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.page.settings.SystemPreferencePage
import net.ankio.auto.ui.page.settings.UiSettingsPage
import net.ankio.auto.ui.screen.intro.ai.AiTestResult
import net.ankio.auto.ui.screen.intro.ai.AiViewModel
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
