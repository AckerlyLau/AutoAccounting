package net.ankio.auto.service

import android.content.Intent
import android.os.Looper
import android.provider.Settings
import com.google.android.accessibility.selecttospeak.SelectToSpeakService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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

    @Test fun screenOffSuspendsSensorsAndWakeRespectsChanges() {
        PrefManager.ocrBackTapTrigger = true
        val controller = Robolectric.buildService(CoreService::class.java).create()
        val children = getField<List<Any>>(controller.get(), "services")
        val service = children.filterIsInstance<BackTapOcrTriggerService>().single()
        fun detector() = getField<TapBackDetector?>(service, "detector")
        fun screen(action: String) {
            app.sendBroadcast(Intent(action))
            shadowOf(Looper.getMainLooper()).idle()
        }
        try {
            val old = requireNotNull(detector())
            screen(Intent.ACTION_SCREEN_OFF)
            assertNull(detector())
            service.refreshTrigger()
            assertNull(detector())
            assertFalse(old.isStarted())
            screen(Intent.ACTION_SCREEN_ON)
            assertNotSame(old, requireNotNull(detector()))
            screen(Intent.ACTION_SCREEN_OFF)
            PrefManager.ocrBackTapTrigger = false
            screen(Intent.ACTION_SCREEN_ON)
            assertNull(detector())
        } finally {
            controller.destroy()
        }
    }

    @Test fun disabledAiCannotSwitchOcrToVision() {
        PrefManager.aiVisionRecognition = true
        PrefManager.aiBillRecognition = true
        PrefManager.featureAiAvailable = false
        assertFalse(OcrService.visionEnabled(true))
        assertFalse(OcrService.visionEnabled(false))
        PrefManager.featureAiAvailable = true
        PrefManager.aiBillRecognition = false
        assertTrue(OcrService.visionEnabled(true))
        assertFalse(OcrService.visionEnabled(false))
        PrefManager.aiBillRecognition = true
        assertTrue(OcrService.visionEnabled(false))
    }

    @Test fun permissionFailureDoesNotLatchCaptureAndHiddenSuccessStillCompletes() {
        val controller = Robolectric.buildService(CoreService::class.java).create()
        try {
            val children = getField<List<Any>>(controller.get(), "services")
            val ocr = children.filterIsInstance<OcrService>().single()
            repeat(2) {
                val request = Intent().putExtra("intentType", IntentType.OCR.name).putExtra("manual", true)
                ocr.onStartCommand(request, 0, 1)
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(getField<Boolean>(ocr, "ocrDoing"))
                assertNull(shadowOf(app).nextStartedActivity)
            }
            val views = net.ankio.auto.service.ocr.OcrViews()
            var count = 0
            for (allowed in listOf(false, true)) {
                ShadowSettings.setCanDrawOverlays(allowed)
                PrefManager.ocrShowAnimation = !allowed
                views.showSuccess(app, "success") { count++ }
                assertNull(getField<Any?>(views, "host"))
            }
            assertEquals(2, count)
            views.destroy()
        } finally {
            controller.destroy()
        }
    }

    @Test fun resultAnimationIsReplacedOnReentryAndDestroyDetachesWindow() {
        ShadowSettings.setCanDrawOverlays(true)
        PrefManager.ocrShowAnimation = true
        val views = net.ankio.auto.service.ocr.OcrViews()
        views.showError(app, "first")
        views.dismiss()
        views.show(app, "next")
        assertFalse(getField<Boolean>(views, "dismissing"))
        assertNull(getField<Any?>(views, "timeoutJob"))
        assertNotNull(getField<Any?>(views, "host"))
        views.destroy()
        assertNull(getField<Any?>(views, "host"))
        assertTrue(overlays().isEmpty())
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun topPackageTimeoutAndServiceCancellationBothUnlockOcr() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val controller = Robolectric.buildService(CoreService::class.java).create()
        val access = Robolectric.buildService(SelectToSpeakService::class.java).create()
        val children = getField<List<Any>>(controller.get(), "services")
        val ocr = children.filterIsInstance<OcrService>().single()
        var destroyed = false
        try {
            org.robolectric.util.ReflectionHelpers.setStaticField(
                SelectToSpeakService::class.java, "instance", access.get()
            )
            Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                "${app.packageName}/${SelectToSpeakService::class.java.name}")
            val request = Intent().putExtra("intentType", IntentType.OCR.name)
            PrefManager.aiBillRecognition = false
            ocr.onStartCommand(request, 0, 0)
            runCurrent()
            assertFalse(getField<Boolean>(ocr, "ocrDoing"))
            PrefManager.aiBillRecognition = true
            ocr.onStartCommand(request, 0, 1)
            advanceTimeBy(1000)
            assertTrue(getField<Boolean>(ocr, "ocrDoing"))
            advanceTimeBy(10_000)
            assertFalse(getField<Boolean>(ocr, "ocrDoing"))
            ocr.onStartCommand(request, 0, 2)
            advanceTimeBy(1000)
            assertTrue(getField<Boolean>(ocr, "ocrDoing"))
            controller.destroy()
            destroyed = true
            runCurrent()
            assertFalse(getField<Boolean>(ocr, "ocrDoing"))
        } finally {
            if (!destroyed) controller.destroy()
            access.destroy()
            Dispatchers.resetMain()
        }
    }
}
