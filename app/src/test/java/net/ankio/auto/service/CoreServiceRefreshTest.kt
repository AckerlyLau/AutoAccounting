package net.ankio.auto.service

import android.content.Intent
import android.os.Looper
import android.view.WindowManager
import android.view.inspector.WindowInspector
import kotlin.concurrent.thread
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.utils.PrefManager
import net.ankio.ocr.OcrProcessor
import net.ankio.tap.TapBackDetector
import org.ezbook.server.intent.IntentType
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSettings
import org.robolectric.util.ReflectionHelpers.getField

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class, shadows = [
    CoreServiceRefreshTest.NoNativeOcr::class, CoreServiceRefreshTest.Sensors::class,
])
class CoreServiceRefreshTest : AppServerTestBase() {
    // 只隔离主机 JVM 无法加载的 ARM 模型与传感器，实际创建服务、浮窗并投递 Intent。
    @Implements(value = OcrProcessor::class, isInAndroidSdk = false)
    class NoNativeOcr {
        @Implementation fun loadEngine() = Unit
    }

    @Implements(value = TapBackDetector::class, isInAndroidSdk = false)
    class Sensors {
        var starts = 0
        var stops = 0
        @Implementation fun start() { starts++ }
        @Implementation fun stop() { stops++ }
        @Implementation fun isStarted() = starts > stops
    }

    private fun overlays() = WindowInspector.getGlobalWindowViews().filter {
        (it.layoutParams as? WindowManager.LayoutParams)?.type == WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    }

    @Test fun refreshFromWorkerAndCommandReplacesOnlyTheKeepAliveWindow() {
        ShadowSettings.setCanDrawOverlays(true)
        PrefManager.keepAliveOverlay = true
        val controller = Robolectric.buildService(CoreService::class.java).create()
        try {
            val first = overlays().single()
            assertEquals(1, first.layoutParams.width)
            CoreService.refreshChildServices(app)
            assertSame(first, overlays().single())
            PrefManager.keepAliveOverlay = false
            thread { CoreService.refreshChildServices(app) }.join()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(overlays().isEmpty())
            PrefManager.keepAliveOverlay = true
            controller.get().onStartCommand(Intent(CoreService.ACTION_REFRESH_SETTINGS), 0, 2)
            assertNotSame(first, overlays().single())
            assertNull(shadowOf(app).nextStartedService)
            assertNull(shadowOf(app).nextStoppedService)
        } finally {
            controller.destroy()
        }
        CoreService.refreshChildServices(app)
        assertTrue(overlays().isEmpty())
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun fastOffBeforeFirstLayoutDoesNotLeaveAnExtraWindow() {
        ShadowSettings.setCanDrawOverlays(true)
        val controller = Robolectric.buildService(CoreService::class.java).create()
        try {
            repeat(12) {
                PrefManager.keepAliveOverlay = true
                CoreService.refreshChildServices(app)
                assertEquals(1, overlays().size)
                PrefManager.keepAliveOverlay = false
                CoreService.refreshChildServices(app)
                assertTrue(overlays().isEmpty())
            }
        } finally {
            controller.destroy()
        }
    }

    @Test fun backTapIsOptInAndStaleCallbacksCannotStartOcr() {
        assertFalse(PrefManager.ocrBackTapTrigger)
        val controller = Robolectric.buildService(CoreService::class.java).create()
        val children = getField<List<Any>>(controller.get(), "services")
        val service = children.filterIsInstance<BackTapOcrTriggerService>().single()
        fun detector() = getField<TapBackDetector?>(service, "detector")
        try {
            assertNull(detector())
            PrefManager.ocrBackTapTrigger = true
            CoreService.refreshChildServices(app)
            val active = requireNotNull(detector())
            val sensors = Shadow.extract<Sensors>(active)
            CoreService.refreshChildServices(app)
            assertSame(active, detector())
            assertEquals(1, sensors.starts)
            val trigger = getField<() -> Unit>(active, "onDoubleBackTap")
            trigger()
            val intent = requireNotNull(shadowOf(app).nextStartedService)
            assertEquals(IntentType.OCR.name, intent.getStringExtra("intentType"))
            assertFalse(intent.getBooleanExtra("manual", true))
            controller.get().onStartCommand(intent, 0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(shadowOf(app).nextStartedActivity)
            assertTrue(overlays().isEmpty())
            PrefManager.ocrBackTapTrigger = false
            repeat(2) { CoreService.refreshChildServices(app) }
            assertEquals(1, sensors.stops)
            assertNull(detector())
            trigger()
            assertNull(shadowOf(app).nextStartedService)
        } finally {
            controller.destroy()
        }
    }
}
