package net.ankio.auto.storage.backup

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.nio.file.Files

/** One job owns its workspace through upload/restore and cleanup, including automatic backups. */
internal object BackupGate {
    private val mutex = Mutex()
    @Volatile var closed = false

    suspend fun <T> run(context: Context, action: suspend (File) -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            check(!closed)
            val dir = Files.createTempDirectory(context.cacheDir.toPath(), "backup-").toFile()
            try {
                action(dir)
            } finally {
                dir.deleteRecursively()
            }
        }
    }
}

private val suffix = Regex("""_(\d+)\.pk$""")
internal val backupOrder = compareBy<String> {
    suffix.find(it)?.groupValues?.get(1)?.toLongOrNull()
}.thenBy { it }

internal fun validWebDAVUrl(raw: String): Boolean {
    val url = raw.trim()
    if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) return false
    val parsed = url.toHttpUrlOrNull() ?: return false
    return parsed.username.isEmpty() && parsed.password.isEmpty() && parsed.query == null && parsed.fragment == null
}
