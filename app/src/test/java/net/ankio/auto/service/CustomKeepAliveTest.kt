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
        val expected = setOf(
            Setting.RULE_VERSION, Setting.LANDSCAPE_DND, Setting.AUTO_GROUP, Setting.AUTO_GROUP_TIME_THRESHOLD,
            Setting.AUTO_TRANSFER_RECOGNITION, Setting.AUTO_TRANSFER_TIME_THRESHOLD, Setting.AI_BILL_RECOGNITION,
            Setting.AI_VISION_RECOGNITION, Setting.NOTE_FORMAT, Setting.AI_CATEGORY_RECOGNITION,
            Setting.SETTING_ASSET_MANAGER, Setting.SETTING_CURRENCY_MANAGER, Setting.SETTING_BASE_CURRENCY,
            Setting.AUTO_ASSET_MAPPING, Setting.AI_ASSET_MAPPING, Setting.DEFAULT_BOOK_NAME, Setting.FEATURE_AI_AVAILABLE,
            Setting.API_PROVIDER, Setting.API_URI, Setting.API_MODEL, Setting.AI_BILL_RECOGNITION_PROMPT,
            Setting.AI_ASSET_MAPPING_PROMPT, Setting.AI_CATEGORY_RECOGNITION_PROMPT, Setting.AI_SUMMARY_PROMPT,
            Setting.AI_MONTHLY_SUMMARY, Setting.RULE_MATCH_INCLUDE_DISABLED, Setting.DEBUG_MODE,
        )
        assertEquals(expected, body.keys)
        assertTrue(body.isNotEmpty() && Setting.DEBUG_MODE in body)
        assertFalse("framework" in body)
        assertFalse("key_framework" in body)
        assertFalse(Setting.BOOK_APP_ID in body || Setting.API_KEY in body)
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
