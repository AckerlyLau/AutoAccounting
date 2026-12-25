package net.ankio.auto.ui.activity

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import net.ankio.auto.R
import net.ankio.auto.service.CoreService
import net.ankio.auto.service.overlay.InProcessBillOverlayHost
import net.ankio.auto.storage.Logger
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.intent.BillInfoIntent
import androidx.activity.ComponentActivity

class FloatingWindowTriggerActivity : ComponentActivity() {

    companion object {
        private const val WINDOW_SIZE = 1
        private const val INTENT_TYPE_KEY = "intentType"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setTheme(R.style.TransparentActivityTheme)
        createOnePxWindow()
    }

    private fun createOnePxWindow() {
        window.apply {
            setGravity(Gravity.START or Gravity.TOP)
            attributes = attributes.apply {
                x = 0
                y = 0
                width = WINDOW_SIZE
                height = WINDOW_SIZE
                type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            }
        }
    }

    override fun onStart() {
        super.onStart()
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        val type = intent.getStringExtra(INTENT_TYPE_KEY)
        Logger.i("处理Intent: 类型=$type")

        // 无前台服务模式下，账单类 Intent 直接走同进程浮窗宿主，避免意外拉起前台服务
        if (PrefManager.noForegroundService) {
            val billIntent = BillInfoIntent.parse(intent)
            if (billIntent != null) {
                Logger.i("无前台服务模式：交由同进程宿主处理账单 Intent")
                try {
                    InProcessBillOverlayHost.handleBillIntent(billIntent)
                } catch (e: Exception) {
                    Logger.e("同进程处理账单失败: ${e.message}", e)
                } finally {
                    exitActivity()
                }
                return
            }
        }

        Logger.i("服务就绪，启动CoreService")
        try {
            CoreService.start(this, intent)
            Logger.i("成功启动CoreService")
        } catch (e: Exception) {
            Logger.e("启动服务失败: ${e.message}", e)
        } finally {
            exitActivity()
        }
    }

    private fun exitActivity() {
        finish()
        overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        window.setWindowAnimations(0)
    }
}
