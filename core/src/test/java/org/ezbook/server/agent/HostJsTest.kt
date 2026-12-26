package org.ezbook.server.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class HostJsTest {
    @Test fun concurrentCallsAreIsolatedAndRestartAfterDisconnect() = runBlocking {
        HostJsWorker().use { js ->
            assertEquals("warm", js.evaluate("globalThis.x = 1; data", "warm"))
            val worker = requireNotNull(js.process)
            val values = List(160) { "合成样本\\n$it" }
            assertEquals(values, values.map { async(Dispatchers.Default) {
                js.evaluate("typeof x === 'undefined' ? data : 'shared'", it)
            } }.awaitAll())
            assertSame(worker, js.process)
            val failure = runCatching { js.evaluate("throw Error(data)", "secret-fixture") }.exceptionOrNull()
            assertNotNull(failure)
            assertFalse(failure.toString().contains("secret-fixture"))
            worker.destroyForcibly()
            assertTrue(worker.waitFor(5, TimeUnit.SECONDS))
            assertEquals("restarted", js.evaluate("data", "restarted"))
            assertNotSame(worker, js.process)
        }
    }
}
