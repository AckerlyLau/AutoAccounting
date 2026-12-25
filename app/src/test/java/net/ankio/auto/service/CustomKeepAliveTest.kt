package net.ankio.auto.service

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.os.Process
import android.provider.Telephony
import android.service.notification.StatusBarNotification
import android.text.SpannableString
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.LocalNetwork
import net.ankio.auto.service.overlay.OverlayHostContext
import net.ankio.auto.service.overlay.OverlayLifecycleOwner
import net.ankio.auto.testing.TestApp
import net.ankio.auto.utils.PrefManager
import net.ankio.auto.utils.SystemUtils.findLifecycleOwner
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class CustomKeepAliveTest {
    private val app: TestApp = ApplicationProvider.getApplicationContext()
    private val mock = MockWebServer()
    private val defaultBase = LocalNetwork.baseUrl

    @Before
    fun setUp() {
        PrefManager.useForTest(app.getSharedPreferences("custom_test", Context.MODE_PRIVATE).also { it.edit().clear().commit() })
        repeat(20) { mock.enqueue(MockResponse().setBody("""{"code":200,"msg":"ok","data":null}""")) }
        mock.start()
        LocalNetwork.baseUrl = mock.url("/").toString().trimEnd('/')
    }

    @After
    fun tearDown() {
        PrefManager.useForTest(null)
        LocalNetwork.beforeRequest = null
        LocalNetwork.baseUrl = defaultBase
        mock.shutdown()
    }

    @Test
    fun customDefaultsArePrivacyAndZeroOverlayFirst() {
        assertFalse(PrefManager.keepAliveOverlay)
        assertFalse(PrefManager.hideFromRecents)
        assertFalse(PrefManager.noForegroundService)
        assertFalse(PrefManager.sendErrorReport)
        assertFalse(PrefManager.autoCheckAppUpdate)
        assertTrue(PrefManager.autoCheckRuleUpdate)
    }

    @Test
    fun overlayHostContextProvidesOverlayLifecycleOwner() {
        val ctx = OverlayHostContext(app)
        val owner = ctx.findLifecycleOwner()
        assertTrue(owner is OverlayLifecycleOwner)
        ctx.markActive()
        assertEquals(Lifecycle.State.RESUMED, owner.lifecycle.currentState)
        ctx.markDestroyed()
        assertEquals(Lifecycle.State.DESTROYED, owner.lifecycle.currentState)
    }

    @Test
    @Suppress("DEPRECATION")
    fun notificationServiceReadsSpannableCharSequenceExtras() {
        PrefManager.appWhiteList = mutableListOf("com.tencent.mm")
        PrefManager.dataFilter = "支付"
        PrefManager.dataFilterBlacklist = ""

        val title = SpannableString("微信支付")
        val text = SpannableString("您已支付 12.34 元 #spannable-${System.nanoTime()}")
        val notification = Notification.Builder(app, "c")
            .setContentTitle(title)
            .setContentText(text)
            .setWhen(1_700_000_000_123L)
            .build()
        val sbn = StatusBarNotification(
            "com.tencent.mm", "com.tencent.mm", 99, null,
            Process.myUid(), 0, 0, notification, Process.myUserHandle(), 1_700_000_000_123L
        )
        NotificationService().onNotificationPosted(sbn)

        val deadline = System.currentTimeMillis() + 3000
        var reqPath: String? = null
        var reqBody: String? = null
        while (System.currentTimeMillis() < deadline && reqPath == null) {
            ShadowLooper.idleMainLooper()
            mock.takeRequest(20, TimeUnit.MILLISECONDS)
                ?.takeIf { it.path?.contains("js/analysis") == true }
                ?.let {
                    reqPath = it.path
                    reqBody = it.body.readUtf8()
                }
        }
        assertTrue("expected js/analysis call, got $reqPath", reqPath?.contains("js/analysis") == true)
        assertTrue("expected spannable text in body, got $reqBody", reqBody?.contains("12.34") == true)
    }

    @Test
    fun smsReceiverIgnoresMalformedOrEmptyPduIntentWithoutCrashing() {
        val emptyIntent = Intent(Telephony.Sms.Intents.SMS_RECEIVED_ACTION)
        SmsReceiver().onReceive(app, emptyIntent)
        val badIntent = Intent(Telephony.Sms.Intents.SMS_RECEIVED_ACTION).apply {
            putExtra("pdus", arrayOf<ByteArray>())
        }
        SmsReceiver().onReceive(app, badIntent)
    }

    @Test
    fun localNetworkInvokesBeforeRequestHookBeforeGetAndPost() = runBlocking {
        var hookCalls = 0
        LocalNetwork.beforeRequest = { hookCalls++ }
        assertTrue(LocalNetwork.get<String>("ping").isSuccess)
        assertTrue(LocalNetwork.post<String>("ping", "{}").isSuccess)
        assertEquals(2, hookCalls)
    }
}
