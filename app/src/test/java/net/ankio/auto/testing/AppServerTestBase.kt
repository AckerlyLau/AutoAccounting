package net.ankio.auto.testing

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import net.ankio.auto.App
import net.ankio.auto.http.LicenseNetwork
import net.ankio.auto.storage.CacheManager
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.MockWebServer
import org.ezbook.server.runtime.CoreRuntime
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import kotlinx.coroutines.async
import org.junit.After
import org.junit.Before

/**
 * App 层集成测试基类：进程内核心（内存 Room）+ 授权服务桩（MockWebServer）。
 */
abstract class AppServerTestBase {
    protected val app: TestApp = ApplicationProvider.getApplicationContext()
    protected lateinit var db: AppDatabase
    protected val license = MockWebServer()
    private val defaultLicense = LicenseNetwork.url

    @Before fun startServers() {
        PrefManager.useForTest(app.getSharedPreferences("it", Context.MODE_PRIVATE).also { it.edit().clear().commit() })
        CacheManager.clear()
        net.ankio.theme.ThemeSettings.init(app)
        net.ankio.auto.utils.SystemUtils.init(app)
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        Db.useForTest(db)
        CoreRuntime.init(app)
        license.start()
        LicenseNetwork.url = license.url("/").toString().trimEnd('/')
        App.licenseNetwork = LicenseNetwork()
    }

    @After fun stopServers() {
        license.shutdown()
        LicenseNetwork.url = defaultLicense
        if (Db.get() !== db) Db.get().close()
        db.close()
        PrefManager.useForTest(null)
    }

    protected fun waitForData(afterId: Long = 0L) = drive {
        kotlinx.coroutines.withTimeoutOrNull(3000L) {
            var record = db.dataDao().load(1, 0, "", null, null, null).firstOrNull()
            while (record == null || record.id <= afterId) {
                kotlinx.coroutines.delay(20)
                record = db.dataDao().load(1, 0, "", null, null, null).firstOrNull()
            }
            record
        }
    }

    /** 在 IO 线程执行挂起逻辑，同时推进 Robolectric 主线程（被测代码会切到 Main），避免死锁 */
    protected fun <T> drive(block: suspend () -> T): T {
        @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
        val job = kotlinx.coroutines.GlobalScope.async(kotlinx.coroutines.Dispatchers.IO) { block() }
        val end = System.currentTimeMillis() + 60_000
        while (!job.isCompleted) {
            check(System.currentTimeMillis() < end) { "drive timed out" }
            org.robolectric.shadows.ShadowLooper.idleMainLooper(); Thread.sleep(10)
        }
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        job.getCompletionExceptionOrNull()?.let { throw it }
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        return job.getCompleted()
    }
}
