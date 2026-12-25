package org.ezbook.server.runtime

import android.app.Application
import android.util.Log
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import org.ezbook.server.analysis.AnalysisTaskService
import org.ezbook.server.db.Db
import org.ezbook.server.engine.JsNativeLoader
import org.ezbook.server.platform.CoreProcess

/** 进程启动入口。Room 可用后即可接收请求，只有 JS 执行需要等待原生库。 */
object CoreRuntime {
    val application get() = CoreProcess.application
    val versionName get() = CoreProcess.versionName
    val versionCode get() = CoreProcess.versionCode
    val packageName get() = CoreProcess.packageName
    val debugPackage get() = CoreProcess.debugPackage

    @Volatile private var ready = false

    fun init(application: Application) = init(application) { apkPath ->
        checkNotNull(JsNativeLoader.load(apkPath) { message, error ->
            if (error != null) Log.w("QuickJS", message, error)
        }) { "Unsupported QuickJS ABI" }
    }

    @Synchronized
    internal fun init(application: Application, loadJs: suspend (String) -> Unit) {
        if (ready && CoreProcess.application === application) return
        ready = false
        Db.initIfNeeded(application)
        val load = CoreProcess.scope.async(start = CoroutineStart.LAZY) {
            loadJs(application.applicationInfo.sourceDir)
        }
        CoreProcess.attach(application, load)
        load.start()
        val db = Db.get()
        withIO { AnalysisTaskService.resumePendingTasks(db) }
        ready = true
    }

    fun isReady(): Boolean = ready
    suspend fun ensureJsLoaded() = CoreProcess.ensureJsLoaded()
    fun withIO(block: suspend () -> Unit) = CoreProcess.withIO(block)
}
