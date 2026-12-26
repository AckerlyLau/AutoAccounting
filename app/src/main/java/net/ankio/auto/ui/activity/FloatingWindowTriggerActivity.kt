package net.ankio.auto.ui.activity

import android.content.Intent
import net.ankio.auto.BuildConfig
import net.ankio.auto.service.OcrService
import org.ezbook.server.intent.IntentType
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import net.ankio.auto.R
import androidx.activity.ComponentActivity

class FloatingWindowTriggerActivity : ComponentActivity() {

    companion object {
        const val ACTION_OCR = "${BuildConfig.APPLICATION_ID}.action.OCR_SHORTCUT"
        private const val WINDOW_SIZE = 1
        private const val INTENT_TYPE_KEY = "intentType"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setTheme(R.style.TransparentActivityTheme)
        createOnePxWindow()
        handleIntent(intent)
    }

    private fun createOnePxWindow() {
        window.apply {
            setGravity(Gravity.START or Gravity.TOP)
            attributes = attributes.apply {
                x = 0
                y = 0
                width = WINDOW_SIZE
                height = WINDOW_SIZE
                flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        try {
            if (intent.action == ACTION_OCR && runCatching { intent.getStringExtra(INTENT_TYPE_KEY) }.getOrNull() == IntentType.OCR.name &&
                intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) {
                OcrService.request(this, manual = true)
            }
        } finally {
            exitActivity()
        }
    }

    private fun exitActivity() {
        finish()
        overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        window.setWindowAnimations(0)
    }
}
