/*
 * Copyright (C) 2026 AutoAccounting Custom Contributors
 * Licensed under the Apache License, Version 3.0 (the "License");
 */

package net.ankio.auto.service

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import net.ankio.auto.BuildConfig
import net.ankio.auto.autoApp
import net.ankio.auto.constant.WorkMode
import net.ankio.auto.http.LocalNetwork
import net.ankio.auto.storage.Logger
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.Server
import org.ezbook.server.engine.JsNativeLoader

/**
 * 进程级本地 HTTP 服务管理器（端口 52045）。
 *
 * 将本地 Netty Server 与 [CoreService] 生命周期解耦：
 * - 普通前台服务模式：[BackgroundHttpService] 委托本管理器启动，[CoreService] 重启时无需反复重建端口。
 * - 无前台服务模式：[net.ankio.auto.App]、[NotificationService]、[SmsReceiver] 等入口按需确保服务已就绪。
 */
object LocalServerManager {

    private val lock = Any()

    @Volatile
    private var httpService: Server? = null

    @Volatile
    private var started = false

    @Volatile
    private var starting = false

    @Volatile
    private var readyDeferred: CompletableDeferred<Boolean> = CompletableDeferred()

    /** 本地服务是否已启动（或正在后台初始化中） */
    fun isRunning(): Boolean = started

    /** 是否正在启动或已运行 */
    fun isActiveOrStarting(): Boolean = started || starting

    /**
     * 确保本地 52045 服务在后台线程启动（幂等）。
     */
    fun ensureStarted(context: Context = autoApp) {
        if (!WorkMode.isOcrOrLSPatch()) {
            Logger.d("LocalServerManager: skipped for workMode=${PrefManager.workMode}")
            return
        }

        val deferredToComplete: CompletableDeferred<Boolean>
        synchronized(lock) {
            if (started || starting) return
            starting = true
            if (readyDeferred.isCompleted) {
                readyDeferred = CompletableDeferred()
            }
            deferredToComplete = readyDeferred
        }

        val appCtx = context.applicationContext
        BackgroundHttpService.launcher {
            startOnWorker(appCtx, deferredToComplete)
        }
    }

    private fun startOnWorker(context: Context, deferred: CompletableDeferred<Boolean>) {
        try {
            if (Server.isPortOccupied()) {
                Logger.d("LocalServerManager: port ${Server.PORT} already occupied, marking ready")
                synchronized(lock) {
                    started = true
                    starting = false
                }
                deferred.complete(true)
                return
            }

            Logger.d("LocalServerManager: starting local server in app process")
            val apkPath = context.packageManager
                .getApplicationInfo(BuildConfig.APPLICATION_ID, 0)
                .sourceDir

            Server.packageName = BuildConfig.APPLICATION_ID
            Server.versionName = BuildConfig.VERSION_NAME
            Server.versionCode = BuildConfig.VERSION_CODE
            Server.debugPackage = BuildConfig.DEBUG

            JsNativeLoader.load(apkPath) { msg, tr ->
                if (tr == null) Logger.d(msg) else Logger.e(msg, tr)
            }

            val server = Server(autoApp)
            server.startServer()

            val shouldStopImmediately: Boolean
            synchronized(lock) {
                if (!starting) {
                    shouldStopImmediately = true
                } else {
                    httpService = server
                    started = true
                    starting = false
                    shouldStopImmediately = false
                }
            }

            if (shouldStopImmediately) {
                runCatching { server.stopServer() }
                deferred.complete(false)
            } else {
                Logger.i("LocalServerManager: local server started on port ${Server.PORT}")
                deferred.complete(true)
            }
        } catch (e: Throwable) {
            Logger.e("LocalServerManager: start failed: ${e.message}", e)
            synchronized(lock) {
                starting = false
                started = false
            }
            deferred.complete(false)
        }
    }

    /**
     * 等待本地服务就绪；若处于 Xposed 模式或测试覆盖了 [LocalNetwork.baseUrl] 则直接返回 true。
     */
    suspend fun awaitReady(context: Context = autoApp, timeoutMs: Long = 10_000L): Boolean {
        if (!WorkMode.isOcrOrLSPatch()) return true
        if (LocalNetwork.baseUrl != "http://127.0.0.1:${Server.PORT}") return true
        if (started) return true

        ensureStarted(context)
        val deferred = synchronized(lock) { readyDeferred }
        return withTimeoutOrNull(timeoutMs) { deferred.await() } == true
    }

    /**
     * 停止本地服务（例如切换至 Xposed 模式时调用）。
     */
    fun stop() {
        val serverToStop: Server?
        synchronized(lock) {
            serverToStop = httpService
            httpService = null
            started = false
            starting = false
            if (!readyDeferred.isCompleted) {
                readyDeferred.complete(false)
            }
            readyDeferred = CompletableDeferred()
        }
        if (serverToStop != null) {
            runCatching { serverToStop.stopServer() }
                .onFailure { Logger.e("LocalServerManager: stop failed: ${it.message}", it) }
            Logger.i("LocalServerManager: local server stopped")
        }
    }
}
