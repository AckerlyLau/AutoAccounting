package org.ezbook.server.testing

import android.app.Application
import org.ezbook.server.runtime.CoreRuntime
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
abstract class CoreTestBase {
    protected lateinit var app: Application
    protected lateinit var db: AppDatabase

    @Before fun setUpDb() {
        app = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        Db.useForTest(db)
        org.ezbook.server.ledger.yimu.AuditSnapshot.testKey =
            javax.crypto.KeyGenerator.getInstance("AES").generateKey()
        // 测试自行触发并等待任务恢复，避免后台协程抢占用例刚插入的任务。
        CoreRuntime.init(app, resumePending = false)
    }

    @After fun tearDownDb() {
        org.ezbook.server.ledger.yimu.AuditSnapshot.testKey = null
        db.close()
    }

}
