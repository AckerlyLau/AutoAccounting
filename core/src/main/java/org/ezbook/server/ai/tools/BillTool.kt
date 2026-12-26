/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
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

package org.ezbook.server.ai.tools

import com.google.gson.JsonParser
import org.ezbook.server.currency.CurrencyService
import org.ezbook.server.db.model.CurrencyModel
import org.ezbook.server.tools.extractJsonObject
import org.ezbook.server.tools.roundAmount
import org.ezbook.server.ai.AiManager
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DataType
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.tools.DateUtils
import org.ezbook.server.log.ServerLog
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.runCatchingExceptCancel

class BillTool {

    /**
     * 获取账单识别提示词
     * 优先使用用户自定义的提示词，如果为空则使用默认值
     */
    private suspend fun getPrompt(): String {
        val customPrompt = SettingUtils.aiBillRecognitionPrompt()
        return customPrompt.ifBlank {
            DefaultData.AI_BILL_RECOGNITION_PROMPT
        }
    }

    /**
     * 执行 AI 账单识别
     * @return Result.success(bill) 成功，Result.success(null) 未解析到有效账单，Result.failure 仅返回固定提示
     */
    suspend fun execute(
        data: String,
        app: String,
        dataType: DataType,
        image: String = "",
        referenceTime: Long = System.currentTimeMillis()
    ): Result<BillInfoModel?> {
        val prompt = getPrompt()
        val categories = Db.get().categoryDao().all()
        val expendCategoryNames = categories
            .filter { it.type.name.startsWith(BillType.Expend.name) }
            .joinToString(",") { it.name.toString() }
        val incomeCategoryNames = categories
            .filter { it.type.name.startsWith(BillType.Income.name) }
            .joinToString(",") { it.name.toString() }
        val rawDataBlock = if (image.isNotBlank()) {
            if (data.isNotBlank()) "OCR 辅助文本：\n  ```\n  $data\n  ```"
            else "见下方图片，请直接识别图片中的账单信息。"
        } else {
            "  ```\n  $data\n  ```"
        }
        val user = """
Input:
- Context:
  - Source App: $app
  - Data Type: $dataType
  - Received At: ${formatReferenceTime(referenceTime)} (the raw data was received at this local time; if the raw text omits the year or date, use this year/date)
- Raw Data: 
$rawDataBlock
- Category Data:
  - Expend:
    ```
    $expendCategoryNames
    ```
  - Income:
    ```
    $incomeCategoryNames
    ```      
        """.trimIndent()

        val result = runCatchingExceptCancel {
            val raw = AiManager.getInstance().request(prompt, user, image = image).getOrThrow()
            parseAiBill(raw, referenceTime)
        }
        if (result.isSuccess) return result
        ServerLog.e("AI bill recognition failed")
        return Result.failure(IllegalStateException("AI bill recognition failed"))
    }
}

/** 只读取识账字段。模型不能通过 JSON 指定本地 ID、分组、同步状态或自动保存。 */
internal suspend fun parseAiBill(
    raw: String,
    referenceTime: Long,
    rate: suspend (String, String) -> CurrencyModel = CurrencyService::buildCurrencyModel,
): BillInfoModel? {
    val json = JsonParser.parseString(extractJsonObject(raw) ?: return null).asJsonObject
    fun field(key: String) = json[key]?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
    fun text(key: String) = field(key)?.takeIf { it.isString }?.asString.orEmpty()
    fun amount(key: String) = field(key)?.asString?.toDoubleOrNull()?.takeIf { it.isFinite() }?.roundAmount()
    val value = amount("money")?.takeUnless { it == 0.0 } ?: return null
    val timeText = text("timeText")
    val parsed = timeText.takeIf { it.isNotBlank() }?.let { runCatching { DateUtils.toEpochMillis(it) }.getOrNull() }
    val code = text("currency").trim().uppercase().takeIf { it.matches(Regex("[A-Z]{3}")) } ?: "CNY"
    val base = SettingUtils.baseCurrency().trim().uppercase()
    val currency = if (SettingUtils.featureMultiCurrency()) rate(code, base)
        else CurrencyModel(code, base, 1.0, System.currentTimeMillis())
    return BillInfoModel(
        type = BillType.entries.find { it.name == text("type") } ?: BillType.Expend,
        money = kotlin.math.abs(value), fee = amount("fee") ?: 0.0,
        time = resolveAiBillTime(timeText, parsed, referenceTime), currency = currency.toJson(),
        shopName = text("shopName"), shopItem = text("shopItem"), cateName = text("cateName"),
        accountNameFrom = text("accountNameFrom"), accountNameTo = text("accountNameTo"),
        channel = text("channel"), remark = text("remark"),
        bookName = text("bookName").ifBlank { "默认账本" },
    )
}

private fun formatReferenceTime(t: Long): String =
    java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date(t))

/** AI 返回时间与数据接收时间的最大允许偏差 */
internal const val AI_TIME_MAX_DRIFT_MS = 7L * 24 * 60 * 60 * 1000

/**
 * 校正 AI 识别出的账单时间：
 * - 未返回或解析失败 → 使用数据接收时间；
 * - 文本未包含年份 → 套用接收时间的年份（若因此晚于接收时间一天以上则取上一年）；
 * - 与接收时间偏差超过 7 天 → 视为模型臆造，使用接收时间。
 */
internal fun resolveAiBillTime(timeText: String, parsed: Long?, reference: Long): Long {
    if (parsed == null || parsed <= 0) return reference
    var t = parsed
    if (!Regex("\\d{4}").containsMatchIn(timeText)) {
        val ref = java.util.Calendar.getInstance().apply { timeInMillis = reference }
        val c = java.util.Calendar.getInstance().apply { timeInMillis = parsed; set(java.util.Calendar.YEAR, ref.get(java.util.Calendar.YEAR)) }
        if (c.timeInMillis - reference > 24L * 60 * 60 * 1000) c.add(java.util.Calendar.YEAR, -1)
        t = c.timeInMillis
    }
    return if (kotlin.math.abs(t - reference) > AI_TIME_MAX_DRIFT_MS) reference else t
}

/** 从原始数据 JSON 的 "t"（毫秒）字段取接收时间，缺失时返回 [fallback] */
internal fun referenceTimeOf(data: String, fallback: Long): Long = runCatching {
    val o = JsonParser.parseString(data).asJsonObject
    o.get("t")?.asLong?.takeIf { it > 0 }
}.getOrNull() ?: fallback
