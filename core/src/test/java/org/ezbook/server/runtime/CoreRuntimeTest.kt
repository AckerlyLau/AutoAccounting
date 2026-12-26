package org.ezbook.server.runtime

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.intent.BaseIntent
import org.ezbook.server.intent.IntentType
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CoreRuntimeTest {
    @Test fun concurrentInitPreservesInjectedDatabaseAndSharesNativeLoad() = runBlocking<Unit> {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val injected = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        Db.useForTest(injected)
        try {
            val loads = AtomicInteger()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            List(12) {
                launch(Dispatchers.Default) {
                    CoreRuntime.init(app) {
                        loads.incrementAndGet()
                        started.complete(Unit)
                        release.await()
                    }
                    assertTrue(CoreRuntime.isReady())
                    assertSame(injected, Db.get())
                }
            }.joinAll()
            withTimeout(3000) { started.await() }
            val waiters = List(3) {
                async(start = CoroutineStart.UNDISPATCHED) { CoreRuntime.ensureJsLoaded() }
            }
            assertTrue(waiters.none { it.isCompleted })
            release.complete(Unit)
            waiters.awaitAll()
            assertEquals(1, loads.get())
            assertSame(app, CoreRuntime.application)
            assertEquals(app.packageName, CoreRuntime.packageName)
            val component = BaseIntent(IntentType.OCR).toIntent().component!!
            assertEquals(app.packageName, component.packageName)
            assertEquals("net.ankio.auto.ui.activity.FloatingWindowTriggerActivity", component.className)
            assertEquals(app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty(), CoreRuntime.versionName)
            val result = CompletableDeferred<Application>()
            CoreRuntime.withIO { result.complete(CoreRuntime.application) }
            assertSame(app, withTimeout(3000) { result.await() })
        } finally {
            injected.close()
        }
    }
}
