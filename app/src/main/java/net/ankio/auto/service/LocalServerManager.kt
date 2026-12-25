/*
 * Copyright (C) 2026 AutoAccounting Custom Contributors
 * Licensed under the Apache License, Version 3.0 (the "License");
 */

package net.ankio.auto.service

import android.app.Application
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import net.ankio.auto.BuildConfig
import net.ankio.auto.autoApp
import net.ankio.auto.http.LocalNetwork
import net.ankio.auto.storage.Logger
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

    /** 本进程是否已经成功绑定端口 */
    fun isRunning(): Boolean = started

    /** 是否正在启动或已运行 */
    fun isActiveOrStarting(): Boolean = started || starting

    /**
     * 确保本地 52045 服务在后台线程启动（幂等）。
     */
    fun ensureStarted(context: Context = autoApp) {
        val deferredToComplete: CompletableDeferred<Boolean>
        synchronized(lock) {
            if (started || starting) return
            starting = true
            if (readyDeferred.isCompleted) {
                readyDeferred = CompletableDeferred()
            }
            deferredToComplete = readyDeferred
        }

        val appCtx = context.applicationContext as Application
        BackgroundHttpService.launcher {
            startOnWorker(appCtx, deferredToComplete)
        }
    }

    private fun startOnWorker(context: Application, deferred: CompletableDeferred<Boolean>) {
        try {
            // 以本进程实际绑定成功为准，端口已被占用时不可向其他进程发送令牌或账单。
            // 启动期间只写 Logcat，避免应用日志通过尚未就绪的 HTTP 服务写入数据库。
            Log.d("LocalServerManager", "Starting local server in app process")
            val apkPath = context.applicationInfo.sourceDir

            Server.packageName = BuildConfig.APPLICATION_ID
            Server.versionName = BuildConfig.VERSION_NAME
            Server.versionCode = BuildConfig.VERSION_CODE
            Server.debugPackage = BuildConfig.DEBUG

            JsNativeLoader.load(apkPath) { msg, tr ->
                if (tr == null) Log.d("LocalServerManager", msg) else Log.e("LocalServerManager", msg, tr)
            }

            val server = Server(context)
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
            Log.e("LocalServerManager", "Start failed", e)
            synchronized(lock) {
                starting = false
                started = false
            }
            deferred.complete(false)
        }
    }

    /**
     * 等待本地服务就绪；若测试覆盖了 [LocalNetwork.baseUrl] 则直接返回 true。
     */
    suspend fun awaitReady(context: Context = autoApp, timeoutMs: Long = 10_000L): Boolean {
        if (LocalNetwork.baseUrl != "http://127.0.0.1:${Server.PORT}") return true
        if (started) return true

        ensureStarted(context)
        val deferred = synchronized(lock) { readyDeferred }
        return withTimeoutOrNull(timeoutMs) { deferred.await() } == true
    }

    /**
     * 停止本地服务。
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
