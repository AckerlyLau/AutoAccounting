package org.ezbook.server.rule

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken


/**
 * 分类规则的结构化表示。element 字段是 JSON 数组：
 * 前若干项为条件（含 js/text/type，可选 jsPre 连接符），最后一项为结果（book/category/id/remark）。
 */
data class CategoryRuleSpec(
    val conditions: List<Map<String, Any>> = emptyList(),
    val book: String = DEFAULT_BOOK,
    val category: String = DEFAULT_CATEGORY,
    val bookId: String = "-1",
    val remark: String = "",
) {
    companion object {
        const val DEFAULT_BOOK = "默认账本"
        const val DEFAULT_CATEGORY = "其他"

        fun parse(element: String?): CategoryRuleSpec {
            val type = object : TypeToken<MutableList<HashMap<String, Any>>>() {}.type
            val list: MutableList<HashMap<String, Any>> =
                runCatching { Gson().fromJson<MutableList<HashMap<String, Any>>>(element, type) }.getOrNull()
                    ?.takeIf { it.isNotEmpty() } ?: return CategoryRuleSpec()
            val last = list.removeAt(list.lastIndex)
            return CategoryRuleSpec(
                conditions = list.filter { it.containsKey("js") },
                book = last["book"]?.toString() ?: DEFAULT_BOOK,
                category = last["category"]?.toString() ?: DEFAULT_CATEGORY,
                bookId = last["id"]?.toString() ?: "-1",
                remark = last["remark"]?.toString() ?: "",
            )
        }
    }

    /** 条件是否用"且"连接（首个条件没有连接符） */
    fun isAnd(index: Int) = (conditions.getOrNull(index)?.get("jsPre") as? String)?.contains("||") != true

    fun build(): Pair<String, String> = CategoryRuleCompiler.compile(this)

    fun upsert(index: Int?, cond: Map<String, Any>): CategoryRuleSpec {
        val list = conditions.toMutableList()
        if (index != null && index in list.indices) {
            list[index] = cond + (list[index]["jsPre"]?.let { mapOf("jsPre" to it) } ?: emptyMap())
        } else list += cond
        return copy(conditions = list)
    }

    fun remove(index: Int) = copy(conditions = conditions.filterIndexed { i, _ -> i != index })

    fun toggleConnector(index: Int): CategoryRuleSpec {
        if (index <= 0 || index !in conditions.indices) return this
        val list = conditions.toMutableList()
        list[index] = list[index] + ("jsPre" to if (isAnd(index)) " || " else " && ")
        return copy(conditions = list)
    }
}
