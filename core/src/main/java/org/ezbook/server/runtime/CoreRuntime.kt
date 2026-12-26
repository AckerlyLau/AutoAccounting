package org.ezbook.server.runtime

import android.app.Application
import android.util.Log
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import org.ezbook.server.analysis.AnalysisTaskService
import org.ezbook.server.db.Db
import org.ezbook.server.db.BillCacheCleaner
import org.ezbook.server.log.ServerLog
import org.ezbook.server.tools.runCatchingExceptCancel
import org.ezbook.server.engine.JsNativeLoader
import org.ezbook.server.platform.CoreProcess
import org.ezbook.server.settings.SettingUtils

/** 进程启动入口。Room 可用后即可接收请求，只有 JS 执行需要等待原生库。 */
object CoreRuntime {
    val application get() = CoreProcess.application
    val versionName get() = CoreProcess.versionName
    val versionCode get() = CoreProcess.versionCode
    val packageName get() = CoreProcess.packageName
    val debugPackage get() = CoreProcess.debugPackage

    @Volatile private var ready = false

    fun setBoundApiKeyProvider(provider: ((String, String) -> String)?) {
        CoreProcess.boundApiKeyProvider = provider
    }

    fun setApiKeyProvider(provider: () -> String) {
        CoreProcess.apiKeyProvider = provider
    }

    fun init(application: Application) = init(application, resumePending = true)

    private fun loadNativeJs(apkPath: String) {
        checkNotNull(JsNativeLoader.load(apkPath) { _, error ->
            if (error != null) Log.w("QuickJS", "Native initialization failed (${error.javaClass.simpleName})")
        }) { "Unsupported QuickJS ABI" }
    }

    @Synchronized
    internal fun init(
        application: Application,
        resumePending: Boolean = true,
        loadJs: suspend (String) -> Unit = ::loadNativeJs,
    ) {
        if (ready && CoreProcess.application === application) return
        ready = false
        Db.initIfNeeded(application)
        val load = CoreProcess.scope.async(start = CoroutineStart.LAZY) {
            loadJs(application.applicationInfo.sourceDir)
        }
        CoreProcess.attach(application, load)
        load.start()
        ServerLog.debugMode = CoreProcess.debugPackage
        if (resumePending) {
            val db = Db.get()
            withIO {
                SettingUtils.refreshDebugMode()
                AnalysisTaskService.resumePendingTasks(db)
            }
        }
        ready = true
    }

    fun pruneBillCache(useYiMuLedger: Boolean, days: Int) = withIO {
        runCatchingExceptCancel {
            val result = BillCacheCleaner.pruneIfNeeded(useYiMuLedger, days)
            ServerLog.i("BillCacheCleaner pruned synced=${result.synced} external=${result.external} " +
                "retentionDays=${result.retentionDays}")
        }.onFailure { ServerLog.w("BillCacheCleaner failed") }
    }

    fun isReady(): Boolean = ready
    suspend fun ensureJsLoaded() = CoreProcess.ensureJsLoaded()
    fun withIO(block: suspend () -> Unit) = CoreProcess.withIO(block)
}
