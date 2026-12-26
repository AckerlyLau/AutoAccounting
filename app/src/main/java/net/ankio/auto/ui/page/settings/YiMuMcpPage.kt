package net.ankio.auto.ui.page.settings

import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.ui.api.PrefsPage
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.auto.ui.screen.prefs.ClickPref
import net.ankio.auto.ui.screen.prefs.ChoicePref
import net.ankio.auto.service.YiMuSyncScheduler
import net.ankio.auto.ui.screen.prefs.PrefSection
import net.ankio.auto.ui.screen.prefs.PrefsController
import net.ankio.auto.ui.screen.prefs.SwitchPref
import net.ankio.auto.ui.screen.prefs.TextPref
import net.ankio.auto.storage.Logger
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.yimu.YiMuMcpConfig

internal fun mcpError(error: Exception, undo: Boolean = false) = when ((error as? McpException)?.kind) {
    McpException.Kind.AUTH -> R.string.yimu_auth
    McpException.Kind.CONNECTION -> R.string.yimu_unavailable
    McpException.Kind.TOOL -> if (undo) R.string.yimu_denied else R.string.yimu_error
    else -> R.string.yimu_error
}

class YiMuMcpPage : PrefsPage() {
    override val titleRes = R.string.yimu_title
    private var localSuggestion by mutableStateOf<String?>(null)
    private var confirmBinding by mutableStateOf(false)
    private var confirmSync by mutableStateOf(false)
    private var pending = 0
    private var busy = false

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch {
            pending = YiMuMcpAPI.pendingReviews().size
            controller.invalidate()
        }
    }

    private fun pull() = perform("pull") {
        val result = withContext(Dispatchers.IO) { YiMuMcpAPI.pullAndReview(PrefManager.yimuConfig(), days = 7) }
        pending = YiMuMcpAPI.pendingReviews().size
        ToastUtils.info(getString(R.string.yimu_pulled, result.newBills.size, pending))
    }

    private fun configureSync() = YiMuSyncScheduler.configure(requireContext())

    private var probeResult: String? = null
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) perform("import") {
            val resolver = requireContext().contentResolver
            val stats = withContext(Dispatchers.IO) {
                requireNotNull(resolver.openInputStream(uri)).use { YiMuMcpAPI.importFile(it) }
            }
            ToastUtils.info(getString(R.string.yimu_import_ok, stats.inserted, stats.updated, stats.skipped))
        }
    }

    private fun perform(action: String, task: suspend () -> Unit) {
        if (busy) return
        busy = true
        controller.invalidate()
        lifecycleScope.launch {
            try {
                task()
                Logger.i("YiMu settings action=$action ok")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w("YiMu settings action=$action failed kind=${(e as? McpException)?.kind ?: "other"}")
                ToastUtils.error(if (action == "import") R.string.yimu_import_error else mcpError(e))
            } finally {
                busy = false
                controller.invalidate()
            }
        }
    }

    private fun updateEndpoint(address: String, token: String? = null): Boolean {
        val suggestion = try {
            YiMuMcpConfig(endpoint = address).suggestedLoopback
        } catch (_: SecurityException) {
            ToastUtils.error(R.string.yimu_invalid)
            return false
        }
        synchronized(PrefManager) {
            PrefManager.yimuMcpUrl = address
            if (token != null) PrefManager.yimuMcpToken = token
        }
        localSuggestion = suggestion
        probeResult = null
        return true
    }

    private fun paste(text: String): Boolean = try {
        val parsed = YiMuMcpAPI.parseConfig(text)
        updateEndpoint(parsed.endpoint, parsed.token)
    } catch (_: Exception) {
        ToastUtils.error(R.string.yimu_invalid)
        false
    }

    private fun probe() = perform("probe") {
        probeResult = null
        val caps = YiMuMcpAPI.probe(PrefManager.yimuConfig())
        val features = buildList {
            if (caps.supportsCatalogSync) add(getString(R.string.yimu_catalog))
            if (caps.supportsBillQuery) add(getString(R.string.yimu_query))
            if (caps.supportsSilentWrite) add(getString(R.string.yimu_write))
            if (caps.supportsRefundUpdate) add(getString(R.string.yimu_refund))
        }
        probeResult = if (features.isEmpty()) getString(R.string.yimu_none)
            else getString(R.string.yimu_probe_ok, features.joinToString(" · "))
    }

    private fun sync() = perform("catalog") {
        val result = YiMuMcpAPI.syncCatalog(PrefManager.yimuConfig())
        PrefManager.defaultBook = result.defaultBook
        ToastUtils.info(getString(R.string.yimu_sync_ok, result.books, result.categories, result.accounts, result.tags))
    }

    @Composable
    override fun Header() {
        localSuggestion?.let { url ->
            ConfirmSheet(
                getString(R.string.yimu_lan), getString(R.string.yimu_lan_note, url),
                onConfirm = { updateEndpoint(url); controller.invalidate() },
                onDismiss = { localSuggestion = null },
            )
        }
        if (confirmBinding) {
            ConfirmSheet(getString(R.string.yimu_confirm_binding), getString(R.string.yimu_binding_note),
                onConfirm = {
                    confirmBinding = false
                    perform("bind") {
                        YiMuMcpAPI.confirmBinding(PrefManager.yimuConfig())
                        ToastUtils.info(R.string.yimu_binding_ok)
                    }
                }, onDismiss = { confirmBinding = false })
        }
        if (confirmSync) {
            ConfirmSheet(getString(R.string.yimu_sync), getString(R.string.yimu_sync_note),
                onConfirm = { confirmSync = false; sync() }, onDismiss = { confirmSync = false })
        }
    }

    override fun createController(): PrefsController {
        val available = { !busy }
        val mcp = { !busy && PrefManager.yimuMcpEnabled }
        val icon = R.drawable.ic_sync
        return PrefsController(listOf(
            PrefSection(R.string.yimu_connection, listOf(
                SwitchPref("enabled", icon, R.string.yimu_enabled, R.string.yimu_enabled_note,
                    { PrefManager.yimuMcpEnabled }, { PrefManager.yimuMcpEnabled = it; probeResult = null; configureSync() }, available),
                TextPref("paste", icon, R.string.yimu_paste, { it.getString(R.string.yimu_paste_note) },
                    { "" }, ::paste, multiLine = true, enabled = available),
                TextPref("endpoint", icon, R.string.yimu_url, { PrefManager.yimuMcpUrl },
                    { PrefManager.yimuMcpUrl }, { updateEndpoint(it.trim()) }, enabled = available),
                TextPref("token", R.drawable.ic_lock, R.string.yimu_token,
                    { (if (PrefManager.yimuMcpToken.isBlank()) "" else "•••••• · ") + it.getString(R.string.yimu_token_note) },
                    { PrefManager.yimuMcpToken }, {
                        PrefManager.yimuMcpToken = it.trim()
                        probeResult = null
                        true
                    }, enabled = available, password = true),
                SwitchPref("loopback", R.drawable.ic_lock, R.string.yimu_loopback, R.string.yimu_loopback_note,
                    { PrefManager.yimuMcpLoopbackOnly }, { PrefManager.yimuMcpLoopbackOnly = it; probeResult = null }, available),
                ClickPref("probe", icon, R.string.yimu_probe, { if (busy) it.getString(R.string.loading) else probeResult },
                    ::probe, mcp),
                ClickPref("bind", icon, R.string.yimu_confirm_binding, { it.getString(R.string.yimu_binding_note) },
                    { confirmBinding = true }, mcp),
            )),
            PrefSection(R.string.yimu_routing, listOf(
                SwitchPref("silent", icon, R.string.yimu_silent, null,
                    { PrefManager.yimuMcpSilentWrite }, { PrefManager.yimuMcpSilentWrite = it }, mcp),
                SwitchPref("fallback", icon, R.string.yimu_fallback, R.string.yimu_fallback_note,
                    { PrefManager.yimuMcpFallbackUri }, { PrefManager.yimuMcpFallbackUri = it }, mcp),
                ChoicePref("localBillCacheDays", icon, R.string.yimu_cache_days, { ctx ->
                    listOf(7, 30).map { ctx.getString(R.string.yimu_days, it) to it.toString() }
                }, { PrefManager.localBillCacheDays.toString() }, {
                    PrefManager.localBillCacheDays = it.toInt()
                    net.ankio.auto.App.pruneBillCache()
                }, mcp, summaryRes = R.string.yimu_cache_note),
            )),
            PrefSection(R.string.yimu_sentinel, listOf(
                SwitchPref("sentinel", icon, R.string.yimu_sentinel_notice, R.string.yimu_sentinel_note,
                    { PrefManager.yimuSentinelNotify }, { PrefManager.yimuSentinelNotify = it }, mcp),
                SwitchPref("pay", icon, R.string.yimu_sentinel_pay, R.string.yimu_pay_note,
                    { PrefManager.yimuSentinelPayNotify }, { PrefManager.yimuSentinelPayNotify = it }, mcp),
                SwitchPref("open", icon, R.string.yimu_open, null,
                    { PrefManager.yimuSyncOnAppOpen }, { PrefManager.yimuSyncOnAppOpen = it }, mcp),
                SwitchPref("worker", icon, R.string.yimu_work, null,
                    { PrefManager.yimuSyncWorkEnabled }, { PrefManager.yimuSyncWorkEnabled = it; configureSync() }, mcp),
                ChoicePref("hours", icon, R.string.yimu_period, { ctx ->
                    YiMuSyncScheduler.periods.map { ctx.getString(R.string.yimu_hours, it) to it.toString() }
                }, { PrefManager.yimuSyncWorkHours.toString() },
                    { PrefManager.yimuSyncWorkHours = it.toInt(); configureSync() }, { mcp() && PrefManager.yimuSyncWorkEnabled }),
                ChoicePref("mode", icon, R.string.yimu_mode, { ctx -> listOf(
                    ctx.getString(R.string.yimu_suggest) to "suggest", ctx.getString(R.string.yimu_popup) to "popup",
                    ctx.getString(R.string.yimu_auto) to "auto_apply",
                ) }, { PrefManager.yimuReviewMode }, { PrefManager.yimuReviewMode = it }, mcp),
                ClickPref("reviews", R.drawable.ic_history, R.string.yimu_reviews,
                    { it.getString(R.string.yimu_pending_count, pending) }, { appNav().navigate(R.id.yiMuReviewPage) }, mcp),
                ClickPref("pull", icon, R.string.yimu_pull, { it.getString(R.string.yimu_pull_note) }, ::pull, mcp),
            )),
            PrefSection(R.string.yimu_matching, listOf(
                SwitchPref("refundAi", icon, R.string.yimu_refund_ai, R.string.yimu_refund_ai_note,
                    { PrefManager.yimuRefundAiEnabled }, { PrefManager.yimuRefundAiEnabled = it }, mcp),
                ChoicePref("strategy", icon, R.string.yimu_strategy, { ctx -> listOf(
                    ctx.getString(R.string.yimu_strategy_b) to "strategy_b",
                    ctx.getString(R.string.yimu_strategy_a) to "strategy_a",
                ) }, { PrefManager.yimuRefundStrategy }, { PrefManager.yimuRefundStrategy = it }, mcp),
                TextPref("done", icon, R.string.yimu_done_tag, { PrefManager.yimuRefundDoneTag },
                    { PrefManager.yimuRefundDoneTag }, { PrefManager.yimuRefundDoneTag = it.trim().ifBlank { "已退款" }; true }, enabled = mcp),
                TextPref("partial", icon, R.string.yimu_partial_tag, { PrefManager.yimuPartialRefundTag },
                    { PrefManager.yimuPartialRefundTag }, { PrefManager.yimuPartialRefundTag = it.trim().ifBlank { "部分退款" }; true }, enabled = mcp),
                TextPref("refundCategory", R.drawable.ic_book, R.string.yimu_refund_category,
                    { PrefManager.yimuMcpRefundCategory }, { PrefManager.yimuMcpRefundCategory },
                    { PrefManager.yimuMcpRefundCategory = it.trim().ifBlank { "退款" }; true }, enabled = mcp),
                TextPref("refundTag", R.drawable.ic_book, R.string.yimu_refund_tag,
                    { PrefManager.yimuMcpRefundTag }, { PrefManager.yimuMcpRefundTag },
                    { PrefManager.yimuMcpRefundTag = it.trim().ifBlank { "退款" }; true }, enabled = mcp),
            )),
            PrefSection(R.string.yimu_operations, listOf(
                ClickPref("sync", icon, R.string.yimu_sync, { it.getString(R.string.yimu_sync_note) },
                    { confirmSync = true }, mcp),
                ClickPref("import", R.drawable.setting2_icon_backup, R.string.yimu_import,
                    { it.getString(R.string.yimu_import_note) }, {
                        picker.launch(arrayOf("text/csv", "text/plain", "application/vnd.ms-excel",
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "application/octet-stream"))
                    }, available),
                ClickPref("audit", R.drawable.ic_history, R.string.yimu_audit, { null },
                    { appNav().navigate(R.id.mcpAuditPage) }, available),
            )),
        ))
    }
}
