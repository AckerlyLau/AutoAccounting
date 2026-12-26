package net.ankio.auto.export

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import net.ankio.auto.BuildConfig
import net.ankio.auto.utils.PrefManager
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

object BillExportScheduler {
    private const val PERIODIC_NAME = "bill-export-hourly"
    private const val IMMEDIATE_NAME = "bill-export-immediate"
    const val ACTION_ALARM = "${BuildConfig.APPLICATION_ID}.BILL_EXPORT_ALARM"

    fun configure(context: Context) {
        val work = WorkManager.getInstance(context)
        if (!PrefManager.billExportEnabled) {
            work.cancelUniqueWork(PERIODIC_NAME)
            cancelAlarms(context)
            return
        }
        // 小时任务只负责补偿。配置或重启时的首轮不与即时提交争用同一天的队列。
        val periodic = PeriodicWorkRequestBuilder<BillExportWorker>(1, TimeUnit.HOURS)
            .setInitialDelay(1, TimeUnit.HOURS)
            .build()
        work.enqueueUniquePeriodicWork(PERIODIC_NAME, ExistingPeriodicWorkPolicy.UPDATE, periodic)
        scheduleAlarm(context, 21, 20, 0, 2120)
        scheduleAlarm(context, 0, 30, -1, 30)
    }

    fun enqueueImmediate(context: Context, dayOffset: Int = 0) {
        if (!PrefManager.billExportEnabled) return
        val day = java.time.LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(dayOffset.toLong())
        enqueueDay(context, day)
    }

    internal fun workName(day: java.time.LocalDate) = "$IMMEDIATE_NAME-$day"

    internal fun enqueueDay(context: Context, day: java.time.LocalDate) {
        val request = OneTimeWorkRequestBuilder<BillExportWorker>()
            .setInputData(Data.Builder().putString(BillExportWorker.KEY_DAY, day.toString()).build())
            .build()
        WorkManager.getInstance(context)
            // 同日串行。已有任务读完日快照后发生的提交，需要下一次快照才能导出。
            .enqueueUniqueWork(workName(day), ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    fun handleAlarm(context: Context, dayOffset: Int) {
        enqueueImmediate(context, dayOffset)
        configure(context)
    }

    private fun scheduleAlarm(context: Context, hour: Int, minute: Int, offset: Int, requestCode: Int) {
        val manager = context.getSystemService(AlarmManager::class.java)
        val now = ZonedDateTime.now(ZoneId.of("Asia/Shanghai"))
        var next = now.withHour(hour).withMinute(minute).withSecond(0).withNano(0)
        if (!next.isAfter(now)) next = next.plusDays(1)
        val pending = alarmIntent(context, offset, requestCode, next.toLocalDate().plusDays(offset.toLong()).toString())
        val millis = next.toInstant().toEpochMilli()
        if (manager.canScheduleExactAlarms()) {
            manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, pending)
        } else {
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, pending)
        }
    }

    private fun alarmIntent(context: Context, offset: Int, requestCode: Int, day: String? = null): PendingIntent {
        val intent = Intent(context, BillExportAlarmReceiver::class.java)
            .setAction(ACTION_ALARM)
            .putExtra(BillExportWorker.KEY_DAY_OFFSET, offset)
            .putExtra(BillExportWorker.KEY_DAY, day)
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun cancelAlarms(context: Context) {
        val manager = context.getSystemService(AlarmManager::class.java)
        manager.cancel(alarmIntent(context, 0, 2120))
        manager.cancel(alarmIntent(context, -1, 30))
    }
}
