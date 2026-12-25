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
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.runCatchingExceptCancel

object AiAPI {
    private val manager get() = AiManager.getInstance()

    private suspend fun configure(provider: String?, key: String?, uri: String?, model: String?) {
        if (!provider.isNullOrEmpty()) SettingUtils.setApiProvider(provider)
        if (key != null) SettingUtils.setApiKey(key)
        if (!uri.isNullOrEmpty()) SettingUtils.setApiUri(uri)
        if (!model.isNullOrEmpty()) SettingUtils.setApiModel(model)
    }

    suspend fun getProviders(): List<String> = coreCall(emptyList()) { manager.getProviderNames() }

    suspend fun getInfo(provider: String): Map<String, String> = coreCall(emptyMap()) {
        manager.getProviderInfo(provider)
    }

    suspend fun getModels(provider: String, apiKey: String, apiUri: String? = null): List<String> =
        coreCall(emptyList()) {
            configure(provider, apiKey, apiUri, null)
            manager.getAvailableModels(provider)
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
            configure(provider, apiKey, apiUri, model)
            manager.request(
                systemPrompt, userPrompt,
                provider?.takeIf(String::isNotEmpty)?.let(manager::getProvider), image.orEmpty()
            ).getOrThrow()
        }
    }

    fun requestStreamFlow(
        systemPrompt: String,
        userPrompt: String,
        provider: String? = null,
        apiKey: String? = null,
        apiUri: String? = null,
        model: String? = null,
    ): Flow<String> = callbackFlow {
        configure(provider, apiKey, apiUri, model)
        // SDK 的同步读可能长时间没有回调。单独持有请求任务，使收集者能立即取消，
        // 同时把取消传给提供商协程，在下一次回调或挂起点停止处理。
        val request = CoreProcess.scope.async {
            manager.requestStream(
                systemPrompt, userPrompt, provider?.takeIf(String::isNotEmpty)?.let(manager::getProvider)
            ) { chunk ->
                ensureActive()
                trySendBlocking(chunk).getOrThrow()
            }
        }
        request.invokeOnCompletion { close(it) }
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
