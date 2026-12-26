package org.ezbook.server.tools

import android.util.Log
import kotlinx.coroutines.CancellationException

/**
 * Process-local post-commit signal. The server never performs external I/O;
 * the Android app registers a listener that enqueues durable background work.
 */
object BillExportSignal {
    @Volatile
    private var listener: (() -> Unit)? = null

    fun register(listener: (() -> Unit)?) {
        this.listener = listener
    }

    fun notifyCommitted() {
        try {
            listener?.invoke()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // 写库已提交。调度器暂时不可用不能让调用方误判失败并重复保存。
            Log.w("BillExportSignal", "Export scheduling failed")
        }
    }
}
