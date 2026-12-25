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
        CoreRuntime.init(app)
    }

    @After fun tearDownDb() = db.close()

}
