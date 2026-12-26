package net.ankio.auto.service

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.VibrationEffect
import android.os.VibratorManager
import android.util.Base64
import androidx.annotation.MainThread
import androidx.core.graphics.scale
import androidx.lifecycle.lifecycleScope
import com.google.android.accessibility.selecttospeak.SelectToSpeakService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import net.ankio.auto.App
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.http.api.JsAPI
import net.ankio.auto.service.OcrService.Companion.OCR_MAX_SHORT_EDGE
import net.ankio.auto.service.api.ICoreService
import net.ankio.auto.service.api.IService
import net.ankio.auto.service.ocr.OcrTools
import net.ankio.auto.service.ocr.OcrViews
import net.ankio.auto.service.ocr.PageSignatureManager
import net.ankio.auto.service.overlay.SaveProgressView
import net.ankio.auto.storage.Logger
import net.ankio.auto.ui.dialog.RememberPageDialog
import net.ankio.auto.ui.utils.DisplayUtils
import net.ankio.auto.utils.PrefManager
import net.ankio.ocr.OcrProcessor
import org.ezbook.server.constant.DataType
import org.ezbook.server.constant.LogLevel
import org.ezbook.server.intent.IntentType
import org.ezbook.server.models.BillResultModel
import org.ezbook.server.models.ResultModel
import org.ezbook.server.tools.runCatchingExceptCancel
import java.io.File

/**
 * OCR 服务：截取屏幕并完成 OCR / AI 分析。
 *
 * **双击背部触发**由独立子服务 [BackTapOcrTriggerService] 负责，通过 OCR Intent 与本服务协作。
 */
class OcrService : ICoreService() {

    // OCR处理器
    private lateinit var captureContext: Context
    private val processor = lazy {
        OcrProcessor().debug { PrefManager.debugMode }
            .log { string, type -> Logger.log(LogLevel.fromAndroidLevel(type), string) }
    }
    private val ocrProcessor by processor
    private var saveProgressView: SaveProgressView? = null

    private val ocrView = OcrViews()

    /**
     * 服务创建时的初始化
     * 检查必要权限并初始化相关组件
     */
    override fun onCreate(coreService: CoreService) {
        super.onCreate(coreService)

        captureContext = coreService
        coreService.lifecycleScope.launch {
            runCatchingExceptCancel { ocrProcessor.attach(coreService) }
                .onFailure { Logger.w("OCR model unavailable") }
        }
        Logger.i("OCR service initialized")

        refreshKeepAliveOverlay()
    }

    @MainThread
    fun refreshKeepAliveOverlay() {
        if (!PrefManager.keepAliveOverlay) {
            saveProgressView?.destroy()
            saveProgressView = null
        } else if (saveProgressView == null) {
            saveProgressView = SaveProgressView().also { it.show(this, timeoutMs = 0L) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) {

        if (intent?.getStringExtra("intentType") == IntentType.OCR.name) {
            coreService.lifecycleScope.launch {
                val manual = intent.getBooleanExtra("manual", false)
                triggerOcr(manual, intent.getLongExtra(RESERVATION, 0L))
            }
        }

    }

    /**
     * 服务销毁时的清理工作
     */
    override fun onDestroy() {
        saveProgressView?.destroy()
        saveProgressView = null
        ocrView.destroy()
        if (processor.isInitialized()) ocrProcessor.close()
    }

    /* -------------------------------- 业务逻辑 ------------------------------- */

    private var ocrDoing = false

    /**
     * 触发振动反馈
     * 在OCR识别开始时提供触觉反馈
     */
    private fun triggerVibration() {
        try {
            val vibrator = captureContext.getSystemService(VibratorManager::class.java)?.defaultVibrator
                ?: return
            if (!vibrator.hasVibrator()) {
                Logger.w("Device does not support vibration")
                return
            }

            val vibrationEffect =
                VibrationEffect.createOneShot(300, VibrationEffect.DEFAULT_AMPLITUDE)
            vibrator.vibrate(vibrationEffect)
        } catch (e: Exception) {
            Logger.e("Vibration failed", e)
        }
    }

    /**
     * 触发OCR识别
     * 支持多种触发方式：双击背部、Intent、磁贴等
     * 所有异常和状态通过顶部横幅展示。
     */
    @MainThread
    private suspend fun triggerOcr(manual: Boolean, reservation: Long = 0L) {
        if ((!manual && !PrefManager.aiBillRecognition) || ocrDoing || !captureLock.tryLock()) {
            SelectToSpeakService.releaseFailed(reservation)
            return
        }
        var recognized = false
        ocrDoing = true
        try {
            val ctx = captureContext
            if (ctx.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true) return
            if (PrefManager.landscapeDnd && DisplayUtils.isWindowLandscape(ctx)) return
            if (!(if (manual) OcrTools.requestPermission() else OcrTools.hasPermission())) return
            if (manual) OcrTools.collapseStatusBar()
            val pkg = OcrTools.getTopApp()
            if (pkg == null) {
                if (manual) ocrView.showError(ctx, ctx.getString(R.string.ocr_error_no_foreground_app))
                return
            }
            if (!manual && pkg !in PrefManager.appWhiteList) return
            triggerVibration()
            previousBanner?.get()?.destroy()
            previousBanner = java.lang.ref.WeakReference(ocrView)
            recognized = executeOcrFlow(pkg, manual)
        } catch (e: CancellationException) {
            ocrView.destroy()
            throw e
        } catch (_: Exception) {
            Logger.w("OCR failed")
            ocrView.destroy()
        } finally {
            if (!recognized) SelectToSpeakService.releaseFailed(reservation)
            ocrDoing = false
            captureLock.unlock()
        }
    }

    // 保持在同一协程里，取包名、截图或识别被取消都经过同一个 finally。
    private suspend fun executeOcrFlow(packageName: String, manual: Boolean): Boolean {
        val ctx = captureContext
        try {
            val fingerprint = SelectToSpeakService.instance?.collectStructureFingerprint()
                ?.takeIf { it.isNotBlank() } ?: SelectToSpeakService.structFp.orEmpty()
            val activity = SelectToSpeakService.topActivity.orEmpty()
            val useVision = visionEnabled(manual)
            val data = withContext(Dispatchers.IO) { performOcrCapture(useVision) } ?: return false
            if (!useVision && (!AnalysisUtils.inWhitelist(data) || AnalysisUtils.inBlackList(data))) {
                ocrView.showError(ctx, ctx.getString(R.string.ocr_error_keyword_filtered))
                return false
            }
            ocrView.updateStatus(ctx.getString(R.string.ocr_status_ai_analyzing))
            val result = withContext(Dispatchers.IO) { send2JsEngine(data, packageName, manual) }
            val bill = result.data?.billInfoModel
            if (bill != null) {
                ocrView.showSuccess(ctx, String.format("¥%.2f", bill.money)) {
                    if (manual && PrefManager.ocrAccessibilityAutoTrigger &&
                        !PageSignatureManager.matches(packageName, activity, fingerprint)) {
                        val host = if (ctx is CoreService) ctx
                        else net.ankio.auto.service.overlay.InProcessBillOverlayHost.hostContext
                        RememberPageDialog.show(host, packageName, activity, fingerprint)
                    }
                }
            } else {
                ocrView.showError(ctx, ctx.getString(R.string.ocr_error_ocr_failed))
            }
            return bill != null
        } finally {
            if (!PrefManager.ocrAccessibilityKeepAlive) {
                runCatching { SelectToSpeakService.instance?.disableSelf() }
            }
        }
    }

    private suspend fun performOcrCapture(useVision: Boolean): String? {
        val ctx = captureContext
        val file = File.createTempFile("ocr-", ".png", ctx.externalCacheDir ?: ctx.cacheDir)
        var current: Bitmap? = null
        fun own(bitmap: Bitmap): Bitmap {
            if (current !== bitmap) current?.recycle()
            current = bitmap
            return bitmap
        }
        var error = R.string.ocr_error_capture_failed
        try {
            return runCatchingExceptCancel {
                check(OcrTools.takeScreenshot(file))
                withContext(Dispatchers.Main) {
                    ocrView.show(ctx, ctx.getString(R.string.ocr_status_processing_screenshot))
                }
                val decoded = own(checkNotNull(BitmapFactory.decodeFile(file.absolutePath)))
                val cropped = own(cropScreenshotTop(decoded))
                val scaledBitmap = own(scaleDownForOcr(cropped))
                if (useVision) return@runCatchingExceptCancel "data:image/jpeg;base64,${bitmapToBase64(scaledBitmap)}"
                error = R.string.ocr_error_ocr_failed
                withContext(Dispatchers.Main) { ocrView.show(ctx, ctx.getString(R.string.ocr_status_recognizing)) }
                ocrProcessor.attach(ctx)
                val text = ocrProcessor.startProcess(scaledBitmap)
                error = R.string.ocr_error_empty_result
                check(text.isNotBlank())
                text
            }.onFailure {
                withContext(Dispatchers.Main) { ocrView.showError(ctx, ctx.getString(error)) }
            }.getOrNull()
        } finally {
            current?.recycle()
            file.delete()
        }
    }

    private fun scaleDownForOcr(source: Bitmap): Bitmap {
        val shortSide = minOf(source.width, source.height)
        if (shortSide <= OCR_MAX_SHORT_EDGE) return source

        val scale = OCR_MAX_SHORT_EDGE.toFloat() / shortSide
        val newW = (source.width * scale).toInt()
        val newH = (source.height * scale).toInt()
        return source.scale(newW, newH)
    }

    /**
     * 将 Bitmap 压缩为 JPEG 并编码为 Base64
     * @param bitmap 位图（不回收，调用方负责）
     * @return Base64 字符串
     */
    private fun bitmapToBase64(bitmap: Bitmap): String {
        val stream = java.io.ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.JPEG, 60, stream))
        return Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
    }

    /**
     * 裁剪截图顶部区域，移除系统导航栏与状态栏。
     * @param source 原始截图
     * @return 去掉顶部导航栏后的位图
     */
    private fun cropScreenshotTop(source: Bitmap): Bitmap {
        val cropHeight = DisplayUtils.getStatusBarHeight(captureContext)
        if (cropHeight <= 0) return source
        if (source.height <= cropHeight) return source
        return Bitmap.createBitmap(source, 0, cropHeight, source.width, source.height - cropHeight)
    }
    /**
     * 将识别结果交给 JS 引擎做规则/AI 识别。
     * 开启视觉识别时传 image，body 为 data:image/xxx;base64,xxx，核心据此识别为图片。
     */
    private suspend fun send2JsEngine(
        text: String,
        app: String,
        manual: Boolean = false
    ): ResultModel<BillResultModel> {
        val result = JsAPI.analysis(
            DataType.OCR,
            text,
            app,
            fromAppData = false,
            manual = manual,
        )

        if (result.data != null) {
            Logger.i("Bill recognized: id=${result.data?.billInfoModel?.id}")
        } else {
            Logger.w("Analysis failed: code=${result.code}")
        }
        return result
    }

    companion object : IService {
        private val captureLock = Mutex()
        private var previousBanner: java.lang.ref.WeakReference<OcrViews>? = null
        private const val RESERVATION = "ocr_reservation"

        internal fun visionEnabled(manual: Boolean) = PrefManager.featureAiAvailable &&
            PrefManager.aiVisionRecognition && (manual || PrefManager.aiBillRecognition)

        /** 使用固定参数，避免把导出 Activity 的任意 extras 或 action 转给服务。 */
        fun request(context: Context, manual: Boolean, reservation: Long = 0L) {
            if (!manual && !PrefManager.aiBillRecognition) {
                SelectToSpeakService.releaseFailed(reservation)
                return
            }
            if (!PrefManager.noForegroundService) {
                val intent = Intent(context, CoreService::class.java)
                    .putExtra("intentType", IntentType.OCR.name).putExtra("manual", manual)
                    .putExtra(RESERVATION, reservation)
                if (runCatching { context.startForegroundService(intent) }.getOrNull() != null) return
                if (manual) net.ankio.auto.ui.utils.ToastUtils.warn(R.string.fgs_start_failed)
            }
            val app = context.applicationContext
            App.launch {
                val single = OcrService()
                single.captureContext = app
                try {
                    single.triggerOcr(manual, reservation)
                } finally {
                    // 结果横幅自带退场计时。单次识别不注册保活窗口或传感器。
                    if (single.processor.isInitialized()) single.ocrProcessor.close()
                }
            }
        }



        /**
         * 检查是否有使用情况访问权限
         */
        override fun hasPermission(): Boolean {
            return OcrTools.hasPermission()
        }

        /**
         * 启动权限设置页面
         */
        override fun startPermissionActivity(context: Context) {

        }

        /**
         * OCR 识别时图片短边最大值（px）。
         * 720px 对文字识别足够清晰，像素量比 1440p 减少约 75%，OCR 速度显著提升。
         */
        private const val OCR_MAX_SHORT_EDGE = 720

    }
}



