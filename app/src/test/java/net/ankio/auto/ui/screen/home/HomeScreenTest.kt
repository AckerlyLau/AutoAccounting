package net.ankio.auto.ui.screen.home

import android.os.Looper
import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import net.ankio.auto.R
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.testing.field
import net.ankio.auto.ui.api.LocalAppNavigator
import net.ankio.auto.ui.api.findComponentActivity
import net.ankio.auto.ui.nav.ComposeNavigator
import net.ankio.auto.ui.nav.NavRegistry
import net.ankio.auto.ui.page.MappingPage
import net.ankio.auto.ui.screen.agent.AgentChatViewModel
import net.ankio.auto.ui.screen.common.BackTopBarTags
import net.ankio.auto.ui.screen.common.DesignTags
import net.ankio.auto.ui.screen.mapping.MappingTab
import net.ankio.auto.ui.screen.setting.SettingTags
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class HomeScreenTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()

    private lateinit var nav: NavHostController
    private lateinit var view: View
    private val navigator = ComposeNavigator { nav }

    private fun openTabs() {
        PrefManager.helpDocumentationOpened = true
        PrefManager.agentUseCustomModel = true
        PrefManager.agentApiModel = "tab-model"
        PrefManager.agentApiUri = license.url("/v1").toString()
        PrefManager.agentApiKey = "synthetic"
        compose.setContent {
            TestTheme {
                view = LocalView.current
                nav = rememberNavController()
                CompositionLocalProvider(LocalAppNavigator provides navigator) { HomeScreen(nav) }
            }
        }
    }

    private fun select(tab: HomeTabs) {
        compose.onNode(hasText(app.getString(tab.titleResId)) and hasAnyAncestor(hasTestTag("home:tabs"))).performClick()
    }

    private fun await(check: () -> Boolean) = compose.waitUntil(8000) {
        shadowOf(Looper.getMainLooper()).idle()
        check()
    }

    @Test fun tabsShareOneEntryAndReturnToSelectionAfterPageSlide() {
        openTabs()
        val tabs = compose.runOnIdle { nav.currentBackStackEntry!! }
        assertEquals(NavRegistry.TABS, tabs.destination.route)
        for (tab in HomeTabs.entries) {
            select(tab)
            compose.runOnIdle { assertSame(tabs, nav.currentBackStackEntry) }
        }
        compose.onNodeWithTag(SettingTags.PURCHASE).assertExists()
        compose.runOnIdle { navigator.navigate(R.id.recordingPreferencePage, null) }
        compose.runOnIdle { assertEquals(NavRegistry.PAGE, nav.currentDestination?.route) }
        compose.runOnIdle { navigator.back() }
        compose.runOnIdle { assertSame(tabs, nav.currentBackStackEntry) }
        compose.onNodeWithTag(SettingTags.PURCHASE).assertExists()
    }

    @Test fun aiTabAndMappingChatKeepSeparateDraftsAndBackBehavior() {
        openTabs()
        select(HomeTabs.AI)
        val title = app.getString(R.string.agent_title)
        compose.onNodeWithTag(DesignTags.PAGE_TITLE).assertTextEquals(title)
        compose.onNodeWithTag(BackTopBarTags.BACK).assertDoesNotExist()
        compose.onNodeWithTag("agent:history").assertHasClickAction()
        compose.onNodeWithTag("agent:clear").assertHasClickAction()
        compose.field("agent:input").performTextInput("保留这个草稿")
        compose.runOnIdle { navigator.navigate(R.id.mappingPage, MappingPage.args(MappingTab.Category)) }
        compose.onNodeWithText(app.getString(R.string.agent_tune)).performClick()
        compose.runOnIdle { assertEquals(R.id.aiAssistantChatPage, nav.currentBackStackEntry!!.arguments!!.getInt("dest")) }
        compose.onNodeWithTag("home:tabs").assertDoesNotExist()
        compose.onNodeWithTag(BackTopBarTags.TITLE).assertTextEquals(title)
        compose.field("agent:input").assertTextContains(app.getString(R.string.agent_mapping_prompt,
            app.getString(MappingTab.Category.title)))
        compose.onNodeWithTag("agent:clear").performClick()
        compose.onNodeWithTag(BackTopBarTags.BACK).performClick()
        compose.onNodeWithText(app.getString(R.string.agent_tune)).assertExists()
        compose.onNodeWithTag(BackTopBarTags.BACK).performClick()
        compose.onNodeWithTag(BackTopBarTags.BACK).assertDoesNotExist()
        compose.field("agent:input").assertTextContains("保留这个草稿")
        assertEquals(0, license.requestCount)
    }

    @Test fun imeHidesOnlyTheAiBarAndReleasesTheSpaceWhenClosed() {
        openTabs()
        fun ime(height: Int) {
            compose.runOnIdle {
                val type = WindowInsetsCompat.Type.ime()
                ViewCompat.dispatchApplyWindowInsets(view, WindowInsetsCompat.Builder()
                    .setVisible(type, height > 0).setInsets(type, Insets.of(0, 0, 0, height)).build())
            }
            compose.waitForIdle()
        }
        val bar = compose.onNodeWithTag("home:tabs")
        ime(320)
        bar.assertIsDisplayed()
        ime(0)
        select(HomeTabs.AI)
        compose.field("agent:input").performTextInput("键盘切换")
        val original = compose.field("agent:input").getUnclippedBoundsInRoot().bottom
        ime(view.height / 3)
        bar.assertDoesNotExist()
        val raised = compose.field("agent:input").assertIsDisplayed().assertIsFocused().getUnclippedBoundsInRoot().bottom
        assertTrue(raised < original)
        ime(0)
        bar.assertIsDisplayed()
        compose.field("agent:input").assertTextContains("键盘切换")
        assertEquals(original, compose.field("agent:input").getUnclippedBoundsInRoot().bottom)
    }

    @Test fun compressedSummaryAndDraftSurviveLeavingTheTab() {
        openTabs()
        select(HomeTabs.AI)
        for (i in 1..2) {
            license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"回复$i"}}]}"""))
            compose.field("agent:input").performTextInput("草稿$i")
            compose.onNodeWithTag("agent:send").performClick()
            await { compose.onAllNodesWithText("回复$i").fetchSemanticsNodes().isNotEmpty() }
        }
        compose.field("agent:input").performTextInput("下一步")
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"历史归纳"}}]}"""))
        compose.onNodeWithTag("agent:compact").assertIsEnabled().performClick()
        await { compose.onAllNodesWithTag("agent:summary").fetchSemanticsNodes().isNotEmpty() }
        select(HomeTabs.ORDER)
        select(HomeTabs.AI)
        compose.onNodeWithTag("agent:list").performScrollToNode(hasTestTag("agent:summary"))
        compose.onNodeWithTag("agent:summary").performClick()
        compose.onNodeWithText("历史归纳").assertIsDisplayed()
        compose.field("agent:input").assertTextContains("下一步")
        compose.onNodeWithTag("agent:compact").assertIsNotEnabled()
        assertEquals(3, license.requestCount)
    }

    @Test fun answerStreamsWhileAwayAndSurvivesAllTabSwitches() {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        license.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val delta = if (license.requestCount == 1) {
                    """{"content":"先看目录","tool_calls":[{"id":"one","function":{"name":"list_catalog","arguments":"{}"}}]}"""
                } else {
                    arrived.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    """{"content":"，再看结论"}"""
                }
                val frame = """data: {"choices":[{"delta":$delta}]}"""
                val usage = """data: {"choices":[],"usage":{"prompt_tokens":30720,"completion_tokens":5}}"""
                return MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setBody("$frame\n\n$usage\n\ndata: [DONE]\n\n")
            }
        }
        try {
            openTabs()
            select(HomeTabs.AI)
            compose.field("agent:input").performTextInput("开始分析")
            compose.onNodeWithTag("agent:send").performClick()
            await { arrived.count == 0L && compose.onAllNodesWithText("先看目录").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("agent:compact").assertIsNotEnabled()
            select(HomeTabs.SETTING)
            compose.onNodeWithTag("agent:input").assertDoesNotExist()
            val vm = compose.runOnIdle {
                ViewModelProvider(view.context.findComponentActivity())["ai_tab", AgentChatViewModel::class.java]
            }
            assertTrue(vm.running)
            release.countDown()
            await { !vm.running }
            assertEquals("先看目录，再看结论", vm.turns.single().text)
            select(HomeTabs.HOME)
            select(HomeTabs.ORDER)
            select(HomeTabs.AI)
            compose.onNodeWithText("先看目录，再看结论").assertIsDisplayed()
            compose.onNodeWithTag("agent:usage").assertTextEquals("24% · 128K")
                .assertContentDescriptionEquals(app.getString(R.string.agent_context_usage_measured, "24% · 128K"))
            compose.onNodeWithTag("agent:send").assertExists()
            assertEquals(2, license.requestCount)
        } finally {
            release.countDown()
        }
    }
}
