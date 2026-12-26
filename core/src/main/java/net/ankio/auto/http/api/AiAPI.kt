package net.ankio.auto.http.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import org.ezbook.server.platform.CoreProcess
import org.ezbook.server.ai.AiManager
import net.ankio.ai.AiConfigSource
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.runCatchingExceptCancel

object AiAPI {
    private val manager get() = AiManager.getInstance()

    /** 每次预览独立解析表单，尤其不能把旧厂商的密钥带到另一地址。 */
    private suspend fun preview(provider: String?, key: String?, uri: String?, model: String?): AiManager {
        if (provider == null && key == null && uri == null && model == null) return manager
        val current = SettingUtils.apiProvider()
        val name = provider?.takeIf { it.isNotBlank() } ?: current
        val sameProvider = name == current
        val savedUri = if (sameProvider) SettingUtils.apiUri("") else ""
        val address = uri ?: savedUri
        val token = key ?: if (sameProvider && address == savedUri) SettingUtils.boundApiKey(name, address) else ""
        val selection = model ?: if (sameProvider) SettingUtils.apiModel("") else ""
        return AiManager(object : AiConfigSource {
            override suspend fun providerName() = name
            override suspend fun apiKey() = token
            override suspend fun apiUri(fallback: String) = address.ifBlank { fallback }
            override suspend fun apiModel(fallback: String) = selection.ifBlank { fallback }
            override suspend fun thinkingOff() = true
        })
    }

    private fun safeFailure() = IllegalStateException("AI request failed")

    suspend fun getProviders(): List<String> = coreCall(emptyList()) { manager.getProviderNames() }

    suspend fun getInfo(provider: String): Map<String, String> = coreCall(emptyMap()) {
        manager.getProviderInfo(provider)
    }

    suspend fun getModels(provider: String, apiKey: String, apiUri: String? = null): List<String> =
        coreCall(emptyList()) {
            preview(provider, apiKey, apiUri, null).getAvailableModels(provider)
        }

    suspend fun request(
        systemPrompt: String,
        userPrompt: String,
        provider: String? = null,
        apiKey: String? = null,
        apiUri: String? = null,
        model: String? = null,
        image: String? = null,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatchingExceptCancel {
            preview(provider, apiKey, apiUri, model)
                .request(systemPrompt, userPrompt, image = image.orEmpty()).getOrThrow()
        }.fold({ Result.success(it) }, { Result.failure(safeFailure()) })
    }

    fun requestStreamFlow(
        systemPrompt: String,
        userPrompt: String,
        provider: String? = null,
        apiKey: String? = null,
        apiUri: String? = null,
        model: String? = null,
    ): Flow<String> = callbackFlow {
        val preview = preview(provider, apiKey, apiUri, model)
        // SDK 的同步读可能长时间没有回调。单独持有请求任务，使收集者能立即取消，
        // 同时把取消传给提供商协程，在下一次回调或挂起点停止处理。
        val request = CoreProcess.scope.async {
            preview.requestStream(systemPrompt, userPrompt) { chunk ->
                ensureActive()
                trySendBlocking(chunk).getOrThrow()
            }
        }
        request.invokeOnCompletion { error ->
            close(if (error == null || error is kotlinx.coroutines.CancellationException) error else safeFailure())
        }
        awaitClose { request.cancel() }
    }.flowOn(Dispatchers.IO)

    suspend fun requestStream(
        systemPrompt: String,
        userPrompt: String,
        onChunk: (String) -> Unit,
        onComplete: () -> Unit = {},
        onError: (String) -> Unit = {},
        provider: String? = null,
        apiKey: String? = null,
        apiUri: String? = null,
        model: String? = null,
    ) = withContext(Dispatchers.IO) {
        runCatchingExceptCancel {
            requestStreamFlow(systemPrompt, userPrompt, provider, apiKey, apiUri, model).collect(onChunk)
        }.fold({ onComplete() }, { onError(it.message ?: "Unknown error") })
    }
}
