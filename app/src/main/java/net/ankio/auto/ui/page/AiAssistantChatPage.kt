package net.ankio.auto.ui.page

import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import net.ankio.auto.R
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.screen.agent.AgentChatScreen
import net.ankio.auto.ui.screen.agent.AgentChatViewModel
import net.ankio.auto.ui.screen.mapping.MappingTab

class AiAssistantChatPage(private val asTab: Boolean = false) : ComposePage() {
    private var tick by mutableIntStateOf(0)

    override fun onResume() {
        super.onResume()
        tick++
    }

    @Composable
    override fun Content() {
        val vm = if (asTab) {
            viewModel<AgentChatViewModel>(viewModelStoreOwner = requireActivity(), key = "ai_tab")
        } else {
            viewModel<AgentChatViewModel>()
        }
        LaunchedEffect(tick) {
            val tab = MappingTab.entries.firstOrNull { it.name == arguments?.getString("mapping") }
            vm.refresh(if (tab == null) "" else getString(R.string.agent_mapping_prompt, getString(tab.title)))
        }
        AgentChatScreen(vm, if (asTab) null else ::navigateUp) { appNav().navigate(R.id.aiConfigPage) }
    }

    companion object {
        fun args(tab: MappingTab) = Bundle().apply { putString("mapping", tab.name) }
    }
}
