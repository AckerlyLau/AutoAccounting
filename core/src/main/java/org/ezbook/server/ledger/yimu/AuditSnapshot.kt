package org.ezbook.server.ledger.yimu

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 仅保留撤销镜像和比较标签所需的字段。审计列表不展示请求或服务器自由文本。 */
internal object AuditSnapshot {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "yimu_mcp_mirror_rollback"
    private const val CIPHER = "AES/GCM/NoPadding"
    private const val PREFIX = "***:v1:"
    private val fields = setOf("type", "category", "sub_category", "amount", "time", "account",
        "book", "remark", "is_excluded", "tags")

    private val key: SecretKey by lazy {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        store.getKey(ALIAS, null) as? SecretKey ?: KeyGenerator.getInstance("AES", KEYSTORE).run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    /** Android 测试宿主没有系统密钥库。测试只用当前内存库对应的临时密钥。 */
    @androidx.annotation.VisibleForTesting
    internal var testKey: SecretKey? = null

    fun seal(raw: String, logId: String, billId: String, before: Boolean): String {
        if (raw.isEmpty()) return ""
        return runCatching {
            val data = JsonParser.parseString(raw).asJsonObject
            val selected = JsonObject()
            for ((name, value) in data.entrySet()) {
                if (name == "tags" || before && name in fields) selected.add(name, value)
            }
            if (selected.size() == 0) return "***"
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.ENCRYPT_MODE, testKey ?: key)
            cipher.updateAAD("$logId\u0000$billId\u0000$before".toByteArray())
            PREFIX + Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(selected.toString().toByteArray()))
        }.getOrDefault("***")
    }

    fun open(raw: String, logId: String, billId: String, before: Boolean): JsonObject? = runCatching {
        // 兼容已有 v23 快照。恢复到其他设备时原密钥不可用，但仍可凭原写入编号执行远端撤销。
        val text = if (raw.startsWith(PREFIX)) {
            val encrypted = Base64.getDecoder().decode(raw.removePrefix(PREFIX))
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.DECRYPT_MODE, testKey ?: key, GCMParameterSpec(128, encrypted, 0, 12))
            cipher.updateAAD("$logId\u0000$billId\u0000$before".toByteArray())
            cipher.doFinal(encrypted, 12, encrypted.size - 12).decodeToString()
        } else raw
        JsonParser.parseString(text).asJsonObject
    }.getOrNull()
}
