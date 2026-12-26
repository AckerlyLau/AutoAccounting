package org.ezbook.server.log

import java.net.URLDecoder

private val jsonEscape = Regex("""\\(?:u([0-9a-fA-F]{4})|(["\\/bfnrt]))""")
private val percentEscape = Regex("""(?:%[0-9a-fA-F]{2})++""")

private fun unescapeJson(match: MatchResult): String {
    val (unicode, literal) = match.destructured
    if (unicode.isNotEmpty()) return unicode.toInt(16).toChar().toString()
    return when (literal) {
        "b" -> "\b"
        "f" -> "\u000c"
        "n" -> "\n"
        "r" -> "\r"
        "t" -> "\t"
        else -> literal
    }
}

/** 仅用于敏感字段检测。保留每一步的字面量，不向日志或审计返回解码后的值。 */
fun containsSensitiveText(value: String, matches: (String) -> Boolean): Boolean {
    if (matches(value)) return true
    if ('\\' !in value && '%' !in value && '+' !in value) return false

    val pending = ArrayDeque<String>()
    val seen = hashSetOf(value)
    pending.add(value)
    fun inspect(text: String): Boolean {
        if (!seen.add(text)) return false
        if (seen.size > 16 || matches(text)) return true
        pending.addLast(text)
        return false
    }

    // JSON 字符串中的 %20、URL 中的反斜线都可能是凭据原文。逐层分别解码，
    // 检查所有中间结果。限制深度和分支总量，无法确认安全时遮盖整个字段。
    repeat(5) {
        repeat(pending.size) {
            val text = pending.removeFirst()
            if ('\\' in text && inspect(jsonEscape.replace(text, ::unescapeJson))) return true
            if ('+' in text && inspect(text.replace('+', ' '))) return true
            if ('%' in text && inspect(percentEscape.replace(text) { URLDecoder.decode(it.value, "UTF-8") })) return true
        }
        if (pending.isEmpty()) return false
    }
    return true
}
