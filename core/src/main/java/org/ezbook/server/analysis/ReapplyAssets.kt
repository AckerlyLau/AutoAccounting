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

    val dao = db.billInfoDao()
    val last = dao.lastForRemap(threeMonthsAgo) ?: return true
    val assetsMap = AssetsMap()
    var successful = true
    var processedCount = 0
    var cursor = 0L
    while (cursor < last) {
        val bills = dao.recentForRemap(threeMonthsAgo, cursor, last, 100)
        if (bills.isEmpty()) break
        cursor = bills.last().id
        for (bill in bills) {
            try {
                val mapped = bill.copy()
                assetsMap.setAssetsMap(mapped, useAi = false)
                if (bill.accountNameFrom == mapped.accountNameFrom && bill.accountNameTo == mapped.accountNameTo) continue
                processedCount += dao.remapIfCurrent(
                    bill.id, bill.type, bill.accountNameFrom, bill.accountNameTo,
                    bill.rawAccountNameFrom, bill.rawAccountNameTo, mapped.accountNameFrom, mapped.accountNameTo,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                successful = false
                ServerLog.e("重新应用资产映射时记录更新失败")
            }
        }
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
