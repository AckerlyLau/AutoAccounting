package net.ankio.auto.http.api

import kotlinx.coroutines.runBlocking
import org.ezbook.server.constant.LogLevel
import org.ezbook.server.log.BaseLogger
import org.ezbook.server.log.ServerLog
import org.ezbook.server.log.containsSensitiveText
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class LogApiTest : CoreTestBase() {
    @Test fun resetDiscardsThePendingBatchBeforeTheNextDatabase() = runBlocking<Unit> {
        LogAPI.resetForTest()
        LogAPI.add(LogLevel.INFO, "Test", "LogApiTest", "earlier")
        LogAPI.resetForTest()
        LogAPI.add(LogLevel.INFO, "Test", "LogApiTest", "current")
        LogAPI.flush()
        assertEquals(listOf("current"), LogAPI.list(appFilter = "Test").map { it.message })
    }

    @Test fun debugModeIsAnImmediateFlagAndOnlyCheckedOncePerCall() {
        val previous = ServerLog.debugMode
        try {
            ServerLog.debugMode = true
            assertTrue(ServerLog.isDebugMode())
            ServerLog.debugMode = false
            assertFalse(ServerLog.isDebugMode())
            var checks = 0
            val log = object : BaseLogger() {
                override fun isDebugMode(): Boolean {
                    checks++
                    return true
                }
            }
            log.d("debug")
            assertEquals(1, checks)
        } finally {
            ServerLog.debugMode = previous
        }
    }

    @Test fun mixedOrdinaryEscapesHaveABoundedCostAndDoNotCountAsSecrets() {
        var checks = 0
        val text = "A%2520B+%E4%B8%AD\\u0025%25\\n%3A".repeat(1024)
        assertFalse(containsSensitiveText(text) { checks++; false })
        assertTrue(checks <= 10)
        assertTrue(containsSensitiveText("safe+%255Cu0041%2542") { "safe AB" in it })
    }
}
