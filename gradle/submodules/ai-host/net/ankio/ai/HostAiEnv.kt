@file:JvmName("AiEnvKt")

package net.ankio.ai

import kotlinx.coroutines.CancellationException

/** 宿主注入的 User-Agent 版本号。 */
object AiEnv {
    var versionCode: Int = 0
}

/** 上游传入的消息和异常可能包含密钥、模型原始响应、交易详情。宿主只在调用点记录安全状态。 */
@Suppress("UNUSED_PARAMETER")
object AiLog {
    fun d(message: String): Int = 0
    fun e(message: String, throwable: Throwable? = null): Int = 0
}

inline fun <T> aiRunCatching(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    Result.failure(e)
}
