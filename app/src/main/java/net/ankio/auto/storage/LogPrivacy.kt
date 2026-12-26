package net.ankio.auto.storage

import org.ezbook.server.log.containsSensitiveText
import org.ezbook.server.log.credentialForms
import org.ezbook.server.log.redactSensitiveFields
import java.util.Collections
import java.util.IdentityHashMap

/** 日志线程无需读取偏好或打开 MMKV。只对受信的诊断保留完整异常栈。 */
internal object LogPrivacy {
    private val secrets = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()
    private val privateUrl = Regex("""(?i)https?://\S*[@?]\S*""")
    private val encoded = Regex("""\S+""")

    fun clearForTest() = secrets.clear()

    fun protect(slot: String, secret: String) {
        if (secret.isBlank()) secrets.remove(slot) else if (secrets[slot]?.firstOrNull() != secret) {
            secrets[slot] = credentialForms(secret)
        }
    }

    fun clean(text: String): String {
        // 登记值可能跨过字段分隔符。用同一快照合并遮蔽范围后再检查 URL 和表单编码。
        val registered = secrets.values.flatten()
        val fields = redactSensitiveFields(text, diagnostics = true, registered = registered)
        fun sensitive(value: String): Boolean = privateUrl.containsMatchIn(value) ||
            registered.any { secret ->
                if (secret.length >= 6) secret in value
                else Regex("""(?<![\p{L}\p{N}])${Regex.escape(secret)}(?![\p{L}\p{N}])""").containsMatchIn(value)
            }
        val safe = privateUrl.replace(encoded.replace(fields) { match ->
            if (match.value.none { it == '%' || it == '\\' || it == '+' }) return@replace match.value
            if (containsSensitiveText(match.value, ::sensitive)) "***" else match.value
        }, "***")
        if (safe != text && ('\n' in text || '\r' in text)) return safe.lineSequence().first() + " ***"
        return if (containsSensitiveText(safe, ::sensitive)) "***" else safe
    }

    fun trace(error: Throwable): String {
        // 遇到敏感异常时只从 Throwable 的结构化字段重建，不把正文中的换行当作栈帧。
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        return buildString {
            var current: Throwable? = error
            while (current != null && seen.add(current)) {
                if (current !== error) append("Caused by: ")
                append(current.javaClass.name)
                current.message?.let { append(": ").append(clean(it)) }
                appendLine()
                current.stackTrace.forEach { appendLine("\tat $it") }
                current = current.cause
            }
        }
    }
}
