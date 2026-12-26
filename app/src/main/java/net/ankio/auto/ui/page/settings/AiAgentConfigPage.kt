package net.ankio.auto.ui.page.settings

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.ui.api.PrefsPage
import net.ankio.auto.ui.screen.prefs.ChoicePref
import net.ankio.auto.ui.screen.prefs.ClickPref
import net.ankio.auto.ui.screen.prefs.PrefSection
import net.ankio.auto.ui.screen.prefs.PrefsController
import net.ankio.auto.ui.screen.prefs.SwitchPref
import net.ankio.auto.ui.screen.prefs.TextPref
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.agent.AgentCapabilities
import org.ezbook.server.agent.AgentLlmClient
import org.ezbook.server.agent.AgentOptions
import org.ezbook.server.agent.AgentProfileResolver
import org.ezbook.server.ai.AiManager

internal object AgentSettings {
    private val cache = AgentCapabilities(
        { PrefManager.agentToolsCapabilityCache }, { PrefManager.agentToolsCapabilityCache = it },
    )

    suspend fun client(): AgentLlmClient = with(PrefManager) {
        val options = synchronized(PrefManager) { AgentOptions(agentUseCustomModel, agentApiProvider, agentApiUri, agentApiKey,
            agentApiModel, agentTemperature, agentThinkingEnabled, agentToolMode) }
        AgentLlmClient(AgentProfileResolver.resolve(options), cache)
    }
}

class AiAgentConfigPage : PrefsPage() {
    override val titleRes = R.string.agent_config
    private var busy = false
    private var result = R.string.agent_probe_note

    private fun probe() {
        if (busy) return
        busy = true
        controller.invalidate()
        lifecycleScope.launch {
            try {
                result = if (AgentSettings.client().probe()) R.string.agent_native_ok else R.string.agent_react_ok
                ToastUtils.info(result)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                result = R.string.agent_connection_error
                ToastUtils.warn(result)
            } finally {
                busy = false
                controller.invalidate()
            }
        }
    }

    override fun createController(): PrefsController = with(PrefManager) {
        val icon = R.drawable.ic_ai
        val ready = { !busy }
        val custom = { agentUseCustomModel && !busy }
        fun reset() { result = R.string.agent_probe_note }
        val providers = AiManager.getInstance().getProviderNames()
        PrefsController(listOf(
            PrefSection(R.string.agent_model, listOf(
                SwitchPref("agentCustom", icon, R.string.agent_custom, R.string.agent_custom_note,
                    { agentUseCustomModel }, { agentUseCustomModel = it; reset() }, ready),
                ChoicePref("agentProvider", icon, R.string.ai_provider_hint,
                    { ctx -> providers.map { it to it } + (ctx.getString(R.string.agent_custom_endpoint) to "") },
                    { agentApiProvider }, { provider ->
                        if (provider != agentApiProvider) {
                            agentApiProvider = provider
                            agentApiUri = ""
                            agentApiModel = ""
                            agentApiKey = ""
                            reset()
                        }
                    }, custom, summaryRes = R.string.agent_provider_note),
                TextPref("agentUri", icon, R.string.agent_endpoint,
                    { agentApiUri.ifBlank { it.getString(R.string.agent_endpoint_note) } },
                    { agentApiUri }, { agentApiUri = it.trim(); reset(); true }, enabled = custom),
                TextPref("agentKey", R.drawable.ic_lock, R.string.agent_key,
                    { if (agentApiKey.isNotBlank()) "••••••••" else it.getString(R.string.agent_key_note) },
                    { agentApiKey }, { agentApiKey = it.trim(); reset(); true }, enabled = custom, password = true),
                TextPref("agentModel", icon, R.string.agent_model,
                    { agentApiModel.ifBlank { it.getString(R.string.agent_default_model) } },
                    { agentApiModel }, { agentApiModel = it.trim(); reset(); true }, enabled = custom),
            )),
            PrefSection(R.string.agent_request, listOf(
                TextPref("agentTemp", icon, R.string.agent_temperature, { agentTemperature },
                    { agentTemperature }, {
                        if (it.toDoubleOrNull()?.let { n -> n in 0.0..1.5 } == true) {
                            agentTemperature = it.trim()
                            true
                        } else {
                            ToastUtils.warn(R.string.agent_temperature)
                            false
                        }
                    }, enabled = ready),
                SwitchPref("agentThinking", icon, R.string.agent_thinking, R.string.agent_thinking_note,
                    { agentThinkingEnabled }, { agentThinkingEnabled = it }, ready),
                ChoicePref("agentMode", icon, R.string.agent_mode,
                    { ctx -> listOf(ctx.getString(R.string.agent_auto) to "auto",
                        ctx.getString(R.string.agent_native) to "native", "JSON ReAct" to "react") },
                    { agentToolMode }, { agentToolMode = it }, ready),
                ClickPref("agentProbe", R.drawable.ic_sync, R.string.agent_probe,
                    { it.getString(if (busy) R.string.loading else result) }, ::probe, ready),
            )),
        ))
    }
}
