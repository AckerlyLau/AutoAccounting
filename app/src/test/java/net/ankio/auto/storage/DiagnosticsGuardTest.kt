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

    @Test fun multilineAndSerializedSecretsAreMaskedBeforeAllLogSinks() {
        val gson = com.google.gson.Gson()
        val key = "api-marker=\"quoted\\word+ extra"
        PrefManager.apiKey = key
        PrefManager.webdavPassword = "P7R"
        val output = mutableListOf<String>()
        Logger.extendLoggerPrinter = { output.add(it) }
        try {
            Logger.w("rawText=message\r\nbody-marker\nend")
            Logger.e("request", IllegalStateException("retry failed (P7R)"))
            Logger.e("response", IllegalArgumentException(gson.toJson(gson.toJson(mapOf("remark" to "nested-marker")))))
            Logger.e("invalid " + gson.toJson(gson.toJson(key)))
            Logger.w(java.net.URLEncoder.encode(gson.toJson(key), "UTF-8"))
            val file = drive { Logger.packageLogs(app) }.readText()
            val rows = drive { db.logDao().loadPage(100, 0) }.joinToString("\n") { it.message }
            for (log in listOf(file, rows, output.joinToString("\n"))) {
                assertTrue("java.lang.IllegalArgumentException" in log)
                listOf("api-marker", "body-marker", "nested-marker", "P7R").forEach {
                    assertFalse("unmasked probe: $it", it in log)
                }
            }
        } finally {
            Logger.extendLoggerPrinter = null
        }
    }

    @Test fun smsDiagnosticsKeepContextButNotQuotedOrMultiwordFields() {
        val ordinary = listOf("SMS parse failed", "SMS skipped: body empty",
            "SMS skipped: no keyword matched", "SMS skipped: blacklist matched",
            "SMS analysis started", "SMS analysis result: billId=23", "account lookup failed")
        ordinary.forEach { assertEquals(it, LogPrivacy.clean(it)) }
        val redacted = LogPrivacy.clean("step=1 remark=one two three; sms:短信 正文, status=ok")
        assertTrue("step=1" in redacted && "status=ok" in redacted)
        assertFalse("one" in redacted || "three" in redacted || "正文" in redacted)
        LogPrivacy.protect("test", "retired-marker")
        LogPrivacy.protect("test", "active-marker")
        val result = LogPrivacy.clean("retired-marker active-marker Bearer uuuuuu remain")
        assertEquals("retired-marker *** *** remain", result)
        assertEquals("request *** status=200", LogPrivacy.clean("request Authorization: Bearer secret-code status=200"))
    }

    @Test fun registeredCredentialsOverlappingFieldBoundariesAreRedactedAsAWhole() {
        PrefManager.debugMode = true
        ShadowLog.clear()
        val messages = listOf(' ', ',', ';', '+', '&').flatMap { separator ->
            val key = "LEFT_PROBE${separator}RIGHT_PROBE"
            val short = "Qr${separator}Zx"
            LogPrivacy.protect("long-$separator", key)
            LogPrivacy.protect("short-$separator", short)
            listOf("Bearer ", "Authorization: Bearer ", "remark=").map { field ->
                val message = "$field$key; value=$field$short; status=ok"
                assertEquals("step=1 ***; value=***; status=ok", LogPrivacy.clean("step=1 $message"))
                message
            }
        }
        // 短口令只在独立词边界生效，保留普通诊断。
        assertEquals("AQr,ZxB", LogPrivacy.clean("AQr,ZxB"))
        messages.forEachIndexed { index, message ->
            Logger.log(LogLevel.FATAL, "request-$index $message", IllegalArgumentException("error-$index $message"))
        }
        val exported = drive { Logger.packageLogs(app) }.readText()
        val database = drive { LogAPI.list(limit = 150).joinToString { it.message } }
        val logcat = ShadowLog.getLogs().joinToString { it.msg.orEmpty() }
        for (text in listOf(logcat, database, exported)) {
            messages.indices.forEach { assertTrue("request-$it " in text && "error-$it " in text) }
            assertFalse("LEFT_PROBE" in text || "RIGHT_PROBE" in text || "Zx;" in text)
        }
    }

    @Test fun escapedMultiwordFieldsPreserveTheirContextInAllThreeSinks() {
        PrefManager.debugMode = true
        ShadowLog.clear()
        val gson = Gson()
        val samples = listOf("remark", "rawText", "sms", "accountNameFrom", "password").flatMap { key ->
            val json = gson.toJson(mapOf(key to "PROBE_HEAD\"quoted tail PROBE_END"))
            listOf(json, gson.toJson(json), gson.toJson(gson.toJson(json)),
                "%7B%22$key%22%3A%22PROBE_HEAD a b PROBE_END%22%7D",
                "$key=PROBE_HEAD%20quoted tail PROBE_END")
        }
        samples.forEachIndexed { index, sample ->
            Logger.log(LogLevel.FATAL, "ctx-$index-start $sample; ctx-$index-end",
                IllegalArgumentException("cause-$index $sample; status=ok"))
        }
        val exported = drive { Logger.packageLogs(app) }.readText()
        val database = drive { LogAPI.list(limit = 150).joinToString { it.message } }
        val logcat = ShadowLog.getLogs().joinToString { it.msg.orEmpty() }
        for (text in listOf(logcat, database, exported)) {
            samples.indices.forEach {
                assertTrue("missing context $it", "ctx-$it-start" in text && "ctx-$it-end" in text)
                assertTrue("missing diagnostic $it", "cause-$it " in text)
            }
            assertFalse("PROBE_HEAD" in text || "PROBE_END" in text)
        }
    }

    @Test fun nestedFieldsWithPunctuationNeverExposeTheTailOrEraseSurroundingDiagnostics() {
        PrefManager.debugMode = true
        ShadowLog.clear()
        val gson = Gson()
        val samples = buildList {
            add("""body: {"password":"多词，含分隔符；尾段"}""")
            for (key in listOf("password", "token", "apiKey", "accountNameFrom", "remark", "rawText")) {
                val json = gson.toJson(mapOf(key to "R3HEAD, quoted\" text; R3TAIL"))
                add("body: $json")
                add("body=R3OUTER $json")
                add("短信正文：$json")
                add("remark=$json")
                add("body=${gson.toJson(json)}")
                add("rawText=${java.net.URLEncoder.encode(json, "UTF-8")}")
            }
        }
        samples.forEachIndexed { i, field ->
            Logger.log(LogLevel.FATAL, "start-$i! $field; end-$i!",
                IllegalArgumentException("cause-$i! $field; final-$i!"))
        }
        val sms = listOf("SMS parse failed", "SMS skipped: body empty", "SMS skipped: no keyword matched",
            "SMS skipped: blacklist matched", "SMS analysis started", "SMS analysis result: billId=42")
        sms.forEach { Logger.w(it) }
        val exported = drive { Logger.packageLogs(app) }.readText()
        val room = drive { LogAPI.list(limit = 150).joinToString { it.message } }
        val logcat = ShadowLog.getLogs().joinToString { it.msg.orEmpty() }
        for ((sink, text) in listOf("logcat" to logcat, "room" to room, "export" to exported)) {
            samples.indices.forEach { i ->
                assertTrue("missing $sink context $i", "start-$i!" in text && "end-$i!" in text)
                assertTrue("missing $sink cause $i", "cause-$i!" in text && "final-$i!" in text)
            }
            assertTrue("missing $sink diagnostics", sms.all { it in text } && "IllegalArgumentException" in text)
            val markers = listOf("多词", "含分隔符", "尾段", "R3OUTER", "R3HEAD", "R3TAIL")
            assertFalse("nested field exposed by $sink", markers.any { it in text })
        }
    }

    @Test fun literalPercentEscapesAndEncodedCausesArePrivateAtEverySink() {
        val gson = com.google.gson.Gson()
        val value = "synthetic-percent%20=\"mark\\word"
        PrefManager.webdavPassword = value
        val output = mutableListOf<String>()
        Logger.extendLoggerPrinter = { output.add(it) }
        try {
            val quoted = gson.toJson(value)
            val encoded = java.net.URLEncoder.encode(quoted, "UTF-8")
            assertEquals("***", LogPrivacy.clean(quoted))
            assertEquals("***", LogPrivacy.clean(encoded))
            // 多层嵌套可以保留外层 JSON 引号，凭据内容必须完全消失。
            val nested = gson.toJson(quoted)
            for (body in listOf(nested, java.net.URLEncoder.encode(nested, "UTF-8"))) {
                val safe = LogPrivacy.clean(body)
                assertTrue(safe == "***" || safe == "\"***\"" || safe == "%22***%22")
                assertFalse("synthetic-percent" in safe || "mark" in safe || "word" in safe)
            }
            Logger.w("invalid value $quoted")
            Logger.e("failed", IllegalStateException("safe detail", java.io.IOException(encoded)))
            val file = drive { Logger.packageLogs(app) }.readText()
            val rows = drive { db.logDao().loadPage(100, 0) }.joinToString("\n") { it.message }
            for (log in listOf(file, rows, output.joinToString("\n"))) {
                assertFalse("synthetic-percent" in log)
                assertTrue("safe detail" in log && "Caused by: java.io.IOException: ***" in log)
            }
        } finally {
            Logger.extendLoggerPrinter = null
        }
    }
}
