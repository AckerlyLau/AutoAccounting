package net.ankio.auto.ui.screen.home.home.cards.status

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import net.ankio.auto.testing.MainDispatcherRule
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.Setting
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class StatusCardViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val prefs = app.getSharedPreferences("status_test", Context.MODE_PRIVATE)
    private var coreRunning = false
    private var coreChecks = 0
    private var localRunning = false
    private val localReady = CompletableDeferred<Boolean>()
    private val waits = mutableListOf<Long>()
    private val vm by lazy {
        StatusCardViewModel(
            isCoreRunning = {
                coreChecks++
                coreRunning
            },
            isLocalRunning = { localRunning },
            awaitLocalReady = { _, timeout ->
                waits += timeout
                localReady.await()
            },
        )
    }

    @Before fun setUp() {
        prefs.edit().clear().commit()
        PrefManager.useForTest(prefs)
    }

    @After fun tearDown() = PrefManager.useForTest(null)

    @Test fun coldStartWaitsForCoreThenLocalService() = runTest {
        vm.refresh(app)
        advanceTimeBy(300L)
        assertTrue(waits.isEmpty())
        assertFalse(vm.isActive.value)

        coreRunning = true
        runCurrent()
        assertEquals(listOf(5_000L), waits)
        assertFalse(vm.isActive.value)
        localReady.complete(true)
        runCurrent()
        assertTrue(vm.isActive.value)
    }

    @Test fun absentCoreTimesOutWithoutStartingLocalService() = runTest {
        vm.refresh(app)
        advanceUntilIdle()
        assertEquals(3_000L, testScheduler.currentTime)
        assertTrue(waits.isEmpty())
        assertFalse(vm.isActive.value)
    }

    @Test fun foregroundServiceMustStillBeRunningWhenLocalServiceBecomesReady() = runTest {
        coreRunning = true
        vm.refresh(app)
        runCurrent()
        assertEquals(listOf(5_000L), waits)
        coreRunning = false
        localReady.complete(true)
        runCurrent()
        assertFalse(vm.isActive.value)
    }

    @Test fun noForegroundModeWaitsOnlyForLocalService() = runTest {
        prefs.edit().putBoolean(Setting.NO_FOREGROUND_SERVICE, true).commit()
        vm.refresh(app)
        runCurrent()
        assertEquals(listOf(5_000L), waits)
        localReady.complete(true)
        runCurrent()
        assertTrue(vm.isActive.value)
        assertEquals(0, coreChecks)
    }

    @Test fun newRefreshCancelsOlderWaitEvenWhenAlreadyActive() = runTest {
        coreRunning = true
        vm.refresh(app)
        runCurrent()
        assertEquals(listOf(5_000L), waits)
        localRunning = true
        vm.refresh(app)
        assertTrue(vm.isActive.value)
        localReady.complete(false)
        advanceUntilIdle()
        assertTrue(vm.isActive.value)
    }
}
