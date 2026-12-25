package net.ankio.auto.ui.utils

import android.app.Application
import android.os.Looper
import android.provider.Settings
import android.view.WindowManager
import android.view.inspector.WindowInspector
import android.widget.Toast
import androidx.test.core.app.ApplicationProvider
import net.ankio.auto.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.FutureTask
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ToastUtilsTest {
    private fun overlays() = WindowInspector.getGlobalWindowViews().filter {
        (it.layoutParams as? WindowManager.LayoutParams)?.type == WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    }

    @Test fun grantedOverlayPermissionStillUsesOnlyShortSystemToastsAndCancelsPrevious() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        ToastUtils.init(app)
        ShadowSettings.setCanDrawOverlays(true)
        assertTrue(Settings.canDrawOverlays(app))
        val before = overlays()
        var previous: Toast? = null
        val actions = listOf<(String) -> Unit>(ToastUtils::info, ToastUtils::warn, ToastUtils::error)
        for (background in listOf(false, true)) {
            for ((index, action) in actions.withIndex()) {
                val message = "notice-$background-$index"
                if (background) {
                    val task = FutureTask { action(message) }
                    thread { task.run() }
                    task.get()
                } else action(message)
                shadowOf(Looper.getMainLooper()).idle()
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
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(app.getString(R.string.check_update), ShadowToast.getTextOfLatestToast())
        assertEquals(before, overlays())
    }
}
