package org.ezbook.server.analysis

import kotlinx.coroutines.CancellationException
import org.ezbook.server.db.Db
import org.ezbook.server.log.ServerLog
import java.util.Date

internal suspend fun reapplyAssetMappingToHistoryData(): Boolean {

    ServerLog.d("开始重新应用资产映射到最近3个月的历史数据")

    val db = Db.get()

    // 计算3个月前的时间戳
    val threeMonthsAgo = calculateThreeMonthsAgo()
    ServerLog.d("处理时间范围: ${Date(threeMonthsAgo)} 至今")

    val totalBills = db.billInfoDao().getRecentBillsCount(threeMonthsAgo)
    val batchSize = 100 // 每批处理100条记录
    var processedCount = 0

    ServerLog.d("最近3个月账单数量: $totalBills")

    if (totalBills == 0) {
        ServerLog.d("没有找到最近3个月的账单，操作结束")
        return true
    }
    var successful = true
    val assetsMap = AssetsMap()

    // 分批处理账单
    for (offset in 0 until totalBills step batchSize) {
        val bills = db.billInfoDao().getRecentBillsBatch(batchSize, offset, threeMonthsAgo)

        for (bill in bills) {
            try {
                // 创建账单副本以避免修改原始数据
                val billCopy = bill.copy()

                // 重新应用资产映射
                assetsMap.setAssetsMap(billCopy, false)

                // 只更新资产相关字段
                bill.accountNameFrom = billCopy.accountNameFrom
                bill.accountNameTo = billCopy.accountNameTo

                // 更新到数据库
                db.billInfoDao().update(bill)

                processedCount++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                successful = false
                ServerLog.e("重新应用资产映射时记录更新失败")
            }
        }

        // 每处理一批后记录进度
        ServerLog.d("已处理账单: $processedCount / $totalBills")
    }

    ServerLog.d("资产映射重新应用完成，共处理最近3个月的 $processedCount 条账单")
    return successful
}

/**
 * 计算3个月前的时间戳
 * @return 3个月前的时间戳（毫秒）
 */
private fun calculateThreeMonthsAgo(): Long {
    val calendar = java.util.Calendar.getInstance()
    calendar.add(java.util.Calendar.MONTH, -3)
    return calendar.timeInMillis
}
