/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.ezbook.server.ai

import net.ankio.ai.AiConfigSource
import net.ankio.ai.AiEnv
import net.ankio.ai.providers.BaseAIProvider
import org.ezbook.server.platform.CoreProcess
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.log.ServerLog
import org.ezbook.server.tools.runCatchingExceptCancel
import kotlinx.coroutines.CancellationException

/**
 * AI 管理器（核心门面）。
 *
 * Provider 注册表与在线/本地请求逻辑已拆至 [:ai](https://github.com/AnkioTomas/ai)
 * 子模块（[net.ankio.ai.AiManager]）；这里保留同名单例与旧 API，
 * 把 [SettingUtils] 的设置存储适配为 [AiConfigSource] 注入。
 */
class AiManager(private val source: AiConfigSource? = null) {
    private val delegate = net.ankio.ai.AiManager(source ?: Snapshot("", "", "", ""))

    /** 提供商会分多次读取配置。一次请求从同一个不可变快照取端点和与之匹配的凭据。 */
    private suspend fun requestManager(provider: String? = null): net.ankio.ai.AiManager {
        if (source != null) return delegate
        val name = provider ?: SettingUtils.apiProvider()
        val uri = SettingUtils.apiUri("")
        val model = SettingUtils.apiModel("")
        val key = SettingUtils.boundApiKey(name, uri)
        return net.ankio.ai.AiManager(Snapshot(name, uri, model, key))
    }

    private fun safe(error: Throwable): Throwable {
        if (error is CancellationException) throw error
        val code = HTTP.find(error.message.orEmpty())?.groupValues?.get(1)
        val kind = error.javaClass.simpleName.takeIf { it.matches(Regex("[A-Za-z0-9_]{1,80}")) } ?: "Exception"
        ServerLog.w("AI request failed type=$kind" + if (code != null) " httpCode=$code" else "")
        return IllegalStateException("AI request failed")
    }

    /** 获取所有可用的AI提供者名称 */
    fun getProviderNames(): List<String> = delegate.getProviderNames()

    /** 获取指定名称的AI提供者实例 */
    suspend fun getProvider(providerName: String): BaseAIProvider = requestManager(providerName).getProvider(providerName)

    suspend fun getAvailableModels(providerName: String): List<String> =
        runCatchingExceptCancel { requestManager(providerName).getAvailableModels(providerName) }
            .getOrElse { throw safe(it) }

    suspend fun getProviderInfo(providerName: String): HashMap<String, String> =
        delegate.getProviderInfo(providerName)

    /**
     * 发送请求到AI服务
     * @param image 可选，图片 Base64 或 data:image/xxx;base64,xxx，非空时以视觉模式调用
     */
    suspend fun request(
        system: String,
        user: String,
        provider: BaseAIProvider? = null,
        image: String = ""
    ): Result<String> = runCatchingExceptCancel {
        (if (provider == null) requestManager() else delegate).request(system, user, provider, image).getOrThrow()
    }.fold({ Result.success(it) }, { Result.failure(safe(it)) })

    /** 发送流式请求到当前AI服务 */
    suspend fun requestStream(
        system: String,
        user: String,
        provider: BaseAIProvider? = null,
        image: String = "",
        onChunk: (String) -> Unit
    ) {
        runCatchingExceptCancel {
            (if (provider == null) requestManager() else delegate).requestStream(system, user, provider, image, onChunk)
        }.getOrElse { throw safe(it) }
    }

    companion object {
        private val HTTP = Regex("""^(?:HTTP |Request failed: |Failed to get models: )([45]\d{2})\b""")
        @Volatile
        private var instance: AiManager? = null

        /** 获取AiManager单例实例 */
        fun getInstance(): AiManager {
            return instance ?: synchronized(this) {
                instance ?: AiManager().also {
                    // 供 provider 的 User-Agent 使用
                    AiEnv.versionCode = CoreProcess.versionCode
                    instance = it
                }
            }
        }
    }
}

private class Snapshot(
    private val provider: String, private val uri: String, private val model: String, private val key: String,
) : AiConfigSource {
    override suspend fun providerName() = provider
    override suspend fun apiKey() = key
    override suspend fun apiUri(fallback: String) = uri.ifBlank { fallback }
    override suspend fun apiModel(fallback: String) = model.ifBlank { fallback }
    override suspend fun thinkingOff() = true
}
