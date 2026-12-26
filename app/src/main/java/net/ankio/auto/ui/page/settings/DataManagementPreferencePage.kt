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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CancellationException
import net.ankio.auto.storage.backup.BackupGate
import net.ankio.auto.storage.backup.BackupKey
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCard
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeText
import android.content.Intent
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.autoApp
import net.ankio.auto.export.BillExportFailure
import net.ankio.auto.export.BillExportScheduler
import net.ankio.auto.export.BillExporter
import net.ankio.auto.storage.backup.BackupManager
import net.ankio.auto.storage.backup.BackupResult
import net.ankio.auto.storage.backup.RestoreManager
import net.ankio.auto.storage.backup.WebDAVManager
import net.ankio.auto.ui.activity.HomeActivity
import net.ankio.auto.ui.api.PrefsPage
import net.ankio.auto.ui.screen.prefs.DataManagementPrefs
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.DefaultData
import java.time.LocalDate
import java.time.ZoneId

/** 数据管理设置：备份/恢复/WebDAV/账单导出 */
class DataManagementPreferencePage : PrefsPage() {
    override val titleRes = R.string.setting_title_data_management

    private val backupManager by lazy { BackupManager(requireContext()) }
    private val restoreManager by lazy { RestoreManager(requireContext()) }
    private var isBackupTriggered = false
    private var exportTesting = false

    private fun launchUi(block: suspend CoroutineScope.() -> Unit) = viewLifecycleOwner.lifecycleScope.launch(block = block)

    private fun toast(result: BackupResult<*>, okRes: Int) {
        if (BackupGate.closed) return
        when (result) {
            is BackupResult.Success<*> -> ToastUtils.info(autoApp.getString(okRes))
            is BackupResult.Failure -> ToastUtils.error(result.message)
        }
        // 备份完成后立即刷新头部「上次备份」状态
        controller.invalidate()
    }

    private var recoveryCode: String? = null
    private fun consumeCode() = recoveryCode.also { recoveryCode = null }

    private val restoreFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val code = consumeCode()
        uri?.let { launchUi { toast(restoreManager.restoreFromLocal(it, code), R.string.restore_success) } }
    }

    private val backupFolderLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri ?: return@registerForActivityResult
        saveBackupPath(uri)
        controller.invalidate()
        if (isBackupTriggered) {
            isBackupTriggered = false
            launchUi { toast(backupManager.createLocalBackup(), R.string.backup_success) }
        }
    }

    private val showCode = mutableStateOf(false)

    private val effects = object : DataManagementPrefs.Effects {
        override val exportTesting get() = this@DataManagementPreferencePage.exportTesting
        override fun prepareRecovery(code: String) { recoveryCode = code }
        override fun showRecoveryCode() { showCode.value = true }
        override fun backupLocal() {
            if (PrefManager.localBackupPath.isEmpty() || !hasAccessPermission()) {
                isBackupTriggered = true
                backupFolderLauncher.launch(null)
            } else launchUi { toast(backupManager.createLocalBackup(), R.string.backup_success) }
        }
        override fun restoreLocal() = restoreFileLauncher.launch(arrayOf("*/*"))
        override fun pickBackupFolder() = backupFolderLauncher.launch(null)
        override fun backupWebdav() {
            if (!DataManagementPrefs.isWebdavConfigured(DataManagementPrefs.store())) {
                ToastUtils.error(autoApp.getString(R.string.setting_webdav_config_incomplete)); return
            }
            launchUi { toast(backupManager.createWebDAVBackup(), R.string.backup_success) }
        }
        override fun restoreWebdav() {
            if (!DataManagementPrefs.isWebdavConfigured(DataManagementPrefs.store())) {
                ToastUtils.error(autoApp.getString(R.string.setting_webdav_config_incomplete)); return
            }
            val host = activity as? HomeActivity ?: return
            val manager = restoreManager
            val code = consumeCode()
            launchUi {
                try {
                    val list = WebDAVManager().listLatest()
                    val latest = list.getOrNull()
                    when {
                        list.isFailure -> {
                            ToastUtils.error(DataManagementPrefs.webdavErrorMessage(autoApp, list.exceptionOrNull()))
                        }
                        latest != null -> toast(manager.restoreFromWebDAV(host, latest, code), R.string.restore_success)
                        else -> ToastUtils.error(autoApp.getString(R.string.backup_not_found))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ToastUtils.error(DataManagementPrefs.webdavErrorMessage(autoApp, e))
                }
            }
        }
        override fun testExport() {
            this@DataManagementPreferencePage.exportTesting = true
            controller.invalidate()
            launchUi {
                try {
                    BillExporter.exportDay(LocalDate.now(ZoneId.of("Asia/Shanghai"))).fold(
                        onSuccess = { ToastUtils.info(autoApp.getString(R.string.setting_bill_export_test_success, it.pulled, it.posted)) },
                        onFailure = {
                            val kind = (it as? BillExportFailure)?.kind ?: autoApp.getString(R.string.unknown_error)
                            ToastUtils.error(autoApp.getString(R.string.setting_bill_export_test_failed, kind))
                        },
                    )
                } finally {
                    this@DataManagementPreferencePage.exportTesting = false
                    controller.invalidate()
                }
            }
        }
        override fun exportToggled() = BillExportScheduler.configure(autoApp)
        override fun keepCountUpdated(count: Int) = ToastUtils.info(autoApp.getString(R.string.setting_backup_keep_count_updated, count))
    }

    @androidx.compose.runtime.Composable
    override fun Header() {
        if (showCode.value) {
            Dialog(
                onDismissRequest = { showCode.value = false },
                properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
            ) {
                ThemeCard {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        val design = AnkioTheme.design
                        ThemeText(stringResource(R.string.backup_key_info), design.type.rowSub, design.colors.muted)
                        val key = androidx.compose.runtime.remember { BackupKey.current() }
                        androidx.compose.foundation.text.selection.SelectionContainer {
                            ThemeText(key, design.type.body, design.colors.text)
                        }
                        ThemePrimaryButton(onClick = {
                            val clip = android.content.ClipData.newPlainText("Recovery code", key)
                            clip.description.extras = android.os.PersistableBundle().apply {
                                putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                            }
                            autoApp.getSystemService(android.content.ClipboardManager::class.java)?.setPrimaryClip(clip)
                        }, text = stringResource(R.string.backup_copy_code))
                        ThemePrimaryButton(onClick = { showCode.value = false }, text = stringResource(R.string.sure_msg))
                    }
                }
            }
        }
        controller.version // 备份后刷新
        net.ankio.auto.ui.screen.prefs.BackupStatusCard(
            PrefManager.lastBackupTime, PrefManager.useWebdav,
            onLocal = effects::backupLocal,
            onNow = { if (PrefManager.useWebdav) effects.backupWebdav() else effects.backupLocal() },
        )
    }

    override fun createController() = DataManagementPrefs.controller(DataManagementPrefs.store(), effects)

    private fun saveBackupPath(uri: Uri) {
        PrefManager.localBackupPath = uri.toString()
        requireContext().contentResolver.takePersistableUriPermission(
            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }

    private fun hasAccessPermission(): Boolean {
        val target = PrefManager.localBackupPath.ifEmpty { DefaultData.LOCAL_BACKUP_PATH }.toUri()
        return requireContext().contentResolver.persistedUriPermissions.any {
            it.uri == target && it.isReadPermission && it.isWritePermission
        }
    }
}
