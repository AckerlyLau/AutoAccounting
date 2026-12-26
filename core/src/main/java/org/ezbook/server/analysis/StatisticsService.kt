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

package org.ezbook.server.analysis

import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillSummaryModel
import org.ezbook.server.tools.roundAmount
import java.time.Instant
import java.time.ZoneId
import org.ezbook.server.db.model.CategoryStatsModel
import java.util.Locale

/**
 * 统计服务：根据时间范围智能选择聚合粒度，只统计基础收入支出。
 */
object StatisticsService {

    private const val DAYS_IN_MONTH = 31L
    private const val DAYS_IN_YEAR = 365L
    /**
     * 为WebView生成完整的消费分析数据
     * 返回Map格式，供summary.html使用
     */
    suspend fun buildSummaryForWebView(
        startTime: Long,
        endTime: Long,
        period: String
    ): Map<String, Any?> {
        val window = SummaryPeriod(startTime, endTime)
        val periodDays = window.days
        val current = PeriodFigures.load(startTime, endTime)
        val previous = PeriodFigures.load(window.previousStart, window.previousEnd, current.base)
        val totalIncome = current.income
        val totalExpense = current.expense
        val netIncome = totalIncome - totalExpense
        val prevIncome = previous.income
        val prevExpense = previous.expense
        val expenseCategories = current.categories(BillType.Expend)
        val incomeCategories = current.categories(BillType.Income)
        val topMerchants = current.shops()
        val totalTransactions = current.totalTransactions
        val dailyTransactions =
            if (periodDays > 0) totalTransactions / periodDays.toDouble() else 0.0

        // 同比变化百分比（字符串形式，便于前端直接显示）
        val incomeChange = formatChange(totalIncome, prevIncome)
        val expenseChange = formatChange(totalExpense, prevExpense)

        // 日均统计（次数）
        val totalExpenseCount = expenseCategories.sumOf { it.count }
        val totalIncomeCount = incomeCategories.sumOf { it.count }
        val dailyExpenseFreq =
            if (periodDays > 0) totalExpenseCount / periodDays.toDouble() else 0.0
        val dailyIncomeFreq = if (periodDays > 0) totalIncomeCount / periodDays.toDouble() else 0.0

        // 收支趋势（核心预聚合）
        val trendData = buildTrendData(current.bills, periodDays)

        // 24小时消费分布（核心预聚合）
        val hourStats = buildHourStats(current.expenses)

        // 消费时间洞察（核心预计算）
        val timeInsight = buildTimeInsight(hourStats)

        // 消费生物钟热力图（核心预计算）
        val heatmap = buildHeatmapData(current.expenses)

        // 金额分布（核心预计算）
        val amountDistribution = buildAmountDistribution(current.expenses)

        // 消费象限（核心预计算）
        val scatter = buildScatterData(expenseCategories)

        // 消费热词云（核心预计算）
        val wordCloud = buildWordCloudData(expenseCategories)

        // 分类洞察（核心预计算）
        val categoryInsight =
            buildCategoryInsight(expenseCategories, incomeCategories, current.grossExpense, totalIncome)

        // 消费洞察（核心预计算）
        val insights = buildInsightsData(
            current.expenses,
            expenseCategories,
            current.grossExpense,
            netIncome,
            totalIncome,
            periodDays
        )

        // 构建数据结构（与summary.html的defaultData格式一致）
        return mapOf(
            "period" to period,
            "periodDays" to periodDays,
            "basicStats" to mapOf(
                "totalIncome" to totalIncome,
                "totalExpense" to totalExpense,
                "grossExpense" to current.grossExpense,
                "refund" to current.refund,
                "baseCurrency" to current.base,
                "missingRateCount" to current.missingRateCount,
                "hasIncome" to (totalIncome > 0),
                "avgIncomePerDay" to (totalIncome / periodDays),
                "avgExpensePerDay" to (totalExpense / periodDays),
                "savingsRate" to if (totalIncome > 0) ((totalIncome - totalExpense) / totalIncome * 100) else 0.0,
                "expenseIncomeRatio" to if (totalIncome > 0) (totalExpense / totalIncome * 100) else 0.0
            ),
            "expenseByCategory" to expenseCategories.map {
                mapOf(
                    "category" to it.cateName,
                    "amount" to it.amount,
                    "percentage" to if (current.grossExpense > 0) (it.amount / current.grossExpense * 100) else 0.0,
                    "count" to it.count,
                    "avgPerDay" to (it.amount / periodDays)
                )
            },
            "incomeByCategory" to incomeCategories.map {
                mapOf(
                    "category" to it.cateName,
                    "amount" to it.amount,
                    "percentage" to if (totalIncome > 0) (it.amount / totalIncome * 100) else 0.0,
                    "count" to it.count,
                    "avgPerDay" to (it.amount / periodDays)
                )
            },
            "historicalData" to mapOf(
                "lastPeriod" to mapOf(
                    "totalIncome" to prevIncome,
                    "totalExpense" to prevExpense,
                    "missingRateCount" to previous.missingRateCount,
                    "savingsRate" to if (prevIncome > 0) ((prevIncome - prevExpense) / prevIncome * 100) else 0.0,
                    "expenseIncomeRatio" to if (prevIncome > 0) (prevExpense / prevIncome * 100) else 0.0
                ),
                "categoryHistory" to emptyList<Any>()
            ),
            "merchantAnalysis" to mapOf(
                "topByAmount" to topMerchants.map {
                    mapOf(
                        "merchant" to it.shopName,
                        "amount" to it.amount,
                        "count" to it.count
                    )
                },
                "topByFrequency" to topMerchants.sortedByDescending { it.count }.map {
                    mapOf(
                        "merchant" to it.shopName,
                        "amount" to it.amount,
                        "count" to it.count
                    )
                }
            ),
            // 账单明细不再下发，避免大数据量占用内存
            "bills" to emptyList<Any>(),
            "overview" to mapOf(
                "totalTransactions" to totalTransactions,
                "netIncome" to netIncome,
                "savingsRate" to if (totalIncome > 0) ((netIncome / totalIncome) * 100) else 0.0,
                "incomeChange" to incomeChange,
                "expenseChange" to expenseChange,
                "dailyTransactions" to dailyTransactions
            ),
            "dailyStats" to mapOf(
                "totalExpenseCount" to totalExpenseCount,
                "totalIncomeCount" to totalIncomeCount,
                "dailyExpenseFreq" to dailyExpenseFreq,
                "dailyIncomeFreq" to dailyIncomeFreq
            ),
            "trend" to trendData,
            "hourStats" to hourStats,
            "timeInsight" to timeInsight,
            "heatmap" to heatmap,
            "amountDistribution" to amountDistribution,
            "scatter" to scatter,
            "wordCloud" to wordCloud,
            "categoryInsight" to categoryInsight,
            "insights" to insights
        )
    }

    /**
     * 计算同比变化百分比文本
     */
    private fun formatChange(current: Double, last: Double): String {
        if (last == 0.0) return if (current > 0) "+100%" else "0%"
        val change = ((current - last) / last * 100)
        return String.format(Locale.US, "%+.1f%%", change)
    }

    /**
     * 构建趋势数据（按日/按月/按年）
     */
    private fun BillSummaryModel.localTime() = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())

    private fun buildTrendData(bills: List<BillSummaryModel>, periodDays: Long): Map<String, Any?> {
        val length = when {
            periodDays > DAYS_IN_YEAR -> 4
            periodDays > DAYS_IN_MONTH -> 7
            else -> 10
        }
        val groups = bills.groupBy { it.localTime().toLocalDate().toString().take(length) }.toSortedMap()
        val incomes = groups.values.map { rows ->
            rows.sumOf { if (it.type == BillType.Income) it.money else 0.0 }.roundAmount()
        }
        val expenses = groups.values.map { rows ->
            rows.sumOf {
                when (it.type) {
                    BillType.Expend -> it.money
                    BillType.IncomeRefund -> -it.money
                    else -> 0.0
                }
            }.roundAmount()
        }
        return mapOf("labels" to groups.keys.toList(), "incomes" to incomes, "expenses" to expenses)
    }

    private fun buildHourStats(expenses: List<BillSummaryModel>): Map<String, Any?> {
        val groups = expenses.groupBy { it.localTime().hour }
        val hours = (0..23).map { String.format(Locale.US, "%02d", it) }
        val amounts = (0..23).map { groups[it].orEmpty().sumOf { it.money }.roundAmount() }
        val counts = (0..23).map { groups[it].orEmpty().size }
        return mapOf("hours" to hours, "amounts" to amounts, "counts" to counts)
    }

    private fun buildTimeInsight(hourStats: Map<String, Any?>): Map<String, Any?> {
        val hours = (hourStats["hours"] as? List<*>)?.filterIsInstance<String>().orEmpty()
        val amounts = (hourStats["amounts"] as? List<*>)?.filterIsInstance<Double>().orEmpty()
        val counts = (hourStats["counts"] as? List<*>)?.filterIsInstance<Int>().orEmpty()

        var peakIndex = 0
        var peakAmount = 0.0
        amounts.forEachIndexed { index, amount ->
            if (amount > peakAmount) {
                peakAmount = amount
                peakIndex = index
            }
        }

        val nightAmount = amounts.filterIndexed { index, _ -> index !in 6..<22 }.sum()
        val dayAmount = amounts.filterIndexed { index, _ -> index in 6..21 }.sum()
        val total = nightAmount + dayAmount
        val nightRatio = if (total > 0) (nightAmount / total * 100) else 0.0

        val (patternText, patternTag) = when {
            nightRatio > 30 -> "夜猫子型" to "tag-danger"
            nightRatio > 20 -> "深夜消费较多" to "tag-warning"
            else -> "消费较规律" to "tag-success"
        }

        return mapOf(
            "peakHour" to (hours.getOrNull(peakIndex) ?: "00:00"),
            "peakAmount" to peakAmount,
            "peakCount" to (counts.getOrNull(peakIndex) ?: 0),
            "nightRatio" to nightRatio,
            "patternText" to patternText,
            "patternTag" to patternTag
        )
    }

    /**
     * 构建消费生物钟热力图数据（2小时为一个桶）
     */
    private fun buildHeatmapData(expenses: List<BillSummaryModel>): Map<String, Any?> {
        val weekDays = listOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")
        val hours = (0..11).map { index ->
            val startHour = index * 2
            String.format(Locale.US, "%02d:00", startHour)
        }
        val matrix = Array(7) { DoubleArray(12) }
        for (bill in expenses) {
            val time = bill.localTime()
            matrix[time.dayOfWeek.value % 7][time.hour / 2] += bill.money
        }

        val values = mutableListOf<List<Any>>()
        var maxValue = 0.0
        for (day in 0..6) {
            for (hour in 0..11) {
                val amount = matrix[day][hour].roundAmount()
                if (amount > maxValue) {
                    maxValue = amount
                }
                values.add(listOf(hour, day, amount))
            }
        }

        return mapOf(
            "weekDays" to weekDays,
            "hours" to hours,
            "values" to values,
            "maxValue" to maxValue
        )
    }

    /**
     * 构建金额分布统计数据
     */
    private fun buildAmountDistribution(expenses: List<BillSummaryModel>): Map<String, Any?> {
        val buckets = listOf("0-50", "50-100", "100-200", "200-500", "500-1000", "1000+")
        val thresholds = listOf(50, 100, 200, 500, 1000)
        val counts = IntArray(buckets.size)
        for (bill in expenses) counts[thresholds.count { bill.money >= it }]++
        return mapOf("labels" to buckets, "counts" to counts.toList())
    }

    private fun buildScatterData(expenseCategories: List<CategoryStatsModel>): Map<String, Any?> {
        if (expenseCategories.isEmpty()) {
            return mapOf("points" to emptyList<Any>())
        }

        val freqList = expenseCategories.map { it.count }.sorted()
        val avgList = expenseCategories.map { it.amount / it.count }.sorted()
        val medianFreq = freqList[freqList.size / 2]
        val medianAvg = avgList[avgList.size / 2]

        val points = expenseCategories.map { cat ->
            val avgPrice = if (cat.count > 0) (cat.amount / cat.count) else 0.0
            val color = when {
                cat.count > medianFreq && avgPrice > medianAvg -> "#ef4444"
                cat.count > medianFreq && avgPrice <= medianAvg -> "#f59e0b"
                cat.count <= medianFreq && avgPrice > medianAvg -> "#8b5cf6"
                else -> "#10b981"
            }
            val size = kotlin.math.sqrt(cat.count * avgPrice) / 10 + 10
            mapOf(
                "name" to cat.cateName,
                "freq" to cat.count,
                "avgPrice" to avgPrice,
                "amount" to cat.amount,
                "color" to color,
                "size" to size
            )
        }

        return mapOf(
            "medianFreq" to medianFreq,
            "medianAvg" to medianAvg,
            "points" to points
        )
    }

    /**
     * 构建消费热词云数据
     */
    private fun buildWordCloudData(
        expenseCategories: List<CategoryStatsModel>
    ): Map<String, Any?> {
        val colors =
            listOf("#3b82f6", "#10b981", "#f59e0b", "#ef4444", "#8b5cf6", "#ec4899", "#06b6d4")
        val words = mutableListOf<Map<String, Any>>()


        expenseCategories.forEach { cat ->
            words.add(
                mapOf(
                    "name" to cat.cateName,
                    "value" to (cat.amount * 1.5),
                    "color" to colors[Math.floorMod(cat.cateName.hashCode(), colors.size)]
                )
            )
        }

        return mapOf("words" to words)
    }

    /**
     * 构建分类洞察数据
     */
    private fun buildCategoryInsight(
        expenseCategories: List<CategoryStatsModel>,
        incomeCategories: List<CategoryStatsModel>,
        totalExpense: Double,
        totalIncome: Double
    ): Map<String, Any?> {
        val expenseTop = expenseCategories.firstOrNull()
        val incomeTop = incomeCategories.firstOrNull()

        return mapOf(
            "expense" to mapOf(
                "category" to (expenseTop?.cateName ?: ""),
                "amount" to (expenseTop?.amount ?: 0.0),
                "percentage" to if (totalExpense > 0) ((expenseTop?.amount
                    ?: 0.0) / totalExpense * 100) else 0.0,
                "count" to (expenseTop?.count ?: 0),
                "avgPerTransaction" to (expenseTop?.takeIf { it.count > 0 }?.let { it.amount / it.count } ?: 0.0)
            ),
            "income" to mapOf(
                "category" to (incomeTop?.cateName ?: ""),
                "amount" to (incomeTop?.amount ?: 0.0),
                "percentage" to if (totalIncome > 0) ((incomeTop?.amount
                    ?: 0.0) / totalIncome * 100) else 0.0,
                "count" to (incomeTop?.count ?: 0),
                "avgPerTransaction" to (incomeTop?.takeIf { it.count > 0 }?.let { it.amount / it.count } ?: 0.0)
            )
        )
    }

    /**
     * 构建消费洞察数据
     */
    private fun buildInsightsData(
        expenses: List<BillSummaryModel>,
        expenseCategories: List<CategoryStatsModel>,
        totalExpense: Double,
        netIncome: Double,
        totalIncome: Double,
        periodDays: Long
    ): Map<String, Any?> {
        val topCategory = expenseCategories.firstOrNull()
        val totalExpenseCount = expenseCategories.sumOf { it.count }
        val avgExpensePerTransaction =
            if (totalExpenseCount > 0) totalExpense / totalExpenseCount else 0.0

        // 拿铁因子（小额消费）
        val small = expenses.filter { it.money < 100 }
        val latteAmount = small.sumOf { it.money }.roundAmount()
        val latteCount = small.size
        val large = expenses.filter { it.money >= 1000 }
        val largeAmount = large.sumOf { it.money }.roundAmount()
        val largeRatio = if (totalExpense > 0) (largeAmount / totalExpense * 100) else 0.0

        // 周末消费
        val weekendAmount = expenses.sumOf {
            if (it.localTime().dayOfWeek.value >= 6) it.money else 0.0
        }.roundAmount()
        val weekendRatio = if (totalExpense > 0) (weekendAmount / totalExpense * 100) else 0.0

        // 消费画像与标签
        val profile = mapOf(
            "text" to resolveProfileText(topCategory?.cateName),
            "category" to (topCategory?.cateName ?: "理性消费"),
            "avgExpense" to avgExpensePerTransaction
        )
        val tags = buildInsightTags(netIncome, totalIncome, totalExpenseCount, periodDays)

        return mapOf(
            "profile" to profile,
            "tags" to tags,
            "latteFactor" to mapOf(
                "amount" to latteAmount,
                "count" to latteCount,
                "coffee" to if (latteAmount > 0) (latteAmount / 30) else 0.0,
                "suggestion" to ""
            ),
            "largeExpense" to mapOf(
                "amount" to largeAmount,
                "count" to large.size,
                "ratio" to largeRatio,
                "suggestion" to ""
            ),
            "weekend" to mapOf(
                "amount" to weekendAmount,
                "ratio" to weekendRatio,
                "suggestion" to ""
            )
        )
    }

    /**
     * 构建洞察标签
     */
    private fun buildInsightTags(
        netIncome: Double,
        totalIncome: Double,
        totalExpenseCount: Int,
        periodDays: Long
    ): List<Map<String, String>> {
        val tags = mutableListOf<Map<String, String>>()
        val savingsRate = if (totalIncome > 0) (netIncome / totalIncome * 100) else 0.0
        val avgFreq = if (periodDays > 0) totalExpenseCount / periodDays.toDouble() else 0.0

        when {
            savingsRate > 30 -> tags.add(mapOf("text" to "储蓄达人", "class" to "tag-success"))
            savingsRate < 10 -> tags.add(mapOf("text" to "月光族", "class" to "tag-danger"))
        }

        when {
            avgFreq > 5 -> tags.add(mapOf("text" to "高频消费", "class" to "tag-warning"))
            avgFreq < 2 -> tags.add(mapOf("text" to "理性消费", "class" to "tag-success"))
        }

        return tags
    }

    /**
     * 根据消费分类判断画像类型
     */
    private fun resolveProfileText(category: String?): String {
        val name = category?.trim().orEmpty()
        if (name.isEmpty()) return "理性消费者"

        // 正则匹配：覆盖常见命名差异
        val regexMatch = listOf(
            Regex("美食|餐|外卖") to "美食爱好者",
            Regex("交通|出行") to "出行达人",
            Regex("购物") to "购物狂热者",
            Regex("鞋子|衣服|服饰|穿搭") to "潮流穿搭派",
            Regex("住房|房租|水电") to "安居乐业型",
            Regex("娱乐|电影") to "文艺青年",
            Regex("游戏") to "游戏玩家",
            Regex("医疗|健康") to "健康关注者",
            Regex("教育|学习") to "终身学习者",
            Regex("数码|电子") to "数码达人",
            Regex("旅行|酒店") to "旅行达人",
            Regex("亲子|母婴") to "暖心父母",
            Regex("健身|运动") to "活力健身派",
            Regex("宠物") to "铲屎官"
        )
        regexMatch.firstOrNull { (regex, _) -> regex.containsMatchIn(name) }
            ?.let { return it.second }

        return "理性消费者"
    }

}


