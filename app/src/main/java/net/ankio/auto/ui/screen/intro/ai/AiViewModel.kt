/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.auto.ui.screen.intro.ai

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.http.api.AiAPI
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.ai.AiManager
import org.ezbook.server.log.redactSensitiveFields

/** 测试结果，UI 层负责本地化文案 */
sealed class AiTestResult {
    object NoConfig : AiTestResult()
    data class Success(val response: String) : AiTestResult()
    object Failed : AiTestResult()
    /** 已连通，但回复未描述测试图片：模型不支持视觉 */
    data class VisionUnsupported(val response: String) : AiTestResult()
}

/** 通用配置测试通过才保存。独立配置即时生效，两份表单各自持有请求和模型列表。 */
class AiViewModel(internal val assistant: Boolean = false) : ViewModel() {
    internal var draft by mutableStateOf(savedConfig(assistant))
        private set
    val provider get() = draft.provider
    val token get() = draft.apiKey
    val apiUri get() = draft.apiUri
    val model get() = draft.model
    val providerList = AiManager.getInstance().getProviderNames()
    var models by mutableStateOf<List<String>>(emptyList())
        private set
    var createKeyUri by mutableStateOf("")
        private set
    var fetchError by mutableStateOf<Int?>(null)
        private set
    var testResult by mutableStateOf<AiTestResult?>(null)
        private set
    var isLoading by mutableStateOf(false)
        private set
    private var requestJob: Job? = null

    init {
        // 空服务商是自定义端点。不能让 SDK 将它回退到默认厂商。
        if (provider in providerList) loadDefaults(draft)
        else if (provider.isNotBlank()) draft = draft.copy(provider = "")
    }

    private fun loadDefaults(selected: AiSavedConfig) {
        // 注册表只提供本地默认值，不联网。
        viewModelScope.launch {
            val info = AiManager.getInstance().getProviderInfo(selected.provider)
            if (draft != selected) return@launch
            draft = resolveFormValues(selected, selected.provider, info)
            createKeyUri = info["createKeyUri"].orEmpty()
        }
    }

    internal fun cancelRequest() {
        requestJob?.cancel()
        isLoading = false
    }

    private fun request(onFailure: () -> Unit, block: suspend () -> Unit) {
        if (isLoading) return
        isLoading = true
        requestJob = viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (isActive) onFailure()
            } finally {
                if (isActive) isLoading = false
            }
        }
    }

    private fun change(value: AiSavedConfig, clearModels: Boolean = true) {
        cancelRequest()
        testResult = null
        fetchError = null
        if (clearModels) models = emptyList()
        draft = value
    }

    fun updateProvider(value: String) {
        if (provider == value) return
        val selected = if (assistant) {
            synchronized(PrefManager) {
                PrefManager.agentApiProvider = value // 同时清掉原服务商密钥
                PrefManager.agentApiUri = ""
                PrefManager.agentApiModel = ""
            }
            AiSavedConfig(value, "", "", "")
        } else {
            savedConfig(false).takeIf { it.provider == value } ?: AiSavedConfig(value, "", "", "")
        }
        createKeyUri = ""
        change(selected)
        if (value in providerList) loadDefaults(selected)
    }

    fun updateToken(value: String) {
        val key = value.trim()
        if (assistant) PrefManager.agentApiKey = key
        change(draft.copy(apiKey = key))
    }

    fun updateApiUri(value: String) {
        val uri = value.trim()
        val key = if (assistant) synchronized(PrefManager) {
            PrefManager.agentApiUri = uri
            PrefManager.agentApiKey
        } else if (PrefManager.origin(apiUri) == PrefManager.origin(uri)) token else ""
        change(draft.copy(apiUri = uri, apiKey = key))
    }

    fun updateModel(value: String) {
        if (assistant) PrefManager.agentApiModel = value.trim()
        change(draft.copy(model = value), clearModels = false)
    }

    fun fetchModels() {
        if (isLoading) return
        models = emptyList()
        fetchError = null
        val config = draft
        if (config.provider.isBlank() && config.apiUri.isBlank()) {
            fetchError = R.string.ai_endpoint_required
            return
        }
        request(onFailure = { fetchError = R.string.ai_models_unavailable }) {
            models = withContext(Dispatchers.Default) {
                AiAPI.getModels(config.sdkProvider, config.apiKey, config.apiUri)
                    .filter { it.isNotBlank() && config.redact(it) == it }.distinct()
            }
            if (models.isEmpty()) fetchError = R.string.ai_models_unavailable
        }
    }

    fun openGetTokenUrl() {
        if (createKeyUri.isNotEmpty()) {
            net.ankio.auto.utils.CustomTabsHelper.launchUrlOrCopy(createKeyUri)
        }
    }

    /** 测试文本能力：纯文本对话 */
    fun testTextAi() {
        performTest(
            userPrompt = "Hello, please respond with a simple greeting to confirm the connection is working.",
            image = null
        )
    }

    /** 测试视觉能力：发送小图，验证模型是否支持视觉 */
    fun testVisionAi() {
        // 32x32 纯红色 PNG：要求模型说出颜色，回复中包含"红/red"才算支持视觉
        performTest(
            userPrompt = VISION_TEST_PROMPT,
            image = VISION_TEST_IMAGE,
            validate = ::visionReplyMatches
        )
    }

    private fun performTest(userPrompt: String, image: String?, validate: ((String) -> Boolean)? = null) {
        val config = draft
        if (assistant || !canTestAi(config.sdkProvider, config.model) ||
            config.provider.isBlank() && config.apiUri.isBlank()) {
            testResult = AiTestResult.NoConfig
            return
        }
        request(onFailure = { testResult = AiTestResult.Failed }) {
            fetchError = null
            testResult = null
            val result = AiAPI.request(
                systemPrompt = "You are a helpful assistant. Please respond briefly.",
                userPrompt = userPrompt,
                provider = config.sdkProvider,
                apiKey = config.apiKey,
                apiUri = config.apiUri,
                model = config.model.trim(),
                image = image
            )
            if (result.isSuccess) {
                val response = config.redact(result.getOrNull().orEmpty())
                val short = response.take(100) + if (response.length > 100) "..." else ""
                testResult = if (validate != null && !validate(response)) AiTestResult.VisionUnsupported(short)
                else AiTestResult.Success(short)
                persist(config)
                PrefManager.featureAiAvailable = true
            } else {
                testResult = AiTestResult.Failed
            }
        }
    }

    fun clearTestResult() {
        testResult = null
    }
}

private fun savedConfig(assistant: Boolean) = synchronized(PrefManager) {
    if (assistant) AiSavedConfig(
        PrefManager.agentApiProvider, PrefManager.agentApiKey, PrefManager.agentApiUri, PrefManager.agentApiModel,
    ) else AiSavedConfig(
        PrefManager.apiProvider,
        PrefManager.apiKey,
        PrefManager.apiUri,
        PrefManager.apiModel,
    )
}

private fun persist(c: AiSavedConfig) = synchronized(PrefManager) {
    PrefManager.apiProvider = c.sdkProvider
    PrefManager.apiUri = c.apiUri
    PrefManager.apiKey = c.apiKey
    PrefManager.apiModel = c.model.trim()
}

/** 已保存的 AI 配置 */
internal data class AiSavedConfig(
    val provider: String,
    val apiKey: String,
    val apiUri: String,
    val model: String,
) {
    // 通用模型的 SDK 需要已注册的协议，兼容端点沿用 OpenAI 的收发和模型列表实现。
    val sdkProvider get() = provider.ifBlank { "ChatGPT" }
    fun redact(text: String) = redactSensitiveFields(text, diagnostics = true, registered = listOf(apiKey))
    override fun toString(): String = "AiSavedConfig(redacted)"
}

/**
 * 计算表单在选中 [providerName] 时应显示的值：
 * 与已保存的提供商相同 → 保留已保存的地址/令牌/模型（空值用提供商默认补齐）；
 * 切换到其他提供商 → 使用该提供商默认地址与模型，令牌清空。
 */
internal fun resolveFormValues(saved: AiSavedConfig, providerName: String, info: Map<String, String>): AiSavedConfig {
    val defUri = info["apiUri"].orEmpty()
    val defModel = info["apiModel"].orEmpty()
    return if (saved.provider == providerName) {
        saved.copy(apiUri = saved.apiUri.ifBlank { defUri }, model = saved.model.ifBlank { defModel })
    } else {
        AiSavedConfig(providerName, "", defUri, defModel)
    }
}

/** 测试 AI 只要求提供商与模型；令牌可选（本地兼容服务无需密钥） */
internal fun canTestAi(provider: String, model: String): Boolean = provider.isNotBlank() && model.isNotBlank()

internal const val VISION_TEST_PROMPT =
    "What is the single solid color filling this image? Answer with one English color word only."
internal const val VISION_TEST_IMAGE =
    "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAACAAAAAgCAIAAAD8GO2jAAAAOklEQVR4nO3RQREAQAjDwHIa8C8PHSchfPhlBZSZUNOdS+90PR5Y8AfIRMhEyETIRMhEyETIRMhEIR9ZaAFOCBpzygAAAABJRU5ErkJggg=="

/** 视觉测试回复是否正确说出了测试图片的颜色（红色） */
internal fun visionReplyMatches(reply: String): Boolean {
    val r = reply.lowercase()
    if (Regex("(can't|cannot|unable|not able|don't have).{0,40}(see|view|image)").containsMatchIn(r)) return false
    return Regex("\\bred\\b").containsMatchIn(r) || reply.contains("红")
}
