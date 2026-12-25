package org.ezbook.server.rule

import com.google.gson.Gson

/** 只读取结构化字段。旧 element 中的 js 和连接符从不直接拼入可执行代码。 */
object CategoryRuleCompiler {
    private val gson = Gson()
    private val clock = Regex("([01]?\\d|2[0-3]):[0-5]?\\d")

    private fun literal(s: String) = buildString {
        for (ch in s) when (ch) {
            '\\', '\'', '"' -> append('\\').append(ch)
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            in '\u0000'..'\u001f', '\u2028', '\u2029' -> append("\\u").append(ch.code.toString(16).padStart(4, '0'))
            else -> append(ch)
        }
    }

    /** 拒绝零宽、全匹配、回溯引用和重复分组，避免把模型输入变成无界计算。 */
    fun safeRegex(pattern: String): Regex {
        require(pattern.isNotBlank() && pattern.length <= 160)
        val shape = pattern.replace(Regex("""\\[^1-9]|\[[^\]]+]"""), "x")
        require(!Regex("""\\[1-9]|\(\?(?!:)|\)[*+{]|[+*?]{2}""").containsMatchIn(shape))
        require(shape.count { it in "*+{" } <= 4)
        require(!Regex("""([+*])[^|()]*\1[^|()]*\1""").containsMatchIn(shape))
        Regex("""\{(\d+)(?:,(\d*))?}""").findAll(shape).forEach {
            require(it.groupValues.drop(1).all { n -> n.isEmpty() || (n.toIntOrNull() ?: 1000) <= 100 })
        }
        val regex = Regex(pattern)
        require(!regex.containsMatchIn(""))
        require(!listOf("a", "8", "中", " ", "!", "商家01").all(regex::containsMatchIn))
        return regex
    }

    fun text(type: String, regex: Boolean, content: String, text: String): Map<String, Any> {
        require(type == "shopName" || type == "shopItem")
        require(content.isNotBlank())
        val value = literal(content)
        val expr = if (regex) {
            safeRegex(content)
            "new RegExp(\"$value\").test($type)"
        } else "$type.indexOf(\"$value\")!==-1"
        return mapOf("type" to type, "js" to expr, "text" to text, "select" to if (regex) 1 else 0, "content" to content)
    }

    fun money(min: Float, max: Float, text: String): Map<String, Any> {
        require(min.isFinite() && max.isFinite() && min >= 0 && max >= 0)
        val expr = when {
            max == 0f && min > 0 -> "money > $min"
            min == 0f && max > 0 -> "money < $max"
            min > 0 && max > min -> "money < $max && money > $min"
            min > 0 && max == min -> "money == $min"
            else -> error("Invalid range")
        }
        return mapOf("js" to expr, "minAmount" to min, "maxAmount" to max, "text" to text, "type" to "moneyRange")
    }

    fun time(min: String, max: String, text: String): Map<String, Any> {
        require(clock.matches(min) && clock.matches(max))
        return mapOf(
            "js" to "common.isTimeInRange('$min','$max',time)", "minTime" to min, "maxTime" to max,
            "text" to text, "type" to "timeRange",
        )
    }

    fun billType(income: Boolean, text: String): Map<String, Any> {
        val kind = if (income) "Income" else "Expend"
        return mapOf("js" to "type === '$kind'", "type" to "type", "billType" to kind, "text" to text)
    }

    fun normalize(c: Map<String, Any>): Map<String, Any> {
        val label = c["text"] as? String ?: ""
        return when (val type = c["type"]) {
            "shopName", "shopItem" -> text(type.toString(), (c["select"] as? Number)?.toDouble() == 1.0,
                c["content"] as String, label)
            "moneyRange" -> money(c["minAmount"].toString().toFloat(), c["maxAmount"].toString().toFloat(), label)
            "timeRange" -> time(c["minTime"] as String, c["maxTime"] as String, label)
            "type" -> {
                val kind = c["billType"] ?: when (c["js"]) {
                    "type === 'Income'" -> "Income"
                    "type === 'Expend'" -> "Expend"
                    else -> error("Invalid type")
                }
                require(kind == "Income" || kind == "Expend")
                billType(kind == "Income", label)
            }
            else -> error("Unknown condition")
        }
    }

    fun compile(spec: CategoryRuleSpec, includeRemark: Boolean = true): Pair<String, String> {
        require(spec.conditions.isNotEmpty())
        val out = spec.conditions.mapIndexed { i, c ->
            val fields = normalize(c)
            if (i == 0) fields else fields + ("jsPre" to if (spec.isAnd(i)) " && " else " || ")
        }
        val expression = out.joinToString("") { (it["jsPre"] ?: "").toString() + it.getValue("js") }
        val result = mapOf("book" to spec.book, "category" to spec.category, "id" to spec.bookId, "remark" to spec.remark)
        val remark = if (includeRemark) ",remark:'${literal(spec.remark)}'" else ""
        val js = "if($expression){ return { book:'${literal(spec.book)}',category:'${literal(spec.category)}'$remark} }"
        return js to gson.toJson(out + result)
    }
}
