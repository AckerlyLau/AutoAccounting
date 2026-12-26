package net.ankio.auto.ui.utils

import android.app.Application
import android.content.Context
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.view.inspector.WindowInspector
import android.widget.Toast
import androidx.compose.ui.platform.ComposeView
import androidx.test.core.app.ApplicationProvider
import net.ankio.auto.R
import net.ankio.auto.utils.PrefManager
import net.ankio.theme.ThemeSettings
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowToast
import java.time.Duration
import java.util.concurrent.FutureTask
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ToastUtilsTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val main get() = shadowOf(Looper.getMainLooper())

    @Before fun setUp() {
        val prefs = app.getSharedPreferences("toast_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        PrefManager.useForTest(prefs)
        ThemeSettings.init(app)
        ToastUtils.init(app)
    }

    @After fun reset() {
        PrefManager.useForTest(null)
        ShadowSettings.setCanDrawOverlays(false)
    }

    private fun onWorker(action: () -> Unit) {
        val task = FutureTask { action() }
        thread { task.run() }
        task.get()
    }

    private fun overlays() = WindowInspector.getGlobalWindowViews().filter {
        (it.layoutParams as? WindowManager.LayoutParams)?.type == WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    }

    @Test fun grantedOverlayPermissionStillUsesOnlyShortSystemToastsAndCancelsPrevious() {
        ShadowSettings.setCanDrawOverlays(true)
        assertTrue(Settings.canDrawOverlays(app))
        val before = overlays()
        var previous: Toast? = null
        val actions = listOf<(String) -> Unit>(ToastUtils::info, ToastUtils::warn, ToastUtils::error, ToastUtils::success)
        for (background in listOf(false, true)) {
            for ((index, action) in actions.withIndex()) {
                val message = "notice-$background-$index"
                if (background) onWorker { action(message) } else action(message)
                main.idle()
                val latest = ShadowToast.getLatestToast()
                assertEquals(message, ShadowToast.getTextOfLatestToast())
                assertEquals(Toast.LENGTH_SHORT, latest.duration)
                assertFalse(shadowOf(latest).isCancelled)
                previous?.let { assertTrue(shadowOf(it).isCancelled) }
                assertEquals(before, overlays())
                previous = latest
            }
        }
        ToastUtils.info(R.string.check_update)
        main.idle()
        assertEquals(app.getString(R.string.check_update), ShadowToast.getTextOfLatestToast())
        assertEquals(before, overlays())
    }

    @Test fun overlayUsesTheConfiguredPositionAndReplacesThePreviousNotice() {
        ShadowSettings.setCanDrawOverlays(true)
        ToastUtils.info("system")
        main.idle()
        val system = ShadowToast.getLatestToast()

        PrefManager.toastStyle = "overlay"
        val positions = listOf("top" to Gravity.TOP, "center" to Gravity.CENTER, "bottom" to Gravity.BOTTOM)
        val show = listOf<() -> Unit>(
            { onWorker { ToastUtils.success(R.string.bill_result_title) } },
            { ToastUtils.warn("warning") },
            { ToastUtils.error("error") },
        )
        for ((index, position) in positions.withIndex()) {
            val (value, gravity) = position
            PrefManager.toastPosition = value
            assertEquals(gravity, ToastUtils.position())
            val previous = overlays().singleOrNull()
            show[index]()
            main.idleFor(Duration.ofMillis(50))
            val overlay = overlays().single()
            assertTrue(overlay is ComposeView && overlay.isAttachedToWindow)
            assertNotSame(previous, overlay)
            assertEquals(gravity or Gravity.CENTER_HORIZONTAL, (overlay.layoutParams as WindowManager.LayoutParams).gravity)
            assertTrue(shadowOf(system).isCancelled)
            assertSame(system, ShadowToast.getLatestToast())
        }
        main.idleFor(Duration.ofSeconds(3))
        assertTrue(overlays().isEmpty())
        PrefManager.toastStyle = "system"
        ToastUtils.success("back to system")
        main.idle()
        assertEquals("back to system", ShadowToast.getTextOfLatestToast())
        assertTrue(overlays().isEmpty())
    }

    @Test fun overlayWithoutPermissionFallsBackToNativeToastWithoutOpeningSettings() {
        ShadowSettings.setCanDrawOverlays(false)
        PrefManager.toastStyle = "overlay"
        onWorker { ToastUtils.success(R.string.bill_result_title) }
        main.idle()
        assertEquals(app.getString(R.string.bill_result_title), ShadowToast.getTextOfLatestToast())
        assertEquals(Toast.LENGTH_SHORT, ShadowToast.getLatestToast().duration)
        assertTrue(overlays().isEmpty())
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals("overlay", PrefManager.toastStyle)

        ShadowSettings.setCanDrawOverlays(true)
        ToastUtils.info("permission granted")
        main.idleFor(Duration.ofMillis(50))
        assertTrue(overlays().single().isAttachedToWindow)
        main.idleFor(Duration.ofSeconds(3))
        assertTrue(overlays().isEmpty())
    }
}
