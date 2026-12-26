package net.ankio.auto.storage

import com.google.gson.Gson
import net.ankio.auto.http.api.LogAPI
import org.ezbook.server.constant.LogLevel
import org.robolectric.shadows.ShadowLog
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.utils.ExceptionHandler
import net.ankio.auto.utils.PrefManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class DiagnosticsGuardTest : AppServerTestBase() {
    @Test fun logExportImmediatelyAfterBurstRetainsOrderAndSafeCauseChain() {
        PrefManager.webdavPassword = "placeholder-credential"
        val output = mutableListOf<String>()
        Logger.extendLoggerPrinter = { output.add(it) }
        try {
            repeat(20) { Logger.i("fifo-entry-$it") }
            val cause = IllegalArgumentException("test cause")
            Logger.e("trace test", IllegalStateException("test message", cause))
            Logger.e("Authorization: Bearer sample-value", IllegalStateException("placeholder-credential"))
            Logger.w("shopName=sample-store")
            val file = drive { Logger.packageLogs(app) }.readText()
            for (text in listOf(file, output.joinToString("\n"))) {
                assertTrue("IllegalStateException: test message" in text)
                assertTrue("Caused by: java.lang.IllegalArgumentException: test cause" in text)
                assertTrue("DiagnosticsGuardTest.kt:" in text)
                assertFalse("sample-value" in text || "placeholder-credential" in text || "sample-store" in text)
            }
            val numbers = Regex("fifo-entry-([0-9]+)").findAll(file).map { it.groupValues[1].toInt() }.toList()
            assertEquals((0..19).toList(), numbers.reversed())
        } finally {
            Logger.extendLoggerPrinter = null
        }
    }

    @Test fun cyclicBackgroundCrashDelegatesWithoutLaunchingAndPrunesFiles() {
        val old = Thread.getDefaultUncaughtExceptionHandler()
        var calls = 0
        val dir = File(app.cacheDir, "crash").apply { mkdirs() }
        repeat(13) { dir.resolve("old$it").writeText("old") }
        try {
            Thread.setDefaultUncaughtExceptionHandler { _, _ -> calls++ }
            ExceptionHandler.init(app)
            PrefManager.apiKey = "sample-credential"
            val top = IllegalStateException("sample-credential")
            top.initCause(IllegalArgumentException("remark=sample-remark", top))
            Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), top)
            assertEquals(1, calls)
            assertNull(shadowOf(app).nextStartedActivity)
            val files = dir.listFiles().orEmpty()
            assertTrue(files.size <= 10)
            val report = files.single { it.extension == "log" }.readText()
            assertTrue("Caused by: java.lang.IllegalArgumentException" in report)
            assertFalse("sample-credential" in report || "sample-remark" in report)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(old)
        }
    }

    private fun logSinks(write: () -> Unit): Map<String, String> {
        PrefManager.debugMode = true
        ShadowLog.clear()
        write()
        val exported = drive { Logger.packageLogs(app) }.readText()
        return mapOf(
            "Logcat" to ShadowLog.getLogs().joinToString { it.msg.orEmpty() },
            "Room" to drive { LogAPI.list(limit = 100).joinToString { it.message } },
            "export" to exported,
        )
    }

    @Test fun allSixSmsDiagnosticsRemainReadable() {
        val sms = listOf("SMS parse failed", "SMS skipped: body empty",
            "SMS skipped: no keyword matched", "SMS skipped: blacklist matched",
            "SMS analysis started", "SMS analysis result: billId=42")
        val sinks = logSinks { sms.forEach { Logger.d(it) } }
        for ((sink, text) in sinks) assertTrue(sink, sms.all { it in text })
        assertEquals("account lookup failed", LogPrivacy.clean("account lookup failed"))
    }

    @Test fun replacingOrClearingOneCredentialDoesNotAffectOtherSlots() {
        PrefManager.apiKey = "retired-marker"
        PrefManager.agentApiKey = "agent-marker"
        PrefManager.webdavPassword = "P7R"
        PrefManager.apiKey = "active-marker"
        val result = LogPrivacy.clean("retired-marker active-marker agent-marker (P7R) AP7R9")
        assertTrue(result == "retired-marker *** *** (***) AP7R9")
        PrefManager.apiKey = ""
        assertTrue(LogPrivacy.clean("active-marker agent-marker") == "active-marker ***")
    }

    @Test fun rawAndEscapedRegisteredCredentialsAreMaskedInMessagesAndCauses() {
        val secret = "SLOT_HEAD+\"quoted\\SLOT_TAIL=="
        PrefManager.yimuMcpToken = secret
        val quoted = Gson().toJson(secret)
        val variants = listOf(secret, quoted, Gson().toJson(quoted), java.net.URLEncoder.encode(secret, "UTF-8"))
        val sinks = logSinks {
            variants.forEach { value ->
                assertTrue("***" in LogPrivacy.clean(value))
                Logger.e("request $value", IllegalStateException("safe detail", java.io.IOException(value)))
            }
        }
        for ((sink, text) in sinks) {
            assertTrue(sink, "safe detail" in text && "Caused by: java.io.IOException" in text)
            assertFalse(sink, "SLOT_HEAD" in text || "SLOT_TAIL" in text)
        }
    }

    @Test fun authenticationAndBillFieldsArePrivateAcrossLogcatRoomAndExport() {
        val samples = listOf(
            "Authorization: Bearer PRIVATE_AUTH", "Basic PRIVATE_BASIC", "api_key=PRIVATE_API",
            "token: PRIVATE_TOKEN", """password="PRIVATE_PASS with spaces END_MARKER"""",
            "https://test:PRIVATE_LOGIN@example.invalid/ledger", "https://example.invalid/path?token=PRIVATE_QUERY",
            "shopName=PRIVATE_STORE; shopItem=PRIVATE_ITEM", "accountNameFrom=PRIVATE_ACCOUNT",
            "remark=PRIVATE_NOTE with spaces END_MARKER", "短信正文：PRIVATE_SMS",
            "rawText=PRIVATE_FIRST\nPRIVATE_LINE2", "rawText=交易提醒，尾号为PRIVATE_CARD",
            Gson().toJson(mapOf("remark" to "PRIVATE_DETAIL with spaces END_MARKER")),
        )
        val sinks = logSinks {
            samples.forEach { Logger.log(LogLevel.FATAL, it, IllegalArgumentException(it)) }
        }
        // 真实通知正文常含换行。失败时只指出泄漏的出口，不在断言中打印日志原文。
        assertEquals(emptySet<String>(), sinks.filterValues { "PRIVATE_LINE2" in it }.keys)
        for ((sink, text) in sinks) {
            assertTrue(sink, "IllegalArgumentException" in text && "***" in text)
            assertFalse(sink, "PRIVATE_" in text || "END_MARKER" in text || "Authorization: Bearer" in text)
        }
        assertEquals("request *** status=200", LogPrivacy.clean("request Authorization: Bearer secret-code status=200"))
        val redacted = LogPrivacy.clean("step=1 remark=one two three; sms:短信 正文, status=ok")
        assertTrue("step=1" in redacted && "status=ok" in redacted)
        assertFalse("one" in redacted || "three" in redacted || "正文" in redacted)
    }
}
