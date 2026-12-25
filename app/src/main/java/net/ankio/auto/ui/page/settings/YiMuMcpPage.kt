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
import net.ankio.auto.ui.screen.prefs.PrefSection
import net.ankio.auto.ui.screen.prefs.PrefsController
import net.ankio.auto.ui.screen.prefs.SwitchPref
import net.ankio.auto.ui.screen.prefs.TextPref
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
    private var confirmSync by mutableStateOf(false)
    private var busy = false
    private var probeResult: String? = null
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) perform(importing = true) {
            val resolver = requireContext().contentResolver
            val stats = withContext(Dispatchers.IO) {
                requireNotNull(resolver.openInputStream(uri)).use { YiMuMcpAPI.importFile(it) }
            }
            ToastUtils.info(getString(R.string.yimu_import_ok, stats.inserted, stats.updated, stats.skipped))
        }
    }

    private fun perform(importing: Boolean = false, task: suspend () -> Unit) {
        if (busy) return
        busy = true
        controller.invalidate()
        lifecycleScope.launch {
            try {
                task()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ToastUtils.error(if (importing) R.string.yimu_import_error else mcpError(e))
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
        PrefManager.yimuMcpUrl = address
        if (token != null) PrefManager.yimuMcpToken = token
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

    private fun probe() = perform {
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

    private fun sync() = perform {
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
        if (confirmSync) {
            ConfirmSheet(getString(R.string.yimu_sync), getString(R.string.yimu_sync_note),
                onConfirm = { confirmSync = false; sync() }, onDismiss = { confirmSync = false })
        }
    }

    override fun createController(): PrefsController {
        val available = { !busy }
        val icon = R.drawable.ic_sync
        return PrefsController(listOf(
            PrefSection(R.string.yimu_connection, listOf(
                SwitchPref("enabled", icon, R.string.yimu_enabled, R.string.yimu_enabled_note,
                    { PrefManager.yimuMcpEnabled }, { PrefManager.yimuMcpEnabled = it; probeResult = null }, available),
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
            )),
            PrefSection(R.string.yimu_routing, listOf(
                SwitchPref("silent", icon, R.string.yimu_silent, null,
                    { PrefManager.yimuMcpSilentWrite }, { PrefManager.yimuMcpSilentWrite = it }, available),
                SwitchPref("fallback", icon, R.string.yimu_fallback, R.string.yimu_fallback_note,
                    { PrefManager.yimuMcpFallbackUri }, { PrefManager.yimuMcpFallbackUri = it }, available),
                TextPref("refundCategory", R.drawable.ic_book, R.string.yimu_refund_category,
                    { PrefManager.yimuMcpRefundCategory }, { PrefManager.yimuMcpRefundCategory },
                    { PrefManager.yimuMcpRefundCategory = it.trim().ifBlank { "退款" }; true }),
                TextPref("refundTag", R.drawable.ic_book, R.string.yimu_refund_tag,
                    { PrefManager.yimuMcpRefundTag }, { PrefManager.yimuMcpRefundTag },
                    { PrefManager.yimuMcpRefundTag = it.trim().ifBlank { "退款" }; true }),
            )),
            PrefSection(R.string.yimu_operations, listOf(
                ClickPref("probe", icon, R.string.yimu_probe, { if (busy) it.getString(R.string.loading) else probeResult },
                    ::probe, available),
                ClickPref("sync", icon, R.string.yimu_sync, { it.getString(R.string.yimu_sync_note) },
                    { confirmSync = true }, available),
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
