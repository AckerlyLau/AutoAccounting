package net.ankio.auto.service

import android.content.Intent
import net.ankio.auto.service.api.ICoreService
import net.ankio.auto.storage.Logger

class BackgroundHttpService : ICoreService() {

    override fun onCreate(coreService: CoreService) {
        super.onCreate(coreService)
        // 启动 Ktor/JS 引擎耗时较长，委托进程级 LocalServerManager 在后台线程幂等启动，避免阻塞主线程 ANR
        LocalServerManager.ensureStarted(coreService)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) {
        Logger.d("onStartCommand invoked - intent=$intent, flags=$flags, startId=$startId")
    }

    // 本地服务随进程存活，切换前台服务开关时不重建监听端口。
    override fun onDestroy() = Unit

    companion object {
        /** 后台启动器；测试可替换 */
        @JvmStatic
        internal var launcher: (() -> Unit) -> Unit = { work ->
            Thread({
                try {
                    work()
                } catch (e: Throwable) {
                    Logger.e("Server start failed: ${e.message}", e)
                }
            }, "aa-http-start").start()
        }
    }
}
