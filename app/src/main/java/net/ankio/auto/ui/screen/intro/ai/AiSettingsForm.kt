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

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.inputText
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.DesignCard
import net.ankio.auto.ui.screen.common.RowDivider
import net.ankio.auto.ui.screen.prefs.PrefsTags
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeListPopupColumn
import net.ankio.theme.compat.ThemeListPopupItem
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeSuperListPopup
import net.ankio.theme.compat.ThemeText

/** 引导、通用和独立配置共用同一张模型卡。收起独立配置时取消仍在途的请求。 */
@Composable
fun AiSettingsForm(vm: AiViewModel) {
    DisposableEffect(vm) { onDispose { vm.cancelRequest() } }
    AiSettingsFormContent(
        provider = vm.provider,
        token = vm.token,
        apiUri = vm.apiUri,
        model = vm.model,
        providerList = vm.providerList,
        models = vm.models,
        testResult = vm.testResult,
        onProviderChange = vm::updateProvider,
        onTokenChange = vm::updateToken,
        onApiUriChange = vm::updateApiUri,
        onModelChange = vm::updateModel,
        onFetchModels = vm::fetchModels,
        onTestTextAi = vm::testTextAi,
        onTestVisionAi = vm::testVisionAi,
        onOpenGetTokenUrl = vm::openGetTokenUrl,
        assistant = vm.assistant,
        loading = vm.isLoading,
        fetchError = vm.fetchError,
    )
}

@Composable
internal fun AiSettingsFormContent(
    provider: String,
    token: String,
    apiUri: String,
    model: String,
    providerList: List<String>,
    models: List<String>,
    tokenErrorResId: Int? = null,
    testResult: AiTestResult?,
    onProviderChange: (String) -> Unit,
    onTokenChange: (String) -> Unit,
    onApiUriChange: (String) -> Unit,
    onModelChange: (String) -> Unit,
    onProviderDropdownOpen: () -> Unit = {},
    onFetchModels: () -> Unit,
    onTestTextAi: () -> Unit,
    onTestVisionAi: () -> Unit,
    onOpenGetTokenUrl: () -> Unit,
    assistant: Boolean = false,
    loading: Boolean = false,
    fetchError: Int? = null,
) {
    val d = AnkioTheme.design
    val custom = stringResource(R.string.agent_custom_endpoint)
    fun tag(base: String, key: String) = if (assistant) PrefsTags.item(key) else base
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        DesignCard {
            Column(Modifier.padding(horizontal = d.dimens.cardPadding)) {
                PopupValue(
                    label = stringResource(R.string.ai_provider_hint),
                    tag = tag(AiFormTags.PROVIDER, "agentProvider"),
                    value = provider.ifBlank { custom },
                    options = listOf(custom) + providerList,
                    onValueChange = { onProviderChange(if (it == custom) "" else it) },
                    onExpandRequest = onProviderDropdownOpen,
                )
                RowDivider(0.dp)
                FormRow(stringResource(R.string.setting_bill_one_api_uri), tag(AiFormTags.URI, "agentUri")) {
                    InlineField(apiUri, onApiUriChange, "https://", keyboard = KeyboardType.Uri, label = R.string.setting_bill_one_api_uri)
                }
                RowDivider(0.dp)
                FormRow(stringResource(R.string.ai_token_hint), tag(AiFormTags.TOKEN, "agentKey")) {
                    InlineField(token, onTokenChange, "sk-…", keyboard = KeyboardType.Password,
                        password = true, modifier = Modifier.weight(1f),
                        label = if (assistant) R.string.agent_key else R.string.ai_token_hint)
                    if (provider.isNotBlank()) {
                        ThemeIconButton(onClick = onOpenGetTokenUrl, modifier = Modifier.size(44.dp)) {
                            ThemeIcon(Icons.AutoMirrored.Filled.OpenInNew, stringResource(R.string.ai_get_token),
                                Modifier.size(18.dp), tint = d.colors.accent)
                        }
                    }
                }
                if (tokenErrorResId != null) {
                    ThemeText(stringResource(tokenErrorResId), d.type.caption, d.colors.danger,
                        Modifier.fillMaxWidth().padding(bottom = 6.dp))
                }
                RowDivider(0.dp)
                FormRow(stringResource(R.string.ai_model_hint), tag(AiFormTags.MODEL, "agentModel")) {
                    InlineField(model, onModelChange, "model", modifier = Modifier.weight(1f), label = R.string.ai_model_hint)
                    var showModels by remember { mutableStateOf(false) }
                    if (models.isNotEmpty()) {
                        ChoicePopup(showModels, models, onModelChange, { showModels = false }) {
                            ThemeIconButton(onClick = { showModels = true }, modifier = Modifier.size(40.dp)) {
                                ThemeIcon(Icons.Filled.ExpandMore, stringResource(R.string.ai_choose_model),
                                    Modifier.size(20.dp), tint = d.colors.muted)
                            }
                        }
                    }
                    ThemeIconButton(
                        onClick = { showModels = true; onFetchModels() }, enabled = !loading,
                        modifier = Modifier.size(44.dp).testTag(tag(AiFormTags.FETCH, "agentFetch"))
                            .semantics(mergeDescendants = true) { if (loading) disabled() },
                    ) {
                        ThemeIcon(Icons.Filled.Refresh, stringResource(R.string.ai_fetch_models),
                            Modifier.size(20.dp), tint = d.colors.accent)
                    }
                }
                if (loading || fetchError != null) {
                    ThemeText(stringResource(fetchError ?: R.string.loading), d.type.caption,
                        if (loading) d.colors.accent else d.colors.danger, Modifier.padding(bottom = 10.dp))
                }
            }
        }
        if (!assistant) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ThemeSecondaryButton(onClick = onTestTextAi, text = stringResource(R.string.ai_test_text),
                    modifier = Modifier.weight(1f), enabled = !loading)
                ThemePrimaryButton(onClick = onTestVisionAi, text = stringResource(R.string.ai_test_vision),
                    modifier = Modifier.weight(1f), enabled = !loading)
            }
            if (testResult != null) {
                AiResultCard(
                    title = stringResource(R.string.ai_test_result),
                    message = when (testResult) {
                        AiTestResult.NoConfig -> stringResource(R.string.ai_test_no_config)
                        is AiTestResult.Success -> stringResource(R.string.ai_test_success_message) + "\n\n" + testResult.response
                        AiTestResult.Failed -> stringResource(R.string.ai_test_failed_message)
                        is AiTestResult.VisionUnsupported ->
                            stringResource(R.string.ai_test_vision_unsupported, testResult.response)
                    },
                    success = testResult is AiTestResult.Success,
                    modifier = Modifier.testTag(AiFormTags.RESULT),
                )
            }
        }
    }
}

object AiFormTags {
    const val PROVIDER = "ai_form_provider"
    const val URI = "ai_form_uri"
    const val TOKEN = "ai_form_token"
    const val MODEL = "ai_form_model"
    const val FETCH = "ai_form_fetch"
    const val RESULT = "ai_form_result"
}

@Composable
internal fun AiResultCard(title: String, message: String, success: Boolean?, modifier: Modifier = Modifier) {
    val d = AnkioTheme.design
    val (background, color) = when (success) {
        true -> d.colors.successSoft to d.colors.success
        false -> d.colors.dangerSoft to d.colors.danger
        null -> d.colors.accentSoft to d.colors.accent
    }
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(background).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ThemeText(title, d.type.rowTitle, color)
        ThemeText(message, d.type.rowSub, d.colors.text)
    }
}

@Composable
internal fun FormRow(
    label: String, tag: String, modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit,
) {
    val d = AnkioTheme.design
    Row(
        modifier.fillMaxWidth().heightIn(min = 52.dp).testTag(tag).semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ThemeText(label, d.type.body, d.colors.muted, Modifier.width(88.dp))
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically, content = content)
    }
}

@Composable
internal fun InlineField(
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    label: Int,
    modifier: Modifier = Modifier,
    keyboard: KeyboardType = KeyboardType.Text,
    password: Boolean = false,
) {
    val d = AnkioTheme.design
    val fieldName = stringResource(label)
    val style = d.type.body.copy(color = d.colors.text, textAlign = TextAlign.End)
    BasicTextField(
        value = value, onValueChange = onChange, singleLine = true, textStyle = style,
        cursorBrush = SolidColor(d.colors.accent),
        visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        // 视觉变换仅遮盖 EditableText。辅助功能树中的 InputText 同样不能保留原始密钥。
        modifier = modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
            contentDescription = fieldName
            if (password) inputText = AnnotatedString("•".repeat(value.length))
        },
        decorationBox = { inner ->
            Box(contentAlignment = Alignment.CenterEnd) {
                if (value.isEmpty()) ThemeText(placeholder, style, d.colors.muted, maxLines = 1)
                inner()
            }
        },
    )
}

/** 整行可点击，下拉菜单和行内模型选择共用同一套锚点。 */
@Composable
internal fun PopupValue(
    label: String,
    tag: String,
    value: String,
    options: List<String>,
    onValueChange: (String) -> Unit,
    onExpandRequest: () -> Unit = {},
) {
    val d = AnkioTheme.design
    var expanded by remember { mutableStateOf(false) }
    ChoicePopup(expanded, options, onValueChange, { expanded = false }) {
        FormRow(label, tag, Modifier.clickable { onExpandRequest(); expanded = true }) {
            ThemeText(value, d.type.body, d.colors.text, Modifier.weight(1f, fill = false),
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            ThemeIcon(Icons.Filled.ExpandMore, null, Modifier.size(20.dp), tint = d.colors.muted)
        }
    }
}

@Composable
private fun ChoicePopup(
    expanded: Boolean, options: List<String>, onSelect: (String) -> Unit,
    dismiss: () -> Unit, anchor: @Composable () -> Unit,
) {
    var anchorHeightPx by remember { mutableStateOf(0) }
    Box(Modifier.onGloballyPositioned { anchorHeightPx = it.size.height }) {
        anchor()
        ThemeSuperListPopup(
            show = expanded,
            onDismissRequest = dismiss,
            offset = IntOffset(0, anchorHeightPx),
            maxHeight = 300.dp,
            minWidth = 200.dp,
        ) {
            ThemeListPopupColumn {
                options.forEach { option ->
                    ThemeListPopupItem(text = option, onClick = { dismiss(); onSelect(option) })
                }
            }
        }
    }
}
