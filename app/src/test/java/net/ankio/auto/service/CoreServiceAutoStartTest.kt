package net.ankio.auto.service

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 开机/通知监听连接时后台拉起核心服务 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CoreServiceAutoStartTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test fun decision() {
        assertTrue(CoreService.shouldAutoStart(ocrOrLsp = true, running = false))
        assertFalse(CoreService.shouldAutoStart(ocrOrLsp = true, running = true))
        assertFalse(CoreService.shouldAutoStart(ocrOrLsp = false, running = false))
        assertFalse(CoreService.shouldAutoStart(ocrOrLsp = true, running = false, noForegroundService = true))
    }

    @Test fun startsCoreServiceInOcrMode() {
        assertTrue(CoreService.startFromBackground(app, "test", ocrOrLsp = true, noForegroundService = false))
        val started = shadowOf(app).nextStartedService
        assertEquals(CoreService::class.java.name, started.component?.className)
    }

    @Test fun skipsCoreServiceInNoForegroundMode() {
        val origLauncher = BackgroundHttpService.launcher
        try {
            BackgroundHttpService.launcher = { /* no-op in unit test */ }
            assertFalse(CoreService.startFromBackground(app, "test", ocrOrLsp = true, noForegroundService = true))
            assertNull(shadowOf(app).nextStartedService)
        } finally {
            BackgroundHttpService.launcher = origLauncher
            LocalServerManager.stop()
        }
    }

    @Test fun doesNothingInXposedMode() {
        assertFalse(CoreService.startFromBackground(app, "test", ocrOrLsp = false, noForegroundService = false))
        assertNull(shadowOf(app).nextStartedService)
    }
}
