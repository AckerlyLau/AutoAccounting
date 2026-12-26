package net.ankio.auto.storage.backup

import android.util.AtomicFile
import android.util.Base64
import net.ankio.auto.autoApp
import net.ankio.auto.storage.LogPrivacy
import java.io.File
import java.security.SecureRandom

/** The recovery code travels separately from the archive. A one-off import never changes this device's key. */
internal object BackupKey {
    const val ARCHIVE_TAG = "autoaccounting-pk-aes-1"
    private val format = Regex("[A-Za-z0-9_-]{32}")
    private var nextImport: String? = null

    @Synchronized
    fun current(): String {
        val store = AtomicFile(File(autoApp.noBackupFilesDir, "backup-key"))
        if (store.baseFile.exists()) {
            val value = store.readFully().decodeToString()
            check(format.matches(value))
            return value.also(LogPrivacy::protect)
        }
        val random = ByteArray(24).also(SecureRandom()::nextBytes)
        val key = Base64.encodeToString(random, Base64.NO_WRAP or Base64.URL_SAFE)
        val stream = store.startWrite()
        try {
            stream.write(key.toByteArray())
            store.finishWrite(stream)
        } catch (e: Exception) {
            store.failWrite(stream)
            throw e
        }
        return key.also(LogPrivacy::protect)
    }

    @Synchronized
    fun useOnce(input: String): Boolean {
        val key = input.trim()
        if (key.isNotEmpty() && !format.matches(key)) return false
        nextImport = key.takeIf { it.isNotEmpty() }?.also(LogPrivacy::protect)
        return true
    }

    @Synchronized
    fun takeImport(): String? = nextImport.also { nextImport = null }
}
