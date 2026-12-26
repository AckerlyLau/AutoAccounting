package net.ankio.auto.http.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.http.ClientLogger
import org.ezbook.server.tools.runCatchingExceptCancel

/** 统一保持门面的失败默认值，协程取消仍由调用方处理。 */
internal suspend inline fun <T> coreCall(
    fallback: T,
    crossinline block: suspend () -> T
): T = withContext(Dispatchers.IO) {
    runCatchingExceptCancel { block() }.getOrElse {
        ClientLogger.e("Core operation failed (${it.javaClass.simpleName})")
        fallback
    }
}
