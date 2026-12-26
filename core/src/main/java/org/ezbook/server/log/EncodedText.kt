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

    var text = value
    repeat(3) {
        val original = text
        if ('\\' in text) {
            text = jsonEscape.replace(text, ::unescapeJson)
            if (matches(text)) return true
        }
        if ('%' in text) {
            text = percentEscape.replace(text) { URLDecoder.decode(it.value, "UTF-8") }
            if (matches(text)) return true
        }
        if ('+' in text) {
            text = text.replace('+', ' ')
            if (matches(text)) return true
        }
        if (original == text) return false
    }
    return false
}

/** 对少量已知凭据预计算传输格式，避免对整段日志尝试各种解码排列。 */
fun credentialForms(secret: String): Set<String> = buildSet {
    if (secret.isBlank()) return@buildSet
    add(secret)
    if (secret.length < 6) return@buildSet
    val quoted = com.google.gson.Gson().toJson(secret).drop(1).dropLast(1)
    val form = java.net.URLEncoder.encode(secret, "UTF-8")
    for (raw in listOf(secret, quoted, form, percentEscape.replace(quoted) { URLDecoder.decode(it.value, "UTF-8") })) {
        // 表单解码可能只改写 +，而同一字段还保留了原样的 JSON 转义。
        add(raw.replace('+', ' '))
        containsSensitiveText(raw) {
            if (it.length >= 6 && it.isNotBlank()) add(it)
            false
        }
    }
}

private const val CREDENTIALS =
    """(?<![\w-])(?:authorization|[\w-]*(?:token|password|passwd|secret|api[_\s+-]*key))(?![\w-])|密码|口令|令牌|密钥"""
private const val BILL_FIELDS =
    """(?<![\w-])(?:remark|shop_?(?:name|item)|(?:raw_?)?account(?:_?name\w*)?|body|sms|raw[_-]?text|merchant)(?![\w-])|备注|商户|账户|短信正文"""

private fun fields(names: String) = Regex(
    """(?i)(?:(?:$names)["']?[\s+]*[:=：][\s+]*+(?:(?:basic|bearer)[\s+]++)?|(?<![\w-])(?:basic|bearer)[\s+]++)"""
)
private val credentialFields = fields(CREDENTIALS)
private val diagnosticFields = fields("$CREDENTIALS|$BILL_FIELDS")

private fun String.quotedEnd(start: Int): Int {
    var i = start + 1
    while (i < length) {
        when (this[i++]) {
            this[start] -> break
            '\\' -> if (i < length) i++
        }
    }
    return i
}

/** 只在字段值开头解析结构。对象/数组内的分隔符和转义引号都属于值，不能截掉后半段。 */
private fun String.containerEnd(start: Int): Int? {
    var depth = 0
    var i = start
    while (i < length) {
        when (this[i]) {
            '{', '[' -> depth++
            '}', ']' -> if (--depth == 0) return i + 1
            '"', '\'' -> {
                i = quotedEnd(i)
                continue
            }
        }
        i++
    }
    return null
}

// 每次只读一个 UTF-8 码点，使相邻的 %HH（包括字段两侧的普通文本）可独立定位。
private val encodedPoint = Regex("""(?i)%(?:f[0-4](?:%[89ab][0-9a-f]){3}|e[0-9a-f](?:%[89ab][0-9a-f]){2}|[cd][0-9a-f]%[89ab][0-9a-f]|[0-9a-f]{2})""")

/**
 * 先识别完整字段，再由调用者处理已登记的秘密和 URL。各层只提供原文坐标，
 * 不输出解码文本，也不在嵌套 JSON 的转义引号或空格处拆词。
 */
fun redactSensitiveFields(value: String, diagnostics: Boolean): String =
    redactSensitiveFields(value, diagnostics, emptyList())

fun redactSensitiveFields(value: String, diagnostics: Boolean, registered: Collection<String>): String {
    val pattern = if (diagnostics) diagnosticFields else credentialFields
    var text = value
    var offsets: IntArray? = null
    var hidden: BooleanArray? = null

    fun hide(start: Int, end: Int) {
        val mask = hidden ?: BooleanArray(value.length).also { hidden = it }
        mask.fill(true, offsets?.get(start) ?: start, offsets?.get(end) ?: end)
    }

    fun scan() {
        // 登记值可能跨过 Bearer 的空白或字段分号。所有遮蔽范围取并集后才修改原文。
        for (secret in registered) {
            if (secret.isBlank()) continue
            var at = text.indexOf(secret)
            while (at >= 0) {
                val end = at + secret.length
                val left = text.getOrNull(at - 1)
                val right = text.getOrNull(end)
                if (left == right && (left == '"' || left == '\'')) {
                    // 整值是被序列化的登记凭据，连同原有的引号（或 %22）一起遮盖。
                    hide(at - 1, end + 1)
                } else if (secret.length >= 6 || left?.isLetterOrDigit() != true && right?.isLetterOrDigit() != true) {
                    hide(at, end)
                }
                at = text.indexOf(secret, at + 1)
            }
        }
        var start = 0
        var covered = 0
        var unclosed = false
        while (start < text.length) {
            val field = pattern.find(text, start) ?: break
            val from = field.range.last + 1
            val whole = when (text.getOrNull(from)) {
                '"', '\'' -> text.quotedEnd(from)
                '{', '[' -> if (unclosed) null else text.containerEnd(from).also { unclosed = it == null }
                else -> null
            }
            // 普通文本可包含另一个字段，如 body=message {"password":"a,b"}。
            // 从值起点继续找字段，完整引号或容器才可跳过。已扫描的普通区间不重复扫描或填充。
            start = whole ?: from
            var end = whole ?: maxOf(from, covered)
            if (whole == null) {
                val auth = field.value.trimEnd(' ', '+', '\t').let {
                    it.endsWith("bearer", true) || it.endsWith("basic", true)
                }
                while (end < text.length && text[end] !in ",;，；\r\n" &&
                    (diagnostics && !auth || !text[end].isWhitespace() && text[end] != '&')) end++
            }
            if (end > covered) {
                hide(maxOf(field.range.first, covered), end)
                covered = end
            }
        }
    }

    fun decode(pattern: Regex, transform: (MatchResult) -> String) {
        if (!pattern.containsMatchIn(text)) return
        val map = offsets ?: IntArray(text.length + 1) { it }.also { offsets = it }
        val next = StringBuilder(text.length)
        var i = 0
        for (match in pattern.findAll(text)) {
            while (i < match.range.first) {
                map[next.length] = map[i]
                next.append(text[i++])
            }
            for (c in transform(match)) {
                map[next.length] = map[i]
                next.append(c)
            }
            i = match.range.last + 1
        }
        while (i < text.length) {
            map[next.length] = map[i]
            next.append(text[i++])
        }
        map[next.length] = value.length
        text = next.toString()
        scan()
    }

    scan()
    for (round in 1..3) {
        val previous = text
        if ('\\' in text) decode(jsonEscape, ::unescapeJson)
        if ('%' in text) decode(encodedPoint) { URLDecoder.decode(it.value, "UTF-8") }
        if (text === previous) break
    }
    val mask = hidden ?: return value
    return buildString {
        for (i in value.indices) {
            if (!mask[i]) append(value[i])
            else if (i == 0 || !mask[i - 1]) append("***")
        }
    }
}
