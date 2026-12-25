/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.auto.ui.screen.rule

import net.ankio.auto.R
import org.ezbook.server.rule.CategoryRuleCompiler

typealias CategoryRuleSpec = org.ezbook.server.rule.CategoryRuleSpec

fun CategoryRuleSpec.validate(): Int? = when {
    conditions.isEmpty() -> R.string.useless_condition
    book.isBlank() -> R.string.useless_book
    category.isBlank() -> R.string.useless_category
    else -> null
}

/** 手动编辑只负责本地化标签，表达式由核心编译器统一生成。 */
object RuleConditions {
    fun money(min: Float, max: Float, fmt: (Int, List<String>) -> String): Map<String, Any>? {
        val text = when {
            max == 0f && min > 0 -> fmt(R.string.money_max_info, listOf(min.toString()))
            min == 0f && max > 0 -> fmt(R.string.money_min_info, listOf(max.toString()))
            min > 0 && max > min -> fmt(R.string.money_range_info, listOf(min.toString(), max.toString()))
            min > 0 && max == min -> fmt(R.string.money_equal_info, listOf(min.toString()))
            else -> return null
        }
        return runCatching { CategoryRuleCompiler.money(min, max, text) }.getOrNull()
    }

    fun time(min: String, max: String, fmt: (Int, List<String>) -> String) =
        CategoryRuleCompiler.time(min, max, fmt(R.string.time_range, listOf(min, max)))

    fun text(type: String, regex: Boolean, content: String, label: String, fmt: (Int, List<String>) -> String): Map<String, Any>? {
        val c = content.trim()
        val text = fmt(if (regex) R.string.shop_name_regex else R.string.shop_name_contains, listOf(label, c))
        return runCatching { CategoryRuleCompiler.text(type, regex, c, text) }.getOrNull()
    }

    fun billType(income: Boolean, label: String, fmt: (Int, List<String>) -> String) =
        CategoryRuleCompiler.billType(income, fmt(R.string.type_pay, listOf(label)))
}
