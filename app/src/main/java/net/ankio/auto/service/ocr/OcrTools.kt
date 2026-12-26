package net.ankio.auto.service.ocr

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Bitmap
import android.provider.Settings
import android.view.Display
import com.google.android.accessibility.selecttospeak.SelectToSpeakService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.withTimeoutOrNull
import net.ankio.auto.R
import net.ankio.auto.utils.AppForegroundTracker
import net.ankio.auto.ui.utils.ToastUtils
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import net.ankio.auto.storage.Logger
import net.ankio.auto.utils.SystemUtils
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.resume

/**
 * OCR 助手：负责截图与前台应用检测
 */
object OcrTools {

    private val SERVICE_CLASS = SelectToSpeakService::class.java

    // ======================== 核心功能 ========================

    /**
     * 当前前台应用包名（供 OCR 规则引擎 app 参数）。
     * suspend 是真实的：转发给无障碍服务的 suspend 接口 [SelectToSpeakService.getTopPackage]。
     */
    suspend fun getTopApp(): String? {
        if (SelectToSpeakService.instance == null) {
            Logger.w("[OcrTopApp] SelectToSpeakService.instance is null (accessibility not connected)")
        }

        return SelectToSpeakService.instance?.getTopPackage()
    }

    /** 截取当前屏幕 */
    suspend fun takeScreenshot(outFile: File): Boolean = withTimeoutOrNull(10_000L) {
        val service = SelectToSpeakService.instance ?: return@withTimeoutOrNull false
        suspendCancellableCoroutine { cont ->
            val callback = object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    val buffer = result.hardwareBuffer
                    val ok = try {
                        if (!cont.isActive) return
                        val bitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                        try {
                            bitmap != null && saveBitmap(bitmap, outFile)
                        } finally {
                            bitmap?.recycle()
                        }
                    } catch (_: Exception) {
                        false
                    } finally {
                        buffer.close()
                    }
                    if (cont.isActive) cont.resume(ok) else outFile.delete()
                }

                override fun onFailure(errorCode: Int) {
                    if (cont.isActive) cont.resume(false)
                }
            }
            try {
                service.takeScreenshot(Display.DEFAULT_DISPLAY, Dispatchers.IO.asExecutor(), callback)
            } catch (_: RuntimeException) {
                if (cont.isActive) cont.resume(false)
            }
        }
    } ?: false

    private fun saveBitmap(bitmap: Bitmap, file: File): Boolean = try {
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    } catch (e: Exception) {
        false
    }

    // ======================== 权限管理 ========================

    fun hasPermission() = SystemUtils.isAccessibilityServiceEnabled(SERVICE_CLASS)

    suspend fun requestPermission(): Boolean {
        if (hasPermission()) return true
        withContext(Dispatchers.Main) {
            if (!AppForegroundTracker.isForeground() || runCatching { openSettings() }.isFailure) {
                ToastUtils.warn(R.string.ocr_error_accessibility_not_ready)
            }
        }
        return false
    }

    private fun openSettings() {
        SystemUtils.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }

    suspend fun collapseStatusBar() {
        SelectToSpeakService.instance?.performGlobalAction(
            AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE
        )
        delay(500)
    }
}
