package net.ankio.auto.export

import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import android.content.Context
import android.os.SystemClock
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import net.ankio.auto.storage.Logger
import java.time.LocalDate
import java.time.ZoneId

class BillExportWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val started = SystemClock.elapsedRealtime()
        val offset = inputData.getInt(KEY_DAY_OFFSET, 0)
        val date = inputData.getString(KEY_DAY)
        if (date == null && !inputData.keyValueMap.containsKey(KEY_DAY_OFFSET)) {
            BillExportScheduler.enqueueImmediate(applicationContext)
            return Result.success()
        }
        val day = date?.let(LocalDate::parse) ?: LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(offset.toLong())
        // 同一日期的链只有一个执行者。合并尚未开始的重复触发，由最后一项读取最新快照。
        if (date != null && withContext(Dispatchers.IO) {
                val jobs = WorkManager.getInstance(applicationContext)
                    .getWorkInfosForUniqueWork(BillExportScheduler.workName(day))
                runCatching { jobs.get(3, TimeUnit.SECONDS).any { it.state == WorkInfo.State.BLOCKED } }
                    .getOrDefault(false)
            }) return Result.success()
        val result = BillExporter.exportDay(day)
        return result.fold(
            onSuccess = {
                Logger.d(
                    "账单导出完成: day=$day states=${it.stateCounts} pulled=${it.pulled} " +
                        "posted=${it.posted} failed=0 elapsed_ms=${SystemClock.elapsedRealtime() - started}"
                )
                Result.success()
            },
            onFailure = { error ->
                val failure = error as? BillExportFailure
                Logger.e(
                    "账单导出失败: day=$day states=${failure?.stateCounts.orEmpty()} " +
                        "posted=${failure?.posted ?: 0} failed=1 " +
                        "error=${failure?.kind ?: "unknown"} " +
                        "elapsed_ms=${SystemClock.elapsedRealtime() - started}"
                )
                if (runAttemptCount < 4 && retryable(failure?.kind)) Result.retry() else Result.failure()
            },
        )
    }

    companion object {
        const val KEY_DAY = "export_day"
        internal fun retryable(kind: String?): Boolean =
            kind in setOf("network_io", "nas_http_408", "nas_http_429") ||
                kind?.removePrefix("nas_http_")?.toIntOrNull() in 500..599
        const val KEY_DAY_OFFSET = "day_offset"
    }
}
