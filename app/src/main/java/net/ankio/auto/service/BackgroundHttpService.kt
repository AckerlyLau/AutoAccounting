package net.ankio.auto.service

import android.content.Intent
import net.ankio.auto.constant.WorkMode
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

    override fun onDestroy() {
        Logger.d("onDestroy invoked, cleaning up if necessary")
        // 仅在切换到 Xposed 模式时关闭本地服务；OCR/LSPatch 模式下保持端口 52045 常驻以便无缝切换无前台服务模式或重启 CoreService
        if (!WorkMode.isOcrOrLSPatch()) {
            LocalServerManager.stop()
        }
    }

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
