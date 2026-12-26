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

package net.ankio.auto.ui.screen.ruleedit

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.db.model.RuleModel

/** 规则编辑器的纯逻辑：表单 → 规则 JS、可执行测试脚本 */
object RuleJsBuilder {

    /** 从原始数据新建规则；testData 由调用方转换（DataConvert） */
    fun newRule(appData: AppDataModel, testData: String, now: Long = System.currentTimeMillis()): RuleModel =
        RuleModel().apply {
            name = "规则"
            app = appData.app
            type = appData.type.name
            creator = "user"
            systemRuleName = "rule_$now"
            struct = Gson().toJson(mapOf(
                "name" to name, "app" to app, "rule_type" to type, "creator" to creator,
                "systemRuleName" to systemRuleName, "testData" to testData,
            ))
        }

    fun parseForm(raw: String?): JsonObject? =
        if (raw == null || raw == "null") null else runCatching { Gson().fromJson(raw, JsonObject::class.java) }.getOrNull()

    private val identifier = Regex("""[\p{L}_$][\p{L}\p{N}_$]*""")
    private fun ruleIdentifier(value: String) = value.also { require(identifier.matches(it)) }

    fun ruleJs(f: JsonObject): String {
        val gson = Gson()
        fun literal(key: String) = gson.toJson(f.get(key).asString)
        val ruleName = ruleIdentifier(f.get("systemRuleName").asString)
        return """
            let $ruleName = {
                get(data) {
                    const pattern = new RegExp(${literal("regex")});
                    const matches = pattern.exec(data);
                    if (matches) {
                        const expand = value => value.replace(/\$([1-9]\d*)/g, (text, index) =>
                            index < matches.length ? (matches[index] ?? '') : text
                        );
                        const type = expand(${literal("type")});
                        let money = expand(${literal("money")});
                        const shopName = expand(${literal("shopName")});
                        const shopItem = expand(${literal("shopItem")});
                        const accountNameFrom = expand(${literal("accountNameFrom")});
                        const accountNameTo = expand(${literal("accountNameTo")});
                        let fee = expand(${literal("fee")});
                        const currency = expand(${literal("currency")});
                        const time = expand(${literal("time")});
                        const normalizeAmount = (value) => {
                            const raw = (value ?? '').toString().trim();
                            if (!raw) return '';
                            const cleaned = raw.replace(/[^\d.\-+]/g, '');
                            const sign = cleaned.startsWith('-') ? '-' : '';
                            const unsigned = cleaned.replace(/^[+\-]/, '');
                            const firstDotIndex = unsigned.indexOf('.');
                            const normalized = firstDotIndex >= 0
                                ? unsigned.slice(0, firstDotIndex + 1) + unsigned.slice(firstDotIndex + 1).replace(/\./g, '')
                                : unsigned;
                            const parsed = parseFloat(sign + normalized);
                            return Number.isFinite(parsed) ? parsed.toString() : '';
                        };
                        money = normalizeAmount(money);
                        fee = normalizeAmount(fee);
                        return {
                            type: type,
                            money: money,
                            shopName: shopName,
                            shopItem: shopItem,
                            accountNameFrom: accountNameFrom,
                            accountNameTo: accountNameTo,
                            fee: fee,
                            currency: currency,
                            timeText: time,
                            channel: ""
                        };
                    }
                    return null;
                }
            };
        """.trimIndent()
    }

    fun executableJs(ruleName: String, testData: String, js: String): String = """
            $js
            let window = {};
            window.data = ${Gson().toJson(testData)};
            window.rules = [{name: ${Gson().toJson(ruleName)}, obj: ${ruleIdentifier(ruleName)}}];
            const data = window.data || '';
            const rules = window.rules || [];
            for (const rule of rules) {
                try {
                    const result = rule.obj.get(data);
                    if (result && result.money && parseFloat(result.money) > 0) {
                        result.ruleName = rule.name;
                        print(JSON.stringify(result));
                        break;
                    }
                } catch (e) {
                    print("Rule execution failed");
                }
            }
        """.trimIndent()

    fun pretty(result: String): String =
        runCatching { GsonBuilder().setPrettyPrinting().create().toJson(JsonParser.parseString(result)) }.getOrDefault(result)
}
