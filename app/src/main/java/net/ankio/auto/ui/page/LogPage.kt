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

package net.ankio.auto.ui.page

import kotlinx.coroutines.CancellationException

import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.storage.Logger
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.screen.log.LogScreen
import net.ankio.auto.ui.screen.log.LogViewModel
import net.ankio.auto.ui.utils.LoadingUtils
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.SystemUtils
import net.ankio.auto.utils.getAppInfoFromPackageName

/** 日志 —— nav_graph 宿主 */
class LogPage : ComposePage() {

    @Composable
    override fun Content() {
        LogScreen(
            viewModel<LogViewModel>(),
            onBack = ::navigateUp,
            onShare = ::shareLogs,
            onCopy = { SystemUtils.copyToClipboard(it); ToastUtils.info(R.string.copy_command_success) },
            appName = { getAppInfoFromPackageName(it)?.name ?: it },
        )
    }

    private fun shareLogs() {
        val activity = activity ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val loading = LoadingUtils(activity)
            try {
                loading.show(R.string.loading_logs)
                val file = Logger.packageLogs(activity)
                if (this@LogPage.activity !== activity) return@launch
                val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.provider", file)
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/octet-stream"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    putExtra(Intent.EXTRA_SUBJECT, getString(R.string.share_file))
                }
                startActivity(Intent.createChooser(intent, getString(R.string.share_file)))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ToastUtils.error(R.string.share_logs_failed)
            } finally {
                loading.close()
            }
        }
    }
}
