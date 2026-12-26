package net.ankio.auto.storage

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
            val top = IllegalStateException("sample-credential")
            top.initCause(IllegalArgumentException("sample-remark", top))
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
                assertFalse(listOf("api-marker", "body-marker", "nested-marker", "P7R").any { it in log })
            }
        } finally {
            Logger.extendLoggerPrinter = null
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
