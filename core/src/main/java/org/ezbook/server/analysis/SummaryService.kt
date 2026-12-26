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
 *  limitations under the License.
 */

package org.ezbook.server.analysis

import com.google.gson.Gson
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillSummaryModel
import org.ezbook.server.db.model.CategoryStatsModel
import org.ezbook.server.db.model.ShopStatsModel
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.*

// 统计页和 AI 的区间都包含结束毫秒。月卡单独使用下月月初作为开区间上界。
internal class SummaryPeriod(start: Long, end: Long, zone: ZoneId = ZoneId.systemDefault()) {
    init { require(start <= end) }
    private val first = Instant.ofEpochMilli(start).atZone(zone)
    private val last = Instant.ofEpochMilli(end).atZone(zone)
    val days = (ChronoUnit.DAYS.between(first.toLocalDate(), last.toLocalDate()) + 1).coerceAtLeast(1)
    val previousEnd = Math.subtractExact(start, 1L)
    val previousStart = if (first == first.toLocalDate().atStartOfDay(zone) &&
        last.plusNanos(1_000_000) == last.toLocalDate().plusDays(1).atStartOfDay(zone)) {
        first.toLocalDate().minusDays(days).atStartOfDay(zone).toInstant().toEpochMilli()
    } else Math.subtractExact(previousEnd, Math.subtractExact(end, start))
}

/**
 * 账单摘要服务 - 生成 AI 分析所需的数据
 */
object SummaryService {
    private val gson = Gson()

    /**
     * 周期数据
     */
    data class PeriodData(
        val income: Double,
        val expense: Double,
        val savingsRate: Double,
        val expenseIncomeRatio: Double,
        val expenseCategories: List<CategoryStatsModel>,
        val incomeCategories: List<CategoryStatsModel>,
        val shops: List<ShopStatsModel>,
        val bills: List<BillSummaryModel>,
        val grossExpense: Double,
        val refund: Double,
        val missingRateCount: Int,
        val baseCurrency: String,
    )

    /**
     * 获取周期数据
     */
    suspend fun getPeriodData(startTime: Long, endTime: Long): PeriodData =
        periodData(PeriodFigures.load(startTime, endTime))

    private fun periodData(figures: PeriodFigures): PeriodData {
        val income = figures.income
        val expense = figures.expense
        val netIncome = income - expense
        val savingsRate = if (income > 0) (netIncome / income) * 100 else 0.0
        val expenseIncomeRatio = if (income > 0) (expense / income) * 100 else 0.0

        return PeriodData(
            income = income,
            expense = expense,
            savingsRate = savingsRate,
            expenseIncomeRatio = expenseIncomeRatio,
            expenseCategories = figures.categories(BillType.Expend).take(50),
            incomeCategories = figures.categories(BillType.Income).take(50),
            shops = figures.shops(),
            bills = figures.bills.take(1000),
            grossExpense = figures.grossExpense,
            refund = figures.refund,
            missingRateCount = figures.missingRateCount,
            baseCurrency = figures.base,
        )
    }

    /**
     * 生成财务分析数据 JSON
     */
    suspend fun generateSummary(startTime: Long, endTime: Long, periodName: String): String {
        val period = SummaryPeriod(startTime, endTime)

        val current = getPeriodData(startTime, endTime)
        if (current.income == 0.0 && current.grossExpense == 0.0 && current.refund == 0.0 && current.missingRateCount == 0) return ""
        val last = periodData(PeriodFigures.load(period.previousStart, period.previousEnd, current.baseCurrency))

        return buildFinancialJson(periodName, startTime, endTime, current, last)
    }

    /**
     * 构建财务分析 JSON
     */
    private fun buildFinancialJson(
        periodName: String,
        startTime: Long,
        endTime: Long,
        current: PeriodData,
        last: PeriodData
    ): String {
        val periodDays = SummaryPeriod(startTime, endTime).days
        val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())

        // 构建分类历史对比
        val categoryHistory = current.expenseCategories.map { curr ->
            val prev = last.expenseCategories.find { it.cateName == curr.cateName }
            mapOf(
                "category" to curr.cateName,
                "currentAmount" to curr.amount,
                "lastPeriodAmount" to (prev?.amount ?: 0.0)
            )
        }

        return gson.toJson(
            mapOf(
                "period" to periodName,
                "periodDays" to periodDays,
                "basicStats" to mapOf(
                    "totalIncome" to current.income,
                    "totalExpense" to current.expense,
                    "grossExpense" to current.grossExpense,
                    "refund" to current.refund,
                    "baseCurrency" to current.baseCurrency,
                    "missingRateCount" to current.missingRateCount,
                    "savingsRate" to current.savingsRate,
                    "expenseIncomeRatio" to current.expenseIncomeRatio,
                    "hasIncome" to (current.income > 0),
                    "avgIncomePerDay" to current.income / periodDays,
                    "avgExpensePerDay" to current.expense / periodDays
                ),
                "expenseByCategory" to current.expenseCategories.map {
                    mapOf(
                        "category" to it.cateName,
                        "amount" to it.amount,
                        "percentage" to if (current.grossExpense > 0) (it.amount / current.grossExpense) * 100 else 0.0,
                        "count" to it.count,
                        "avgPerDay" to it.amount / periodDays
                    )
                },
                "incomeByCategory" to current.incomeCategories.map {
                    mapOf(
                        "category" to it.cateName,
                        "amount" to it.amount,
                        "percentage" to if (current.income > 0) (it.amount / current.income) * 100 else 0.0,
                        "count" to it.count,
                        "avgPerDay" to it.amount / periodDays
                    )
                },
                "historicalData" to mapOf(
                    "lastPeriod" to mapOf(
                        "totalIncome" to last.income,
                        "totalExpense" to last.expense,
                        "missingRateCount" to last.missingRateCount,
                        "savingsRate" to last.savingsRate,
                        "expenseIncomeRatio" to last.expenseIncomeRatio
                    ),
                    "categoryHistory" to categoryHistory
                ),
                "merchantAnalysis" to mapOf(
                    "topByAmount" to current.shops.map {
                        mapOf("merchant" to it.shopName, "amount" to it.amount, "count" to it.count)
                    },
                    "topByFrequency" to current.shops.sortedByDescending { it.count }.map {
                        mapOf("merchant" to it.shopName, "amount" to it.amount, "count" to it.count)
                    }
                ),
                "bills" to current.bills.map { bill ->
                    val calendar = Calendar.getInstance().apply { timeInMillis = bill.time }
                    mapOf(
                        "type" to bill.type,
                        "amount" to bill.money,
                        "category" to bill.cateName,
                        "merchant" to bill.shopName,
                        "item" to bill.shopItem,
                        "time" to bill.time,
                        "date" to dateFormat.format(Date(bill.time)),
                        "hour" to calendar.get(Calendar.HOUR_OF_DAY)
                    )
                }
            )
        )
    }

}
