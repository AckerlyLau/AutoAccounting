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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.ui.page.settings.AgentSettings
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.agent.AgentContextManager
import org.ezbook.server.agent.AgentEvent
import org.ezbook.server.agent.AgentLoop
import org.ezbook.server.agent.AgentToolRegistry
import org.ezbook.server.agent.AppliedChanges
import org.ezbook.server.agent.ConversationPair
import org.ezbook.server.agent.RuleChangeExecutor
import org.ezbook.server.agent.RuleChangePlan
import org.ezbook.server.constant.DefaultData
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

    // 只有完整结束的回答进入下轮历史。停止或失败时，部分正文仍可在屏幕上回看。
    var pair by mutableStateOf<ConversationPair?>(null)
        private set

    fun finish() {
        val summary = plan?.summary.orEmpty()
        val answer = when {
            summary.isBlank() || summary == text -> text
            text.isBlank() -> summary
            else -> "$text\n$summary"
        }
        if (error == 0 && answer.isNotBlank()) pair = ConversationPair(question, answer)
    }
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
    var conversationSummary by mutableStateOf("")
        private set
    var compactedCount by mutableStateOf(0)
        private set
    var usedTokens by mutableStateOf(0)
        private set
    var contextLength by mutableStateOf(DefaultData.AGENT_CONTEXT_LENGTH)
        private set
    var usageMeasured by mutableStateOf(false)
        private set
    var compacting by mutableStateOf(false)
        private set
    var compactError by mutableStateOf(0)
        private set
    val canCompact: Boolean
        get() = !running && !saving && turns.count { it.pair != null } - compactedCount >= 2

    private var contextManager = AgentContextManager()
    private val executor by lazy { RuleChangeExecutor() }
    private var generation: Job? = null
    private var initialized = false

    suspend fun refresh(initial: String) {
        if (!initialized) {
            input = initial
            initialized = true
        }
        val profile = AgentSettings.client().profile
        if (custom != profile.custom || model != profile.model || contextLength != profile.contextLength) {
            usageMeasured = false
        }
        custom = profile.custom
        model = profile.model
        contextLength = profile.contextLength
    }

    fun stop() {
        // 上游流关闭并完成取消后，才允许新一轮发送。
        generation?.cancel()
    }

    fun clear() {
        stop()
        turns.clear()
        input = ""
        conversationSummary = ""
        compactedCount = 0
        usedTokens = 0
        usageMeasured = false
        compactError = 0
        contextManager = AgentContextManager()
    }

    fun send() {
        if (input.isBlank() || running || saving) return
        val turn = ChatTurn(input.trim())
        input = ""
        turns += turn
        generate(turn)
    }

    fun compactNow() {
        if (canCompact) generate(null)
    }

    private fun generate(turn: ChatTurn?) {
        // 只在完整问答序列上计数，未完成的气泡不占摘要的轮次，也不重复发送已压缩原文。
        val history = turns.asSequence().mapNotNull { it.pair }.drop(compactedCount).toList()
        compactError = 0
        compacting = turn == null
        running = true
        generation = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val loop = AgentLoop(AgentSettings.client(), AgentToolRegistry(yimuConfig = PrefManager::yimuConfig), contextManager)
                val events = if (turn == null) loop.compact(history, conversationSummary)
                    else loop.run(turn.question, history, conversationSummary)
                var previewStart: Int? = null
                events.flowOn(Dispatchers.IO).collect { event ->
                    ensureActive()
                    when (event) {
                        is AgentEvent.ContextUsage -> {
                            usedTokens = event.usedTokens
                            contextLength = event.contextLength
                            usageMeasured = event.measured
                        }
                        is AgentEvent.ContextCompacted -> {
                            conversationSummary = event.summary
                            compactedCount += event.compactedTurns
                            usedTokens = event.estimatedTokens
                            usageMeasured = false
                        }
                        is AgentEvent.PreviewDelta -> if (turn != null) {
                            turn.tool = ""
                            if (previewStart == null) previewStart = turn.text.length
                            turn.text += event.text
                        }
                        is AgentEvent.TextDelta -> if (turn != null) {
                            turn.tool = ""
                            val prefix = previewStart?.let { turn.text.take(it) } ?: turn.text
                            turn.text = prefix + event.text
                            previewStart = null
                        }
                        is AgentEvent.ThinkingDelta -> if (turn != null) turn.thinking += event.text
                        is AgentEvent.ToolRunning -> turn?.tool = event.name
                        is AgentEvent.PlanReady -> if (turn != null) {
                            turn.plan = event.plan
                            turn.selected = event.plan.changes.map { it.id }.toSet()
                        }
                        is AgentEvent.Failed -> fail(turn, event.safeMessage)
                        AgentEvent.Finished -> turn?.finish()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ensureActive()
                fail(turn)
            } finally {
                turn?.tool = ""
                generation = null
                compacting = false
                running = false
            }
        }
        generation?.start()
    }

    private fun fail(turn: ChatTurn?, code: String = "") {
        val error = when {
            code == "context_overflow" -> R.string.agent_context_overflow
            turn == null -> R.string.agent_compact_failed
            code == "limit" -> R.string.agent_limit
            else -> R.string.agent_connection_error
        }
        if (turn == null) compactError = error else turn.error = error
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
