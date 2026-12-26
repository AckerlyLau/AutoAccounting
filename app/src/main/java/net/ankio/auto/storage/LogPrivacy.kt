package net.ankio.auto.storage

import org.ezbook.server.log.containsSensitiveText
import java.util.Collections
import java.util.IdentityHashMap

/** 日志线程无需读取偏好或打开 MMKV。只对受信的诊断保留完整异常栈。 */
internal object LogPrivacy {
    private val secrets = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val sensitive = Regex(
        """(?i)\b(?:authorization|bearer|[\w-]*(?:token|password|api[\s_-]*key)|remark|shopName|shopItem|accountName\w*|account|body|sms|raw[_-]?text|merchant|rawAccountName\w*|shop_item|shop_name|account_name\w*)\b\s*["']?\s*[:= ]|https?://\S+[@?]|(?:备注|商户|密码|账户|短信正文)[：:]"""
    )

    fun protect(secret: String) {
        if (secret.isNotBlank()) secrets.add(secret)
    }

    // 一条正文可能跨行或经过多次序列化。仅逐行处理会留下后续行或密钥片段。
    private fun isSensitive(text: String) = containsSensitiveText(text) { field ->
        sensitive.containsMatchIn(field) || secrets.any { key ->
            if (key.length >= 3) field.contains(key) else field.indices.any { index ->
                field.startsWith(key, index) &&
                    field.getOrNull(index - 1)?.isLetterOrDigit() != true &&
                    field.getOrNull(index + key.length)?.isLetterOrDigit() != true
            }
        }
    }

    fun clean(text: String): String = if (isSensitive(text)) "***" else text

    fun trace(error: Throwable): String {
        val stack = error.stackTraceToString()
        if (!isSensitive(stack)) return stack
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
