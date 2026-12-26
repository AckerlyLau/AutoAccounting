package org.ezbook.server.log

import java.net.URLDecoder
import java.net.URLEncoder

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

    var text = value
    repeat(2) {
        val original = text
        if ('\\' in text) {
            text = jsonEscape.replace(text, ::unescapeJson)
            if (matches(text)) return true
        }
        if ('%' in text) {
            text = percentEscape.replace(text) { URLDecoder.decode(it.value, "UTF-8") }
            if (matches(text)) return true
        }
        if ('+' in text && matches(text.replace('+', ' '))) return true
        if (original == text) return false
    }
    return false
}

private const val CREDENTIAL = """authorization|[\w-]*(?:token|password|passwd|secret|api[_\s+-]*key)|密码|口令|令牌|密钥"""
private const val BILL = """remark|shop_?(?:name|item)|(?:raw_?)?account(?:_?name\w*)?|body|sms|raw[_-]?text|merchant|备注|商户|账户|短信正文"""
private const val QUOTED = """"(?:[^"\\]++|\\.)*+"|'(?:[^'\\]++|\\.)*+'"""
private val header = Regex("""(?i)\b(?:bearer|basic)[\s+]++[^\s,;，；&"']++""")
private val privateUrl = Regex("""(?i)https?://(?:[^\s/@?#，；]+@|[^\s，；]*[?&](?:$CREDENTIAL|auth|key|pwd|signature)=)[^\s，；]*""")
private val objectValue = Regex("""(?i)(?<![\w-])(?:$CREDENTIAL)["']?\s*[:=：]\s*[\[{]""")
private val credentials = Regex("""(?i)(?<![\w-])(?:$CREDENTIAL)["']?\s*[:=：]\s*+(?:$QUOTED|[^\s,;，；&]++)""")
private val billFields = Regex("""(?is)(?<![\w-])(?:$BILL)["']?\s*[:=：]\s*+(?:$QUOTED|.*?(?=[,;]\s*[\w-]+\s*[:=]|$))""")

/** 优先替换原值，避免字段分隔符切断已登记的凭据。仅诊断日志隐藏账单字段。 */
fun redactSensitiveFields(value: String, diagnostics: Boolean, registered: Collection<String> = emptyList()): String {
    val secrets = registered.filterNot(String::isBlank).distinct().sortedByDescending { it.length }
    val short = secrets.filter { it.length < 6 }.map {
        Regex("""(?<![\p{L}\p{N}_@])${Regex.escape(it)}(?![\p{L}\p{N}_@]|\.[\p{L}\p{N}])""")
    }
    var text = value
    for (secret in secrets) if (secret.length >= 6) {
        text = text.replace(secret, "***").replace(URLEncoder.encode(secret, "UTF-8"), "***")
    }
    for (pattern in short) text = pattern.replace(text, "***")
    if (objectValue.containsMatchIn(text)) return "***"
    text = privateUrl.replace(text, "***")
    text = credentials.replace(header.replace(text, "***"), "***")
    if (diagnostics) {
        if (('\n' in text || '\r' in text) && billFields.containsMatchIn(text)) return "***"
        text = billFields.replace(text, "***")
    }

    // 转义后才显现的敏感字段没有可靠的原文边界，整段遮盖。
    val remaining = containsSensitiveText(text) { decoded ->
        secrets.any { it.length >= 6 && it in decoded } || short.any { it.containsMatchIn(decoded) } ||
            privateUrl.containsMatchIn(decoded) || header.containsMatchIn(decoded) ||
            credentials.containsMatchIn(decoded) || diagnostics && billFields.containsMatchIn(decoded)
    }
    return if (remaining) "***" else text
}
