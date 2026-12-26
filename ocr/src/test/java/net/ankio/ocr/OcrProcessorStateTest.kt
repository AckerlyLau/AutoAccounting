package net.ankio.ocr

import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*

/** OcrProcessor 状态管理测试（不依赖 native PaddleOCR 引擎）。 */
class OcrProcessorStateTest {

    @Test fun installedProviderTracksLiveDebugSetting() {
        var enabled = true
        OcrProcessor().debug { enabled }.use { processor ->
            assertTrue(processor.debugEnabled)
            enabled = false
            assertFalse(processor.debugEnabled)
            enabled = true
            assertTrue(processor.debugEnabled)
        }
    }

    @Test fun debugDefaultIsFalse() {
        val processor = OcrProcessor()
        assertEquals(false, processor.debugEnabled)
        // debug() 应写入同一状态
        processor.debug(true)
        assertEquals(true, processor.debugEnabled)
    }

    @Test fun logSinkDefaultIsNull() {
        val processor = OcrProcessor()
        assertNull("logSink should be null by default", processor.logSink)
        // log() 注册后应非空
        processor.log { _, _ -> }
        assertNotNull(processor.logSink)
    }

    @Test fun closeDelegatesToRelease() {
        // 验证 close() 行为与 release() 一致：都可以安全调用
        val processor = OcrProcessor()
        processor.close()
        // close 后可再次调用 release/close，不应抛异常
        processor.release()
        processor.close()
    }

    @Test fun releaseIsIdempotent() {
        val processor = OcrProcessor()
        processor.release()
        processor.release()
        processor.release()
        // 多次 release 不应抛异常
    }

    @Test fun lateLoadIsDisposedExactlyOnce() = verifyDeferredClose(loading = true)

    @Test fun inferenceOwnsTheHandleUntilItReturns() = verifyDeferredClose(loading = false)

    private fun verifyDeferredClose(loading: Boolean) {
        val calls = AtomicInteger()
        val engine = NativeEngine<Int> { calls.incrementAndGet() }
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        fun pause(): Int {
            entered.countDown()
            assertTrue(resume.await(5, TimeUnit.SECONDS))
            assertEquals(0, calls.get())
            return 23
        }
        try {
            val work = pool.submit {
                if (loading) engine.load { pause() }
                else {
                    engine.load { 23 }
                    engine.use { assertEquals(it, pause()) }
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            repeat(3) { engine.release() }
            assertEquals(0, calls.get())
            resume.countDown()
            work.get(5, TimeUnit.SECONDS)
            engine.load { error("must not reopen") }
            engine.release()
            assertEquals(1, calls.get())
            assertTrue(runCatching { engine.use { it } }.isFailure)
        } finally {
            resume.countDown()
            pool.shutdownNow()
        }
    }
}
