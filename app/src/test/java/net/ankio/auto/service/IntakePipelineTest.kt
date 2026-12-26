package net.ankio.auto.service

import android.app.Notification
import android.content.Intent
import android.os.Process
import android.provider.Telephony
import android.service.notification.StatusBarNotification
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.utils.PrefManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 通知/短信入口：白名单、关键字、黑名单、去重过滤后才发起识别请求，且参数正确 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class IntakePipelineTest : AppServerTestBase() {
    private val seq = System.nanoTime()

    @Before fun setUp() {
        PrefManager.appWhiteList = mutableListOf("com.tencent.mm")
        PrefManager.dataFilter = "支付\n收款"
        PrefManager.dataFilterBlacklist = "广告"
    }

    private var lastId = 0L
    private fun next() = waitForData(lastId)?.also { lastId = it.id }

    @Suppress("DEPRECATION")
    private fun post(pkg: String, title: String, text: String, id: Int, `when`: Long) {
        val n = Notification.Builder(app, "c").setContentTitle(title).setContentText(text).setWhen(`when`).build()
        val sbn = StatusBarNotification(pkg, pkg, id, null, Process.myUid(), 0, 0, n, Process.myUserHandle(), `when`)
        NotificationService().onNotificationPosted(sbn)
    }

    @Test fun notificationFilteringAndDedup() {
        val t = 1_700_000_000_000L + seq % 1000
        post("com.tencent.mm", "微信支付", "支付成功 ¥31.00 #$seq", 1, t)
        val r = next()!!
        assertEquals("NOTICE", r.type.name)
        assertEquals("com.tencent.mm", r.app)
        val body = r.data
        assertTrue(body, body.contains("微信支付") && body.contains("31.00"))

        post("com.tencent.mm", "微信支付", "支付成功 ¥31.00 #$seq", 1, t)   // 同一事件重投
        post("com.other.app", "微信支付", "支付成功 #$seq b", 2, t)         // 不在白名单
        post("com.tencent.mm", "群消息", "今天吃什么 #$seq", 3, t)           // 无关键字
        post("com.tencent.mm", "微信支付", "支付广告 #$seq", 4, t)           // 黑名单
        post("com.tencent.mm", "", "", 5, t)                                  // 空
        assertEquals("only the first event is analysed", null, next())

        post("com.tencent.mm", "微信支付", "支付成功 ¥31.00 #$seq", 1, t + 30_000) // 真实的第二笔
        assertEquals("NOTICE", next()!!.type.name)
    }

    @Test fun smsAppNotificationIsAnalysedAsSms() {
        PrefManager.appWhiteList = mutableListOf("com.android.mms")
        post("com.android.mms", "95588", "您尾号1234卡支付 ¥9.9 #$seq", 1, 1L)
        val r = next()!!
        assertEquals("DATA", r.type.name)
        assertEquals("com.android.phone", r.app)
    }

    /** 构造 UCS2 编码的 SMS-DELIVER PDU */
    private fun pdu(from: String, body: String): ByteArray {
        val digits = from.padEnd(from.length + from.length % 2, 'F')
        val addr = digits.chunked(2).joinToString("") { "${it[1]}${it[0]}" }
        val ud = body.toByteArray(Charsets.UTF_16BE)
        val hex = "00" + "04" + "%02X".format(from.length) + "81" + addr + "00" + "08" +
            "62109121000000" + "%02X".format(ud.size) + ud.joinToString("") { "%02X".format(it) }
        return hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    private fun sms(body: String) = Intent(Telephony.Sms.Intents.SMS_RECEIVED_ACTION).apply {
        putExtra("pdus", arrayOf<Any>(pdu("95588", body)))
        putExtra("format", "3gpp")
    }

    @Test fun smsReceiverFiltersSpoofingDupesAndKeywords() {
        val body = "工商银行 您尾号1234卡支付 9.90元 #$seq"
        SmsReceiver().onReceive(app, Intent("fake.action").apply { putExtras(sms(body)) })
        assertEquals("spoofed action ignored", null, next())

        SmsReceiver().onReceive(app, sms(body))
        val r = next()!!
        assertEquals("DATA", r.type.name)
        val json = r.data
        assertTrue(json, json.contains("95588") && json.contains("尾号1234"))

        SmsReceiver().onReceive(app, sms(body))               // 重复投递
        SmsReceiver().onReceive(app, sms("验证码 123456 #$seq")) // 无关键字
        assertEquals(null, next())
    }

    @Test fun smsNotificationRejectedBeforeDedupCannotConsumeTheReceiverEvent() {
        val body = "银行支付 31 元 #$seq"
        post("com.android.mms", "95588", body, 200, 100)
        SmsReceiver().onReceive(app, sms(body))
        assertEquals("DATA", next()!!.type.name)
    }

    @Test fun acceptedMessagingAppsAreSmsAndBlankExpandedTextKeepsTheBody() {
        for ((id, pkg) in listOf("com.google.android.apps.messaging", "com.samsung.android.messaging").withIndex()) {
            PrefManager.appWhiteList = mutableListOf(pkg)
            val body = "支付成功 $id #$seq"
            val notice = Notification.Builder(app, "c").setContentTitle("95588").setContentText(body).build()
            notice.extras.putCharSequence(Notification.EXTRA_BIG_TEXT, "   ")
            NotificationService().onNotificationPosted(StatusBarNotification(
                pkg, pkg, id, null, Process.myUid(), 0, 0, notice, Process.myUserHandle(), 10L
            ))
            val row = next()!!
            assertEquals("DATA", row.type.name)
            assertTrue(row.data.contains(body))
        }
    }

    @Test fun rejectedKeywordsDoNotReserveNoticeOrSmsKeys() {
        for ((id, pkg) in listOf("com.android.mms", "com.tencent.mm").withIndex()) {
            val text = "支付广告 $id $seq"
            PrefManager.appWhiteList = mutableListOf(pkg)
            PrefManager.dataFilterBlacklist = "广告"
            post(pkg, "95588", text, id, 11)
            PrefManager.dataFilterBlacklist = ""
            post(pkg, "95588", text, id, 11)
            assertTrue(next()!!.data.contains(text))
        }
    }
}
