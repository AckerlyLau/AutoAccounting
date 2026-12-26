package org.ezbook.server.platform

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** 供下层使用的进程资源。业务层不依赖启动编排或 Android 宿主。 */
internal object CoreProcess {
    @Volatile var boundApiKeyProvider: ((String, String) -> String)? = null
    @Volatile var apiKeyProvider: () -> String = { "" }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
        // 日志入库也使用本作用域，异常处理不可再次写库。
        Log.e("CoreProcess", "Background task failed: ${error.javaClass.simpleName}")
    })

    lateinit var application: Application
        private set
    var versionName = "1.0.0"
        private set
    var versionCode = 1
        private set
    var packageName = "com.ackerly.billbeacon"
        private set
    var debugPackage = false
        private set

    @Volatile
    private var jsLoad: Deferred<Unit>? = null

    fun attach(app: Application, nativeLoad: Deferred<Unit>) {
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(0L))
        application = app
        packageName = app.packageName
        versionName = info.versionName.orEmpty()
        versionCode = info.longVersionCode.toInt()
        debugPackage = app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        jsLoad = nativeLoad
    }

    suspend fun ensureJsLoaded() = checkNotNull(jsLoad) { "CoreRuntime.init must run first" }.await()

    fun withIO(block: suspend () -> Unit) = scope.launch { block() }
}
