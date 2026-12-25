package net.ankio.auto.ui.screen.home

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.onNodeWithTag
import net.ankio.auto.ui.screen.setting.SettingTags
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import net.ankio.auto.R
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.ui.api.LocalAppNavigator
import net.ankio.auto.ui.nav.ComposeNavigator
import net.ankio.auto.ui.nav.NavRegistry
import net.ankio.auto.utils.PrefManager
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class HomeScreenTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()

    @Test fun tabsShareOneEntryAndReturnToSelectionAfterPageSlide() {
        PrefManager.helpDocumentationOpened = true
        lateinit var nav: NavHostController
        val navigator = ComposeNavigator { nav }
        compose.setContent {
            TestTheme {
                nav = rememberNavController()
                CompositionLocalProvider(LocalAppNavigator provides navigator) { HomeScreen(nav) }
            }
        }
        val tabs = compose.runOnIdle { nav.currentBackStackEntry!! }
        assertEquals(NavRegistry.TABS, tabs.destination.route)
        for (tab in HomeTabs.entries) {
            compose.onNodeWithText(app.getString(tab.titleResId)).performClick()
            compose.runOnIdle { assertSame(tabs, nav.currentBackStackEntry) }
        }
        compose.onNodeWithTag(SettingTags.PURCHASE).assertExists()
        compose.runOnIdle { navigator.navigate(R.id.recordingPreferencePage, null) }
        compose.runOnIdle { assertEquals(NavRegistry.PAGE, nav.currentDestination?.route) }
        compose.runOnIdle { navigator.back() }
        compose.runOnIdle { assertSame(tabs, nav.currentBackStackEntry) }
        compose.onNodeWithTag(SettingTags.PURCHASE).assertExists()
    }
}
