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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.screen.common.DesignCard
import net.ankio.auto.ui.screen.common.ListPage
import net.ankio.auto.ui.screen.common.RowDivider
import net.ankio.auto.ui.screen.common.SectionLabel
import net.ankio.auto.ui.screen.intro.ai.AiResultCard
import net.ankio.auto.ui.screen.intro.ai.AiSavedConfig
import net.ankio.auto.ui.screen.intro.ai.AiSettingsForm
import net.ankio.auto.ui.screen.intro.ai.AiViewModel
import net.ankio.auto.ui.screen.intro.ai.FormRow
import net.ankio.auto.ui.screen.intro.ai.InlineField
import net.ankio.auto.ui.screen.intro.ai.PopupValue
import net.ankio.auto.ui.screen.prefs.PrefsTags
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSwitch
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.agent.AgentCapabilities
import org.ezbook.server.agent.AgentLlmClient
import org.ezbook.server.agent.AgentOptions
import org.ezbook.server.agent.AgentProfileResolver

internal object AgentSettings {
    private val cache = AgentCapabilities(
        { PrefManager.agentToolsCapabilityCache }, { PrefManager.agentToolsCapabilityCache = it },
    )

    // 聊天读已生效的配置。设置页探测使用当前表单快照，不保存通用模型草稿。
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
        val base = viewModel<AiViewModel>()
        var custom by remember { mutableStateOf(PrefManager.agentUseCustomModel) }
        val d = AnkioTheme.design
        ListPage(stringResource(R.string.setting_title_ai_config), ::navigateUp) {
            Column(
                Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState())
                    .padding(horizontal = d.dimens.pageMargin, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SectionLabel(stringResource(R.string.ai_config_base))
                ThemeText(stringResource(R.string.ai_config_shared_note), d.type.rowSub, d.colors.muted)
                AiSettingsForm(base)

                SectionLabel(stringResource(R.string.agent_options))
                DesignCard {
                    SwitchRow("agentCustom", R.string.agent_custom, R.string.agent_custom_note, custom) {
                        PrefManager.agentUseCustomModel = it
                        custom = it
                    }
                }
                val active = if (custom) {
                    val assistant = viewModel<AiViewModel>(key = "assistant", factory = viewModelFactory {
                        initializer { AiViewModel(assistant = true) }
                    })
                    AiSettingsForm(assistant)
                    ThemeText(stringResource(R.string.agent_key_note), d.type.caption, d.colors.muted)
                    assistant
                } else base
                AssistantParameters(active)
            }
        }
    }
}

@Composable
private fun SwitchRow(tag: String, label: Int, note: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
    val d = AnkioTheme.design
    Row(
        Modifier.fillMaxWidth().testTag(PrefsTags.item(tag))
            .toggleable(checked, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = d.dimens.cardPadding, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ThemeText(stringResource(label), d.type.body, d.colors.text)
            ThemeText(stringResource(note), d.type.caption, d.colors.muted)
        }
        ThemeSwitch(checked, onChange, Modifier.clearAndSetSemantics {})
    }
}

@Composable
private fun AssistantParameters(active: AiViewModel) {
    val d = AnkioTheme.design
    var temp by remember { mutableStateOf(PrefManager.agentTemperature) }
    var thinking by remember { mutableStateOf(PrefManager.agentThinkingEnabled) }
    var mode by remember { mutableStateOf(PrefManager.agentToolMode) }
    val modes = mapOf(
        "auto" to stringResource(R.string.agent_auto),
        "native" to stringResource(R.string.agent_native),
        "react" to "JSON ReAct",
    )
    fun validTemperature() = temp.toDoubleOrNull()?.let { it in 0.0..1.5 } == true
    SectionLabel(stringResource(R.string.agent_request))
    DesignCard {
        Column(Modifier.padding(horizontal = d.dimens.cardPadding)) {
            FormRow(stringResource(R.string.agent_temperature), PrefsTags.item("agentTemp")) {
                InlineField(temp, {
                    temp = it.trim().replace(',', '.')
                    if (validTemperature()) PrefManager.agentTemperature = temp
                }, "0.0–1.5", label = R.string.agent_temperature, keyboard = KeyboardType.Decimal)
            }
            if (!validTemperature()) ThemeText(stringResource(R.string.ai_temperature_invalid), d.type.caption,
                d.colors.danger, Modifier.padding(bottom = 8.dp))
            RowDivider(0.dp)
        }
        SwitchRow("agentThinking", R.string.agent_thinking, R.string.agent_thinking_note, thinking) {
            PrefManager.agentThinkingEnabled = it
            thinking = it
        }
        Column(Modifier.padding(horizontal = d.dimens.cardPadding)) {
            RowDivider(0.dp)
            PopupValue(
                stringResource(R.string.agent_mode), PrefsTags.item("agentMode"),
                modes.getValue(mode), modes.values.toList(),
                onValueChange = { selected ->
                    mode = modes.entries.first { it.value == selected }.key
                    PrefManager.agentToolMode = mode
                },
            )
        }
    }

    // 修改任何生效参数即移除旧的协程作用域。另一份表单的编辑不会中断本次探测。
    key(active, active.draft, temp, thinking, mode) {
        CapabilityProbe(active.draft, validTemperature())
    }
}

@Composable
private fun CapabilityProbe(draft: AiSavedConfig, enabled: Boolean) {
    val scope = rememberCoroutineScope()
    var status by remember { mutableIntStateOf(R.string.agent_probe_note) }
    val busy = status == R.string.loading
    ThemePrimaryButton(
        onClick = {
            status = R.string.loading
            scope.launch {
                try {
                    status = if (AgentSettings.client(draft).probe()) R.string.agent_native_ok else R.string.agent_react_ok
                    ToastUtils.info(status)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    status = R.string.agent_connection_error
                    ToastUtils.warn(status)
                }
            }
        },
        text = stringResource(R.string.agent_probe),
        enabled = enabled && !busy,
        modifier = Modifier.fillMaxWidth().testTag(PrefsTags.item("agentProbe")),
    )
    AiResultCard(
        title = stringResource(R.string.ai_test_result), message = stringResource(status),
        success = when (status) {
            R.string.agent_native_ok -> true
            R.string.agent_connection_error -> false
            else -> null
        },
        modifier = Modifier.testTag(PrefsTags.item("agentResult")),
    )
}
