package net.ankio.auto.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.tools.runCatchingExceptCancel
import java.util.concurrent.TimeUnit

object YiMuSyncScheduler {
    const val NAME = "yimu-bill-sync"
    val periods = listOf(6, 12, 24)
    fun enabled() = PrefManager.yimuMcpEnabled && PrefManager.yimuSyncWorkEnabled

    fun configure(context: Context) {
        val manager = WorkManager.getInstance(context)
        if (!enabled()) {
            manager.cancelUniqueWork(NAME)
            return
        }
        val hours = PrefManager.yimuSyncWorkHours.takeIf { it in periods } ?: 12
        val request = PeriodicWorkRequestBuilder<YiMuSyncWorker>(hours.toLong(), TimeUnit.HOURS)
            .setInitialDelay(hours.toLong(), TimeUnit.HOURS).build()
        manager.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }
}

class YiMuSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!YiMuSyncScheduler.enabled()) return Result.success()
        return runCatchingExceptCancel { YiMuMcpAPI.pullAndReview(PrefManager.yimuConfig()) }
            .fold({ Result.success() }, { Result.failure() })
    }
}
