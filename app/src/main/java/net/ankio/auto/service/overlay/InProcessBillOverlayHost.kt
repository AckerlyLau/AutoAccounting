/*
 * Copyright (C) 2026 AutoAccounting Custom Contributors
 * Licensed under the Apache License, Version 3.0 (the "License");
 */

package net.ankio.auto.service.overlay

import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.autoApp
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.storage.Logger
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.intent.BillInfoIntent
import kotlin.coroutines.cancellation.CancellationException

/**
 * 标记非 Activity 的悬浮窗宿主生命周期所有者，
 * 供 [net.ankio.auto.ui.api.BaseSheetDialog] 识别并启用 TYPE_APPLICATION_OVERLAY。
 */
interface OverlayLifecycleOwner : LifecycleOwner

/**
 * 账单悬浮窗与弹窗的宿主抽象：
 * 可由 [net.ankio.auto.service.OverlayService]（前台服务模式）或
 * [InProcessBillOverlayHost]（无前台服务模式）承载。
 */
interface BillOverlayHost {
    val hostContext: Context
    fun launch(block: suspend CoroutineScope.() -> Unit)
}

/**
 * 进程级悬浮窗宿主 Context：提供 RESUMED 状态的 [LifecycleOwner]，
 * 满足 [net.ankio.auto.utils.SystemUtils.findLifecycleOwner] 与 [net.ankio.auto.ui.api.BaseSheetDialog]。
 */
class OverlayHostContext(base: Context) : ContextWrapper(base), OverlayLifecycleOwner {
    private val registry = LifecycleRegistry(this)

    override val lifecycle: Lifecycle
        get() = registry

    fun markActive() {
        if (registry.currentState == Lifecycle.State.RESUMED) return
        registry.currentState = Lifecycle.State.RESUMED
    }

    fun markDestroyed() {
        if (registry.currentState == Lifecycle.State.DESTROYED) return
        if (registry.currentState == Lifecycle.State.INITIALIZED) {
            registry.currentState = Lifecycle.State.CREATED
        }
        registry.currentState = Lifecycle.State.DESTROYED
    }
}

/**
 * 无前台服务模式下的同进程账单浮窗宿主。
 *
 * 无需启动 [net.ankio.auto.service.CoreService] 或拉起透明中转 Activity，
 * 直接在收到账单时按需展示浮窗 / 自动直记，空闲时不持有任何常驻窗口或前台通知。
 */
object InProcessBillOverlayHost : BillOverlayHost {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var scope: CoroutineScope = newScope()
    private var overlayContext: OverlayHostContext? = null
    private var manager: BillWindowManager? = null

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override val hostContext: Context
        get() = ensureOverlayContext()

    private fun ensureOverlayContext(): OverlayHostContext {
        val existing = overlayContext
        if (existing != null && existing.lifecycle.currentState != Lifecycle.State.DESTROYED) {
            return existing
        }
        return OverlayHostContext(autoApp).apply {
            markActive()
            overlayContext = this
        }
    }

    private fun ensureManager(): BillWindowManager {
        ensureOverlayContext()
        return manager ?: BillWindowManager(this).also { manager = it }
    }

    override fun launch(block: suspend CoroutineScope.() -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                Logger.d("InProcessBillOverlayHost coroutine cancelled: ${e.message}")
            } catch (e: Exception) {
                Logger.e("InProcessBillOverlayHost coroutine error: ${e.message}", e)
            }
        }
    }

    /**
     * 在主线程分发来自同进程 [org.ezbook.server.analysis.BillService] 的账单意图。
     */
    fun handleBillIntent(floatIntent: BillInfoIntent) {
        val dispatch = {
            val billWindowManager = ensureManager()
            val ctx = ensureOverlayContext()
            val parent = floatIntent.parent
            Logger.d("InProcess bill received: id=${floatIntent.billInfoModel.id}, merge=${parent != null}")

            if (parent != null) {
                if (PrefManager.showDuplicatedPopup) {
                    RepeatToast(ctx).show(
                        ctx.getString(R.string.repeat_bill),
                        ctx.getString(R.string.repeat_toast_action_dont_merge)
                    ) {
                        floatIntent.billInfoModel.groupId = -1
                        launch {
                            BillAPI.put(floatIntent.billInfoModel)
                        }
                        billWindowManager.addBill(floatIntent.billInfoModel)
                    }
                }
                billWindowManager.updateCurrentBill(parent)
            } else {
                billWindowManager.addBill(floatIntent.billInfoModel)
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            dispatch()
        } else {
            mainHandler.post(dispatch)
        }
    }

    /**
     * 切回前台服务模式或退出时清理同进程宿主状态。
     */
    fun destroy() {
        val cleanup = {
            manager?.destroy()
            manager = null
            overlayContext?.markDestroyed()
            overlayContext = null
            scope.cancel()
            scope = newScope()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            cleanup()
        } else {
            mainHandler.post(cleanup)
        }
    }
}
