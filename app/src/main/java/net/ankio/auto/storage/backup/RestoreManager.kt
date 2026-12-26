/*
 * Copyright (C) 2024 ankio(ankio@ankio.net)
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

package net.ankio.auto.storage.backup

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.exceptions.RestoreBackupException
import net.ankio.auto.http.RequestsUtils
import net.ankio.auto.ui.activity.HomeActivity
import net.ankio.auto.ui.utils.LoadingUtils
import java.io.File

class RestoreManager(private val context: Context) {
    suspend fun restoreFromLocal(uri: Uri, recoveryCode: String? = null): BackupResult<Unit> = restore(context, R.string.restore_preparing, recoveryCode) { file ->
        val input = context.contentResolver.openInputStream(uri)
            ?: throw RestoreBackupException(context.getString(R.string.restore_error_open_file))
        input.use { source -> file.outputStream().use { source.copyTo(it) } }
    }

    suspend fun restoreFromWebDAV(activity: HomeActivity, filename: String, recoveryCode: String? = null): BackupResult<Unit> =
        restore(activity, R.string.restore_webdav, recoveryCode) { file ->
            WebDAVManager().download(filename, file).getOrThrow()
        }

    private suspend fun restore(
        host: Context, title: Int, recoveryCode: String?, copy: suspend (File) -> Unit
    ): BackupResult<Unit> = try {
        BackupGate.run(context) { workspace ->
            val loadingUtils = withContext(Dispatchers.Main.immediate) {
                runCatching { LoadingUtils(host) }.getOrNull()
            }
            val target = File(workspace, "restore.pk")
            try {
                loadingUtils?.show(title)
                copy(target)
                BackupFileManager(context).unpack(workspace, target, loadingUtils, recoveryCode)
                BackupResult.Success(Unit)
            } finally {
                target.delete()
                if (!BackupGate.closed) loadingUtils?.close()
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: RestoreBackupException) {
        BackupResult.Failure(e.message.orEmpty())
    } catch (e: RequestsUtils.HttpException) {
        val key = if (e.code == 401 || e.code == 403) R.string.webdav_error_auth else R.string.webdav_error_server_error
        BackupResult.Failure(context.getString(key, e.code))
    } catch (_: Exception) {
        BackupResult.Failure(context.getString(R.string.restore_archive_failed))
    }
}
