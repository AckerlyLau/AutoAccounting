/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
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

package net.ankio.auto.ui.page.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.screen.intro.ai.AiSavedConfig
import net.ankio.auto.ui.screen.intro.ai.AiSettingsForm
import net.ankio.auto.ui.screen.intro.ai.AiViewModel
import net.ankio.auto.ui.screen.prefs.ChoicePref
import net.ankio.auto.ui.screen.prefs.ClickPref
import net.ankio.auto.ui.screen.prefs.PrefSection
import net.ankio.auto.ui.screen.prefs.PrefsController
import net.ankio.auto.ui.screen.prefs.PrefsScreen
import net.ankio.auto.ui.screen.prefs.SwitchPref
import net.ankio.auto.ui.screen.prefs.TextPref
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.settings.ThemeSectionHeader
import org.ezbook.server.agent.AgentCapabilities
import org.ezbook.server.agent.AgentLlmClient
import org.ezbook.server.agent.AgentOptions
import org.ezbook.server.agent.AgentProfileResolver
import org.ezbook.server.ai.AiManager

internal object AgentSettings {
    private val cache = AgentCapabilities(
        { PrefManager.agentToolsCapabilityCache }, { PrefManager.agentToolsCapabilityCache = it },
    )

    // 聊天读已生效的配置。仅在共用模型的探测中临时指定基础表单，不保存草稿。
    suspend fun client(draft: AiSavedConfig? = null): AgentLlmClient = with(PrefManager) {
        val options = synchronized(PrefManager) {
            val explicit = draft ?: if (agentUseCustomModel) {
                AiSavedConfig(agentApiProvider, agentApiKey, agentApiUri, agentApiModel)
            } else null
            AgentOptions(
                custom = explicit != null, provider = explicit?.provider.orEmpty(), uri = explicit?.apiUri.orEmpty(),
                key = explicit?.apiKey.orEmpty(), model = explicit?.model.orEmpty(),
                temperature = agentTemperature, thinking = agentThinkingEnabled, mode = agentToolMode,
            )
        }
        AgentLlmClient(AgentProfileResolver.resolve(options), cache)
    }
}

class AiConfigPage : ComposePage() {
    @Composable
    override fun Content() {
        val vm = viewModel<AiViewModel>()
        var custom by remember { mutableStateOf(PrefManager.agentUseCustomModel) }
        val draft = if (custom) null else AiSavedConfig(vm.provider, vm.token, vm.apiUri, vm.model)
        // 切换配置时取消旧探测并重置结果，保留上方表单及滚动位置。
        val controller = key(draft) {
            val scope = rememberCoroutineScope()
            remember { assistantSettings(draft, scope) { custom = it } }
        }
        PrefsScreen(stringResource(R.string.setting_title_ai_config), controller, ::navigateUp) {
            val d = AnkioTheme.design
            ThemeSectionHeader(stringResource(R.string.ai_config_base), Modifier.padding(top = 12.dp))
            Column(Modifier.padding(horizontal = d.dimens.pageMargin), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ThemeText(stringResource(R.string.ai_config_shared_note), d.type.rowSub, d.colors.muted)
                AiSettingsForm(vm = vm)
            }
        }
    }

    private fun assistantSettings(
        draft: AiSavedConfig?,
        scope: CoroutineScope,
        onCustom: (Boolean) -> Unit,
    ): PrefsController = with(PrefManager) {
        var busy by mutableStateOf(false)
        var result by mutableIntStateOf(R.string.agent_probe_note)
        val ready = { !busy }
        val icon = R.drawable.ic_ai
        fun reset() { result = R.string.agent_probe_note }
        fun probe() {
            busy = true
            scope.launch {
                try {
                    result = if (AgentSettings.client(draft).probe()) R.string.agent_native_ok else R.string.agent_react_ok
                    ToastUtils.info(result)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    result = R.string.agent_connection_error
                    ToastUtils.warn(result)
                } finally {
                    busy = false
                }
            }
        }

        PrefsController(listOf(
            PrefSection(R.string.agent_options, buildList {
                add(SwitchPref("agentCustom", icon, R.string.agent_custom, R.string.agent_custom_note,
                    { agentUseCustomModel }, { agentUseCustomModel = it; onCustom(it) }, ready))
                if (draft != null) return@buildList
                val providers = AiManager.getInstance().getProviderNames()
                add(ChoicePref("agentProvider", icon, R.string.ai_provider_hint,
                    { ctx -> providers.map { it to it } + (ctx.getString(R.string.agent_custom_endpoint) to "") },
                    { agentApiProvider }, { provider ->
                        if (provider != agentApiProvider) {
                            agentApiProvider = provider
                            agentApiUri = ""
                            agentApiModel = ""
                            agentApiKey = ""
                            reset()
                        }
                    }, ready, summaryRes = R.string.agent_provider_note))
                add(TextPref("agentUri", icon, R.string.agent_endpoint,
                    { agentApiUri.ifBlank { it.getString(R.string.agent_endpoint_note) } },
                    { agentApiUri }, { agentApiUri = it.trim(); reset(); true }, enabled = ready))
                add(TextPref("agentKey", R.drawable.ic_lock, R.string.agent_key,
                    { if (agentApiKey.isNotBlank()) "••••••••" else it.getString(R.string.agent_key_note) },
                    { agentApiKey }, { agentApiKey = it.trim(); reset(); true }, enabled = ready, password = true))
                add(TextPref("agentModel", icon, R.string.agent_model,
                    { agentApiModel.ifBlank { it.getString(R.string.agent_default_model) } },
                    { agentApiModel }, { agentApiModel = it.trim(); reset(); true }, enabled = ready))
            }),
            PrefSection(R.string.agent_request, listOf(
                TextPref("agentTemp", icon, R.string.agent_temperature, { agentTemperature },
                    { agentTemperature }, {
                        if (it.toDoubleOrNull()?.let { n -> n in 0.0..1.5 } == true) {
                            agentTemperature = it.trim()
                            reset()
                            true
                        } else {
                            ToastUtils.warn(R.string.agent_temperature)
                            false
                        }
                    }, enabled = ready),
                SwitchPref("agentThinking", icon, R.string.agent_thinking, R.string.agent_thinking_note,
                    { agentThinkingEnabled }, { agentThinkingEnabled = it; reset() }, ready),
                ChoicePref("agentMode", icon, R.string.agent_mode,
                    { ctx -> listOf(ctx.getString(R.string.agent_auto) to "auto",
                        ctx.getString(R.string.agent_native) to "native", "JSON ReAct" to "react") },
                    { agentToolMode }, { agentToolMode = it; reset() }, ready),
                ClickPref("agentProbe", R.drawable.ic_sync, R.string.agent_probe,
                    { it.getString(if (busy) R.string.loading else result) }, ::probe, ready),
            )),
        ))
    }
}
