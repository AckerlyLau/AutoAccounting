/*
 * Copyright (C) 2024 ankio(ankio@ankio.net)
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

package org.ezbook.server.engine

import com.google.gson.Gson
import org.ezbook.server.constant.DataType
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.settings.SettingUtils

/**
 * 从 Room 读取启用的规则并组装兼容云规则的脚本
 */
object RuleGenerator {
    private val identifier = Regex("[a-zA-Z_$][a-zA-Z0-9_$]*")
    private val keywords = ("await break case catch class const continue debugger default delete do else enum " +
        "export extends false finally for function if import in instanceof let new null return static super " +
        "switch this throw true try typeof var void while with yield implements interface package private " +
        "protected public").split(' ').toSet()

    internal fun validIdentifier(name: String) = identifier.matches(name) && name !in keywords

    // 生成 hook的 js代码
    // creator: "system" 生成系统规则，"user" 生成用户规则；为兼容旧接口，默认使用启用规则（保持原行为）
    suspend fun data(app: String, type: DataType, creator: String? = null): String {
        return data(app, type, creator, RuleScope.Enabled)
    }

    /**
     * 规则范围控制：启用规则或禁用规则。
     */
    enum class RuleScope {
        Enabled,
        Disabled
    }

    /**
     * 生成规则匹配的 JS 代码。
     * @param app 应用包名
     * @param type 数据类型
     * @param creator 规则来源（system/user/null）
     * @param scope 规则范围（启用/禁用）
     */
    suspend fun data(
        app: String,
        type: DataType,
        creator: String? = null,
        scope: RuleScope
    ): String {
        val rules = loadRules(app, type, creator, scope)
        if (rules.isEmpty()) return ""
        return buildRuleJs(SettingUtils.jsCommon(), rules)
    }

    /**
     * 按范围加载规则列表。
     */
    private suspend fun loadRules(
        app: String,
        type: DataType,
        creator: String?,
        scope: RuleScope
    ): List<RuleModel> {
        return when (scope) {
            RuleScope.Enabled -> when (creator) {
                "system" -> Db.get().ruleDao().loadAllEnabledByCreator(app, type.name, "system")
                "user" -> Db.get().ruleDao().loadAllEnabledByCreator(app, type.name, "user")
                else -> Db.get().ruleDao().loadAllEnabled(app, type.name)
            }

            RuleScope.Disabled -> when (creator) {
                "system" -> Db.get().ruleDao().loadAllDisabledByCreator(app, type.name, "system")
                "user" -> Db.get().ruleDao().loadAllDisabledByCreator(app, type.name, "user")
                else -> Db.get().ruleDao().loadAllDisabled(app, type.name)
            }
        }
    }

    /**
     * 将规则列表拼装为可执行的 JS。
     */
    internal fun buildRuleJs(commonJs: String, rules: List<RuleModel>): String {
        val valid = rules.filter { validIdentifier(it.systemRuleName) }
        if (valid.isEmpty()) return ""
        val js = StringBuilder().appendLine(commonJs)
        val gson = Gson()
        val rulesStr = valid.joinToString(",", "[", "]") { rule ->
            js.appendLine(rule.js)
            """{"name":${gson.toJson(rule.name)},"obj":${rule.systemRuleName}}"""
        }
        js.append("\n")
        //基础的js
        js.append(
            """
                
             var window = {};
             window.rules = $rulesStr;
             window.data = data;
             
             var data = window.data || '';
             var rules = window.rules || [];

             for (var i = 0; i < rules.length; i++) {
               var rule = rules[i];
               var result = null;

               try {
                 result = rule.obj.get(data);
               } catch (e) {
                 continue; // 出错就跳过
               }

               if (result && result.money && parseFloat(result.money) > 0) {
                 result.ruleName = rule.name;
                 print(JSON.stringify(result));
                 break;
               }
             }



             
        """.trimIndent()
        )

        return js.toString()
    }

    suspend fun category(): String = buildCategoryJs(
        SettingUtils.jsCommon(), SettingUtils.jsCategory(), Db.get().categoryRuleDao().loadEnabled().map { it.js }
    )

    internal fun buildCategoryJs(commonJs: String, category: String, custom: List<String>): String {
        val categoryCustom = custom.joinToString("\n") { "try {\n$it\n} catch (e) {}" }
        return """
            var window = JSON.parse(data);
            $commonJs
            function getCategory(money,type,shopName,shopItem,time,ruleName){ $categoryCustom return null;};
            // 自定义分类规则优先使用清洗后的商户元数据，避免动态数字影响匹配稳定性
            var categoryInfo = getCategory(
                window.money,
                window.type,
                window.shopNameSanitized || window.shopName,
                window.shopItemSanitized || window.shopItem,
                window.time,
                window.ruleName
            );
            if (categoryInfo == null) {
                $category
                categoryInfo = category.get(window.money, window.type, window.shopName, window.shopItem, window.time, window.ruleName);
            }
            if (categoryInfo !== undefined) {
                print(JSON.stringify(categoryInfo));
            }
        """.trimIndent()
    }

}
