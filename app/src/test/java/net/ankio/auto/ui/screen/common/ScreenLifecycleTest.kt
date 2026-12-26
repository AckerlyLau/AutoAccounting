package net.ankio.auto.ui.screen.common

import android.content.ComponentName
import android.content.IntentFilter
import android.os.Bundle
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.ui.dialog.BillEditorDialog
import net.ankio.auto.ui.nav.AppNavigator
import net.ankio.auto.ui.page.CategoryPage
import net.ankio.auto.ui.screen.agent.VoiceInput
import net.ankio.auto.ui.screen.analysis.AnalysisDetailScreen
import net.ankio.auto.ui.screen.analysis.AnalysisDetailViewModel
import net.ankio.auto.ui.screen.analysis.ReportBranding
import net.ankio.auto.ui.screen.billeditor.BillEditorState
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.db.model.AnalysisTaskModel
import org.ezbook.server.db.model.BillInfoModel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class ScreenLifecycleTest : AppServerTestBase() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun missingBookPopsOnceAfterComposition() {
        val page = CategoryPage()
        var pops = 0
        val nav = object : AppNavigator {
            override fun navigate(dest: Int, args: Bundle?) = Unit
            override fun back() { pops++ }
        }
        compose.setContent { page.Render(nav) }
        compose.waitForIdle()
        assertEquals(1, pops)
    }

    @Test fun dialogTakesTheUpdatedRowByIdAndShowsRefundMatchingWithoutSilentWrite() {
        ToastUtils.init(app)
        PrefManager.bookApp = "com.wangc.bill"
        PrefManager.yimuMcpEnabled = true
        PrefManager.yimuRefundAiEnabled = false
        for ((pkg, silent) in listOf("com.wangc.bill" to false, "com.wangc.bill" to true, "com.mutangtech.qianji" to false)) {
            PrefManager.bookApp = pkg
            PrefManager.yimuMcpSilentWrite = silent
            val bill = BillInfoModel(id = 12, money = 18.0)
            val dialog = compose.runOnUiThread { BillEditorDialog(compose.activity).setBillInfo(bill).also { it.show() } }
            compose.waitForIdle()
            val field = BillEditorDialog::class.java.getDeclaredField("state").apply { isAccessible = true }
            compose.runOnIdle {
                val state = field.get(dialog) as BillEditorState
                assertEquals(pkg == "com.wangc.bill", state.features.yiMu)
                dialog.setBillInfo(bill.copy(money = 19.0, shopName = "新商户", fee = -2.0))
                assertEquals("19", state.amountText)
                assertEquals("新商户", state.bill.shopName)
                assertEquals("-2", state.feeText)
                for (bad in listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
                    state.bill.money = bad
                    dialog.confirm()
                    assertTrue(dialog.isShowing)
                }
                dialog.dismissImmediately()
            }
        }
        assertEquals(0, license.requestCount)
    }

    @Test fun realLegacyHtmlGetsFirstReadyAndReleaseClearsCallback() {
        val vm = AnalysisDetailViewModel(5, { AnalysisTaskModel().apply { resultHtml = "<div>Legacy</div>" } }) {
            ReportBranding("logo", "app", "test")
        }
        compose.runOnIdle { vm.togglePrivacy(); vm.load() }
        val show = mutableStateOf(true)
        var web: WebView? = null
        compose.setContent {
            TestTheme { if (show.value) AnalysisDetailScreen(vm, {}, {}, configureWeb = { web = it }) }
        }
        compose.waitUntil(5000) { web != null }
        compose.runOnIdle {
            val view = requireNotNull(web)
            val data = shadowOf(view).lastLoadDataWithBaseURL
            assertTrue(data.data.contains("<div>Legacy</div>"))
            val client = view.webViewClient
            client.onPageFinished(view, "about:blank")
            assertNull(vm.runJs)
            client.onPageFinished(view, data.baseUrl)
            assertNotNull(vm.runJs)
            assertEquals("togglePrivacyMode(true)", shadowOf(view).lastEvaluatedJavascript)
            show.value = false
        }
        compose.waitForIdle()
        assertNull(vm.runJs)
    }

    @Test fun grantWhileStoppedDefersListeningAndHonorsLatestCallback() {
        ToastUtils.init(app)
        val pm = shadowOf(app.packageManager)
        val component = ComponentName("test.voice", "test.voice.Recognizer")
        pm.addServiceIfNotPresent(component)
        pm.addIntentFilterForService(component, IntentFilter(RecognitionService.SERVICE_INTERFACE))
        shadowOf(app).denyPermissions(android.Manifest.permission.RECORD_AUDIO)
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        val launcher = object : ActivityResultRegistryOwner {
            var request = -1
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                    input: I, options: ActivityOptionsCompat?) { request = requestCode }
            }
        }
        val index = mutableStateOf(1)
        val seen = mutableListOf<String>()
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalActivityResultRegistryOwner provides launcher) {
                val current = index.value
                TestTheme { VoiceInput(true) { seen += "$current/$it" } }
            }
        }
        compose.onNodeWithTag("agent:voice").performClick()
        compose.runOnIdle {
            assertTrue(launcher.request >= 0)
            owner.lifecycle.currentState = Lifecycle.State.CREATED
            assertTrue(launcher.activityResultRegistry.dispatchResult(launcher.request, true))
            assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            val started = requireNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            assertSame(started, ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            index.value = 2
        }
        compose.runOnIdle {
            shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer()).triggerOnResults(Bundle().apply {
                putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("已授权"))
            })
            assertEquals(listOf("2/已授权"), seen)
        }
    }
}
