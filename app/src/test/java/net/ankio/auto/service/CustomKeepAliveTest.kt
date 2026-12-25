package net.ankio.auto.service

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.os.Process
import android.provider.Telephony
import android.service.notification.StatusBarNotification
import android.text.SpannableString
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.runBlocking
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.service.overlay.OverlayHostContext
import net.ankio.auto.service.overlay.OverlayLifecycleOwner
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.screen.intro.IntroPage
import net.ankio.auto.ui.screen.intro.IntroViewModel
import net.ankio.auto.utils.PrefManager
import net.ankio.auto.utils.SystemUtils.findLifecycleOwner
import org.ezbook.server.constant.Setting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class CustomKeepAliveTest : AppServerTestBase() {

    @Test
    fun customDefaultsArePrivacyAndZeroOverlayFirst() {
        assertFalse(PrefManager.keepAliveOverlay)
        assertFalse(PrefManager.ocrBackTapTrigger)
        assertFalse(PrefManager.hideFromRecents)
        assertFalse(PrefManager.noForegroundService)
        assertFalse(PrefManager.autoCheckAppUpdate)
        assertTrue(PrefManager.autoCheckRuleUpdate)
    }

    @Test
    fun completedIntroSurvivesRemovingTheModePage() {
        val prefs = app.getSharedPreferences("it", Context.MODE_PRIVATE)
        fun isCompleted(index: Int): Boolean {
            prefs.edit().putInt(Setting.INTRO_INDEX, index).commit()
            return IntroViewModel().introCompleted
        }
        assertFalse(isCompleted(IntroPage.SUCCESS.ordinal))
        assertTrue(isCompleted(IntroPage.entries.size))
        assertTrue(isCompleted(IntroPage.entries.size + 1))
    }

    @Test
    fun fullSyncUsesOneBatchAndIgnoresLegacyModeKeys() = runBlocking {
        app.getSharedPreferences("it", Context.MODE_PRIVATE).edit()
            .putString("key_framework", "legacy").putString("framework", "obsolete").commit()
        assertTrue(PrefManager.syncAllToBackend())
        val body = net.ankio.auto.http.api.SettingAPI.list().associate { it.key to it.value }
        assertTrue(body.size > 40)
        assertFalse("framework" in body)
        assertFalse("key_framework" in body)
        assertEquals(PrefManager.bookApp, body[Setting.BOOK_APP_ID])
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

        assertTrue(waitForData()?.data.orEmpty().contains("12.34"))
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
}
