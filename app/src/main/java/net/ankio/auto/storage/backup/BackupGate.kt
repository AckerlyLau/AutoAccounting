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

private val backupFile = Regex("""backup_[A-Za-z0-9._-]+\(\d+\)_(\d{10,16})\.pk""")
private fun backupTime(name: String) =
    backupFile.matchEntire(name)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0 }

internal fun isBackup(name: String) = backupTime(name) != null
internal val backupOrder = compareBy<String>(::backupTime).thenBy { it }

internal fun validWebDAVUrl(raw: String): Boolean {
    val url = raw.trim()
    val parsed = url.toHttpUrlOrNull() ?: return false
    if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty() ||
        parsed.query != null || parsed.fragment != null) return false
    if (parsed.isHttps) return url.startsWith("https://", true)
    if (!url.startsWith("http://", true)) return false
    val host = parsed.host
    if (host == "localhost" || host == "::1") return true
    // Literal addresses only. Never grant a cleartext exception based on a DNS answer.
    if (':' in host) return host.substringBefore(':').toIntOrNull(16) in 0xfc00..0xfdff
    val parts = host.split('.')
    if (parts.size != 4) return false
    val octets = parts.map { part ->
        part.toIntOrNull()?.takeIf { it in 0..255 && it.toString() == part } ?: return false
    }
    return octets[0] == 127 || octets[0] == 10 ||
        (octets[0] == 192 && octets[1] == 168) ||
        (octets[0] == 172 && octets[1] in 16..31)
}
