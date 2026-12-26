/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 */

package net.ankio.auto.service

import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.os.PowerManager
import androidx.annotation.MainThread
import net.ankio.auto.service.api.ICoreService
import net.ankio.auto.storage.Logger
import net.ankio.auto.utils.PrefManager
import net.ankio.tap.TapBackDetector
import net.ankio.tap.TapLogger
import org.ezbook.server.constant.LogLevel
import org.ezbook.server.intent.IntentType

/**
 * 双击背部触发屏幕识别（OCR）的独立子服务。
 *
 * 与 [OcrService] 解耦：仅负责传感器与 TapTap Columbus/三星管线，通过向 [CoreService] 投递
 * [IntentType.OCR] 启动与通知栏手动识别相同的 [OcrService.onStartCommand] 路径。
 *
 */
class BackTapOcrTriggerService : ICoreService() {

    private var detector: TapBackDetector? = null

    private var interactive = false
    private var destroyed = false
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            interactive = intent.action == Intent.ACTION_SCREEN_ON
            refreshTrigger()
        }
    }

    override fun onCreate(coreService: CoreService) {
        super.onCreate(coreService)
        coreService.registerReceiver(screenReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(Intent.ACTION_SCREEN_ON)
        }, Context.RECEIVER_NOT_EXPORTED)
        interactive = coreService.getSystemService(PowerManager::class.java).isInteractive
        refreshTrigger()
    }

    @MainThread
    fun refreshTrigger() {
        if (destroyed || !interactive || !PrefManager.ocrBackTapTrigger) {
            stopDetector()
            return
        }
        if (detector != null) return
        ensureTapLoggerHook()
        // stop() 后传感器线程投递的旧回调仍可能在主线程队列中。
        lateinit var next: TapBackDetector
        next = TapBackDetector(coreService) {
            if (detector !== next || !PrefManager.ocrBackTapTrigger) return@TapBackDetector
            Logger.d("[TapBack→OCR] double tap, dispatching CoreService OCR intent")
            val intent = Intent(coreService, CoreService::class.java).apply {
                putExtra("intentType", IntentType.OCR.name)
                putExtra("manual", false)
            }
            runCatching { coreService.startService(intent) }
        }
        next.start()
        if (next.isStarted()) {
            detector = next
            Logger.d("BackTapOcrTrigger: sensor listener started")
        } else {
            Logger.e("BackTapOcrTrigger: unavailable (no accelerometer/gyroscope)")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) {
        // 仅依赖生命周期；OCR 由 Intent 分发给 [OcrService]
    }

    override fun onDestroy() {
        destroyed = true
        runCatching { coreService.unregisterReceiver(screenReceiver) }
        stopDetector()
    }

    private fun stopDetector() {
        val previous = detector
        detector = null
        previous?.stop()
    }

    /** 与 [net.ankio.auto.App] 一致：将 :tap 日志接入应用 Logger。 */
    private fun ensureTapLoggerHook() {
        if (TapLogger.hook != null) return
        TapLogger.hook = { level, msg, tr ->
            Logger.log(LogLevel.fromAndroidLevel(level), msg, tr)
        }
    }
}
