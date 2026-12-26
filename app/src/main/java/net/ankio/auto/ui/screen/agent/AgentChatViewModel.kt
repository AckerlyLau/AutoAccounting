package net.ankio.auto.ui.screen.agent

import java.util.concurrent.atomic.AtomicLong

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.ui.page.settings.AgentSettings
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.agent.AgentEvent
import org.ezbook.server.agent.AgentLoop
import org.ezbook.server.agent.AgentToolRegistry
import org.ezbook.server.agent.AppliedChanges
import org.ezbook.server.agent.ConversationPair
import org.ezbook.server.agent.RuleChangeExecutor
import org.ezbook.server.agent.RuleChangePlan
import org.ezbook.server.db.model.RuleChangeAuditModel

internal class ChatTurn(val question: String) {
    private companion object { val ids = AtomicLong() }
    val id = ids.incrementAndGet()
    var text by mutableStateOf("")
    var thinking by mutableStateOf("")
    var tool by mutableStateOf("")
    var error by mutableStateOf(0)
    var plan by mutableStateOf<RuleChangePlan?>(null)
    var selected by mutableStateOf(emptySet<Int>())
    var applied by mutableStateOf<AppliedChanges?>(null)
    var undone by mutableStateOf(false)
    var corrected by mutableStateOf<Int?>(null)
}

internal class AgentChatViewModel : ViewModel() {
    val turns = mutableStateListOf<ChatTurn>()
    var input by mutableStateOf("")
    var running by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set
    var model by mutableStateOf("")
        private set
    var custom by mutableStateOf(false)
        private set
    var audits by mutableStateOf<List<RuleChangeAuditModel>?>(null)
        private set
    var hasMore by mutableStateOf(false)
        private set
    private val executor by lazy { RuleChangeExecutor() }
    private var generation: Job? = null
    private var initialized = false

    suspend fun refresh(initial: String) {
        if (!initialized) {
            input = initial
            initialized = true
        }
        val profile = AgentSettings.client().profile
        custom = profile.custom
        model = profile.model
    }

    fun stop() {
        // 上游流关闭并完成取消后，才允许新一轮发送。
        generation?.cancel()
    }

    fun clear() {
        stop()
        turns.clear()
        input = ""
    }

    fun send() {
        if (input.isBlank() || running || saving) return
        val previous = turns.takeLast(6).mapNotNull { turn ->
            val reply = turn.text.ifBlank { turn.plan?.summary.orEmpty() }
            if (reply.isBlank()) null else ConversationPair(turn.question, reply)
        }
        val turn = ChatTurn(input.trim())
        input = ""
        if (turns.size >= 40) turns.removeAt(0)
        turns += turn
        running = true
        generation = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val loop = AgentLoop(AgentSettings.client(), AgentToolRegistry(yimuConfig = PrefManager::yimuConfig))
                var previewStart: Int? = null
                loop.run(turn.question, previous).flowOn(Dispatchers.IO).collect { event ->
                    when (event) {
                        is AgentEvent.PreviewDelta -> {
                            turn.tool = ""
                            if (previewStart == null) previewStart = turn.text.length
                            turn.text += event.text
                        }
                        is AgentEvent.TextDelta -> {
                            turn.tool = ""
                            val prefix = previewStart?.let { turn.text.take(it) } ?: turn.text
                            turn.text = prefix + event.text
                            previewStart = null
                        }
                        is AgentEvent.ThinkingDelta -> turn.thinking += event.text
                        is AgentEvent.ToolRunning -> turn.tool = event.name
                        is AgentEvent.PlanReady -> {
                            turn.plan = event.plan
                            turn.selected = event.plan.changes.map { it.id }.toSet()
                        }
                        is AgentEvent.Failed -> turn.error = if (event.safeMessage == "limit") R.string.agent_limit
                            else R.string.agent_connection_error
                        AgentEvent.Finished -> Unit
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                turn.error = R.string.agent_connection_error
            } finally {
                turn.tool = ""
                generation = null
                running = false
            }
        }
        generation?.start()
    }

    private fun transaction(block: suspend () -> Unit) {
        if (saving || running) return
        saving = true
        viewModelScope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { ToastUtils.warn(R.string.agent_conflict) }
            finally { saving = false }
        }
    }

    fun apply(turn: ChatTurn) {
        val plan = turn.plan ?: return
        if (turn.applied != null || turn.selected.isEmpty()) return
        val chosen = turn.selected
        transaction {
            turn.applied = withContext(Dispatchers.IO) { executor.apply(plan, chosen) }
        }
    }

    fun rollback(id: Long) = transaction {
        executor.rollback(id)
        turns.filter { it.applied?.auditId == id }.forEach { it.undone = true }
        audits = audits?.map { if (it.id == id) it.copy(undone = true) else it }
    }

    fun history(more: Boolean = false) = transaction {
        val existing = if (more) audits.orEmpty() else emptyList()
        val page = executor.history(existing.size, 51)
        hasMore = page.size > 50
        audits = existing + page.take(50)
    }

    fun details(row: RuleChangeAuditModel) = runCatching { executor.details(row) }.getOrDefault(emptyList())

    fun closeHistory() { audits = null }

    fun correct(turn: ChatTurn) {
        val applied = turn.applied ?: return
        if (!PrefManager.usesYiMuLedger() || turn.undone || applied.corrections.isEmpty()) return
        transaction {
            try {
                val result = withContext(Dispatchers.IO) { executor.correctHistory(applied, PrefManager.yimuConfig()) }
                turn.corrected = (turn.corrected ?: 0) + result.updated
                turn.applied = result.remaining
                if (result.remaining.corrections.isNotEmpty()) ToastUtils.warn(R.string.agent_history_failure)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ToastUtils.warn(R.string.agent_history_failure)
            }
        }
    }
}
