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

package org.ezbook.server.currency

import org.ezbook.server.tools.*

import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.ezbook.server.db.model.CurrencyModel
import org.ezbook.server.log.ServerLog
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 汇率服务
 *
 * 职责：
 * - 从 CDN 获取汇率数据（IO 线程安全）
 * - 缓存当天的 CurrencyModel 表，避免重复请求和重复换算
 * - 提供单个/全量 CurrencyModel 查询
 *
 * 所有公开方法均为 suspend，内部自行切 IO 线程，调用方无需关心线程。
 *
 * 汇率 API：https://cdn.jsdelivr.net/npm/@fawazahmed0/currency-api@latest/v1/currencies/{base}.json
 * 返回格式：{ "date": "2024-01-15", "{base}": { "usd": 0.139, ... } }
 * 含义：1 单位 base = x 单位 target
 */
object CurrencyService {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val gson = Gson()

    /**
     * 汇率接口地址，按顺序尝试，第一个解析成功的结果即返回。
     */
    private val RATE_API_URLS = listOf(
        "https://cdn.jsdelivr.net/npm/@fawazahmed0/currency-api@latest/v1/currencies/{base}.json",
        "https://latest.currency-api.pages.dev/v1/currencies/{base}.json",
        "https://allratestoday.com/api/compat/currency-api/latest/v1/currencies/{base}.json"
    )

    private val tables = CurrencyTables(::todayString) { base ->
        withContext(Dispatchers.IO) { buildModelsFromApi(base) }
    }

    suspend fun getModels(baseCurrency: String) = tables.getModels(baseCurrency)

    suspend fun getModel(currencyCode: String, baseCurrency: String) =
        tables.getModel(currencyCode, baseCurrency)

    /**
     * 向后兼容：构造 CurrencyModel（供 BillService 调用）
     */
    suspend fun buildCurrencyModel(
        currencyCode: String,
        baseCurrency: String
    ): CurrencyModel = getModel(currencyCode, baseCurrency)

    /**
     * 从 API 获取原始汇率并转换为 CurrencyModel 表
     * 调用方应确保在 IO 线程执行
     */
    private fun buildModelsFromApi(baseCurrency: String): Map<String, CurrencyModel> {
        val rawRates = fetchRatesFromApi(baseCurrency)
        if (rawRates.isEmpty()) {
            ServerLog.e("CurrencyService buildModels: raw rates empty for $baseCurrency")
            return emptyMap()
        }

        val now = System.currentTimeMillis()
        val result = mutableMapOf<String, CurrencyModel>()

        rawRates.forEach { (code, apiRate) ->
            // API: 1 baseCurrency = apiRate targetCurrency
            // 转换: 1 targetCurrency = 1/apiRate baseCurrency
            if (apiRate.isFinite() && apiRate > 0 && (1.0 / apiRate).isFinite()) {
                val upperCode = code.uppercase()
                result[upperCode] = CurrencyModel(
                    code = upperCode,
                    baseCurrency = baseCurrency,
                    rate = 1.0 / apiRate,
                    timestamp = now
                )
            }
        }

        // 本位币自身
        result[baseCurrency] = CurrencyModel(
            code = baseCurrency,
            baseCurrency = baseCurrency,
            rate = 1.0,
            timestamp = now
        )

        ServerLog.d("CurrencyService built ${result.size} models from API | base=$baseCurrency")
        return result
    }

    /**
     * 从 CDN API 获取原始汇率数据，依次尝试 [RATE_API_URLS]
     */
    private fun fetchRatesFromApi(baseCurrency: String): Map<String, Double> {
        val base = baseCurrency.lowercase()
        for (template in RATE_API_URLS) {
            val rates = fetchRatesFromUrl(template.replace("{base}", base), base)
            if (rates.isNotEmpty()) return rates
        }
        ServerLog.e("CurrencyService all rate APIs failed | base=$base")
        return emptyMap()
    }

    private fun fetchRatesFromUrl(url: String, base: String): Map<String, Double> {
        ServerLog.d("CurrencyService fetching")

        return runCatching {
            val request = Request.Builder().url(url).get().build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    ServerLog.e("CurrencyService API failed: HTTP ${response.code}")
                    return@runCatching emptyMap()
                }

                val body = response.body?.string() ?: return@runCatching emptyMap()
                val json = gson.fromJson(body, JsonObject::class.java)

                // 解析: { "date": "...", "{base}": { "usd": 0.139, ... } }
                val ratesObj = json.getAsJsonObject(base)
                    ?: return@runCatching emptyMap()

                val result = mutableMapOf<String, Double>()
                ratesObj.entrySet().forEach { (key, value) ->
                    runCatching {
                        result[key] = value.asDouble
                    }
                }

                ServerLog.d("CurrencyService API success: ${result.size} rates parsed")
                result
            }
        }.onFailure {
            ServerLog.e("CurrencyService fetch error")
        }.getOrDefault(emptyMap())
    }

    /** 今天的日期字符串，用于缓存失效判断 */
    private fun todayString(): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            .format(java.util.Date())
}

/** 同一本位币每天仅加载一次。跨币种换算在释放加载锁后进行。 */
internal class CurrencyTables(
    private val today: () -> String,
    private val load: suspend (String) -> Map<String, CurrencyModel>,
) {
    private data class Table(val day: String, val models: Map<String, CurrencyModel>)
    private val cache = ConcurrentHashMap<String, Table>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    suspend fun getModels(baseCurrency: String): Map<String, CurrencyModel> {
        val base = baseCurrency.trim().uppercase()
        if (!base.matches(Regex("[A-Z0-9]{2,12}"))) return emptyMap()
        fun current() = cache[base]?.takeIf { it.day == today() }?.models
        return current() ?: locks.computeIfAbsent(base) { Mutex() }.withLock {
            current() ?: run {
                val day = today()
                load(base).toMap().also { if (it.isNotEmpty()) cache[base] = Table(day, it) }
            }
        }
    }

    suspend fun getModel(currencyCode: String, baseCurrency: String): CurrencyModel {
        val code = currencyCode.trim().uppercase()
        val base = baseCurrency.trim().uppercase()
        fun model(rate: Double) = CurrencyModel(code, base, rate, System.currentTimeMillis())
        if (code == base) return model(1.0)
        fun CurrencyModel.valid() = rate > 0 && rate.isFinite()
        getModels(base)[code]?.takeIf { it.valid() }?.let { return it }
        if (base == "CNY") return model(0.0)
        val cny = getModels("CNY")
        val numerator = cny[code]?.takeIf { it.valid() } ?: return model(0.0)
        val denominator = cny[base]?.takeIf { it.valid() } ?: return model(0.0)
        val rate = numerator.rate / denominator.rate
        return model(if (rate.isFinite()) rate else 0.0)
    }
}
