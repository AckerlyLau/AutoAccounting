package net.ankio.auto.service

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.res.AssetManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.activity.FloatingWindowTriggerActivity
import net.ankio.auto.ui.activity.MainActivity
import net.ankio.auto.utils.PrefManager
import net.ankio.tap.TapBackDetector
import net.ankio.tap.TapBuiltinModel
import net.ankio.tap.TapTfClassifier
import net.ankio.tap.samsung.SamsungBackTapDetectionService
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.ShadowService
import org.robolectric.util.ReflectionHelpers.getField

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class LifecycleGuardTest : AppServerTestBase() {
    @Implements(Service::class)
    class Denied : ShadowService() {
        companion object { var error: RuntimeException = SecurityException() }
        @Implementation override fun startForeground(id: Int, notification: Notification, type: Int) {
            throw error
        }
    }

    @Test @Config(shadows = [Denied::class])
    fun rejectedForegroundRequestsStopEvenForRefresh() {
        for (failure in listOf(SecurityException(), IllegalStateException())) {
            Denied.error = failure
            val controller = Robolectric.buildService(CoreService::class.java).create()
            try {
                val service = controller.get()
                assertTrue(shadowOf(service).isStoppedBySelf)
                val intent = Intent(CoreService.ACTION_REFRESH_SETTINGS)
                assertEquals(Service.START_NOT_STICKY, service.onStartCommand(intent, 0, 1))
                assertFalse(getField<Boolean>(service, "initialized"))
            } finally {
                controller.destroy()
            }
        }
    }

    @Implements(value = TapTfClassifier::class, isInAndroidSdk = false)
    class Interpreter {
        companion object { val events = mutableListOf<String>() }
        @Implementation fun __constructor__(assets: AssetManager, model: TapBuiltinModel) = Unit
        @Implementation fun getAvailable() = true
        @Implementation fun close() { events.add("close") }
    }

    @Implements(value = TapTfClassifier::class, isInAndroidSdk = false)
    class MissingModel {
        @Implementation fun __constructor__(assets: AssetManager, model: TapBuiltinModel) = Unit
        @Implementation fun getAvailable() = false
        @Implementation fun close() = Unit
    }

    @Test @Config(shadows = [MissingModel::class])
    fun noSensorRegistrationWhenInterpreterIsUnavailable() {
        val manager = shadowOf(app.getSystemService(SensorManager::class.java))
        manager.addSensor(ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER))
        val detector = TapBackDetector(app, TapBuiltinModel.SAMSUNG_REGI, sensorLooper = Looper.getMainLooper()) {}
        detector.start()
        assertFalse(detector.isStarted())
        assertTrue(manager.listeners.isEmpty())
        detector.stop()
    }

    @Test @Config(shadows = [Interpreter::class])
    fun samsungRegistersOnlyAccelerometerAndClosesAfterQueuedInput() {
        val manager = shadowOf(app.getSystemService(SensorManager::class.java))
        val acc = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER)
        val gyro = ShadowSensor.newInstance(Sensor.TYPE_GYROSCOPE)
        manager.addSensor(acc)
        manager.addSensor(gyro)
        val looper = Looper.getMainLooper()
        val detector = TapBackDetector(app, TapBuiltinModel.SAMSUNG_REGI, sensorLooper = looper) {}
        Interpreter.events.clear()
        detector.start()
        assertTrue(detector.isStarted())
        val listener = manager.listeners.single()
        assertTrue(manager.hasListener(listener, acc))
        assertFalse(manager.hasListener(listener, gyro))
        val runtime = getField<SamsungBackTapDetectionService>(detector, "tapRuntime")
        runtime.updateData(4, 1f, 1f, 1f, 1L, 1L, false)
        runtime.updateData(1, 0f, 0f, 0f, 2L, 1L, false)
        runtime.updateData(1, Float.NaN, 0f, 0f, 3L, 1L, false)
        assertEquals(0, getField<Int>(runtime, "mFlatIndex"))
        runtime.updateData(1, 0f, 0f, 9.8f, 4L, 1L, false)
        assertEquals(1, getField<Int>(runtime, "mFlatIndex"))
        Handler(looper).post { Interpreter.events.add("queued") }
        detector.stop()
        assertFalse(manager.hasListener(listener))
        shadowOf(looper).idle()
        assertEquals(listOf("queued", "close"), Interpreter.events)
        manager.setForceListenersToFail(true)
        detector.start()
        shadowOf(looper).idle()
        assertFalse(detector.isStarted())
        assertTrue(manager.listeners.isEmpty())
        assertEquals(2, Interpreter.events.count { it == "close" })
    }

    @Test fun externalTriggerIgnoresBillPayloadAndNoForegroundModeStaysInProcess() {
        val main = android.content.ComponentName(app, MainActivity::class.java)
        assertFalse(app.packageManager.getActivityInfo(main, 0).exported)
        PrefManager.noForegroundService = true
        val controller = Robolectric.buildActivity(FloatingWindowTriggerActivity::class.java,
            Intent().putExtra("intentType", "BILL").putExtra("bill", "ignored")).create()
        val next = Intent().putExtra("intentType", "OCR")
        controller.newIntent(next)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("OCR", controller.get().intent.getStringExtra("intentType"))
        assertNotEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, controller.get().window.attributes.type)
        assertNull(shadowOf(app).nextStartedService)
        assertNull(shadowOf(app).nextStartedActivity)
        controller.destroy()
    }

    @Test fun reviewTargetsTheExistingTaskAndDoesNotReplayInHistory() {
        PrefManager.yimuReviewMode = "suggest"
        val manager = app.getSystemService(NotificationManager::class.java)
        YiMuReviewNotification.show(app)
        val intent = shadowOf(shadowOf(manager).getNotification(7203).contentIntent).savedIntent
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        assertEquals(flags, intent.flags and flags)
        val home = Robolectric.buildActivity(net.ankio.auto.ui.activity.HomeActivity::class.java)
        val history = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        home.newIntent(history)
        assertEquals(YiMuReviewNotification.ACTION, home.get().intent.action)
        home.newIntent(intent)
        assertNull(home.get().intent.action)
    }
}
