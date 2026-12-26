package net.ankio.auto.export

import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import android.app.AlarmManager
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.runBlocking
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.BillInfoModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class BillExportTest : AppServerTestBase() {
    private val day = LocalDate.of(2026, 10, 16)
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun kind(): String = (drive { BillExporter.exportDay(day) }.exceptionOrNull() as BillExportFailure).kind

    private fun enable(url: String = "https://127.0.0.1:1/ingest", token: String = "t") {
        PrefManager.billExportEnabled = true; PrefManager.billExportUrl = url; PrefManager.billExportToken = token
    }

    @Test fun retryOnlyTransientFailures() {
        listOf("network_io", "nas_http_408", "nas_http_429", "nas_http_503").forEach {
            assertTrue(BillExportWorker.retryable(it))
        }
        listOf("disabled", "token_missing", "nas_http_400", "nas_http_401", "nas_http_403").forEach {
            assertFalse(BillExportWorker.retryable(it))
        }
    }

    @Test fun preconditionsAreReportedAsShortKinds() {
        PrefManager.billExportEnabled = false
        assertEquals("disabled", kind())
        enable(url = "http://nas.local/ingest")
        assertEquals("endpoint_must_be_https", kind())
        enable(token = " ")
        assertEquals("token_missing", kind())
    }

    @Test fun emptyDaySucceedsWithoutPostingAndCountsEveryState() {
        enable()
        val r = drive { BillExporter.exportDay(day) }.getOrThrow()
        assertEquals(listOf("Synced", "Edited", "Wait2Edit"), r.stateCounts.keys.toList())
        assertEquals(0, r.pulled); assertEquals(0, r.posted)
    }

    @Test fun pullsOnlyThatDayAndAbortsOnNetworkFailureWithCounts() {
        enable() // https://127.0.0.1:1 不可达
        val inDay = day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val nextDay = day.plusDays(1).atTime(0, 0, 1).atZone(zone).toInstant().toEpochMilli()
        runBlocking {
            db.billInfoDao().insert(BillInfoModel().apply { time = inDay; money = 1.0; state = BillState.Synced })
            db.billInfoDao().insert(BillInfoModel().apply { time = inDay; money = 2.0; state = BillState.Edited })
            db.billInfoDao().insert(BillInfoModel().apply { time = nextDay; money = 3.0; state = BillState.Synced })
        }
        val f = drive { BillExporter.exportDay(day) }.exceptionOrNull() as BillExportFailure
        assertEquals("network_io", f.kind)
        assertEquals(mapOf("Synced" to 1, "Edited" to 1, "Wait2Edit" to 0), f.stateCounts)
        assertEquals(0, f.posted)
    }

    @Test fun snapshotRetainsExactlyOneVersionAndExcludesRecognitionMetadata() = drive {
        val row = BillInfoModel(money = 18.0, time = 500L, state = BillState.Edited,
            rawAccountNameFrom = "raw-marker", extendData = "link-marker", ruleName = "rule-marker")
        val id = net.ankio.auto.http.api.BillAPI.put(row)
        for (state in listOf(BillState.Synced, BillState.Edited)) {
            db.billInfoDao().updateStatus(id, state)
            val snapshot = net.ankio.auto.http.api.BillAPI.exportDaySnapshot(1, 1000).getOrThrow()
            db.billInfoDao().updateStatus(id, BillState.Wait2Edit)
            assertEquals(state, snapshot.single().state)
            val json = BillExporter.payload(snapshot.single())
            assertTrue(state.name in json)
            assertFalse("-marker" in json)
            val retry = BillExporter.idempotencyKey(day, id, json)
            assertEquals(retry, BillExporter.idempotencyKey(day, id, BillExporter.payload(snapshot.single())))
            assertFalse(retry == BillExporter.idempotencyKey(day, id, BillExporter.payload(snapshot.single().copy(money = 19.0))))
        }
    }

    @Test fun schedulerAlarmsAndWorkFollowTheSwitch() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        enable()
        BillExportScheduler.configure(app)
        val times = alarms.scheduledAlarms.map {
            ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(it.triggerAtTime), zone).let { t -> t.hour to t.minute }
        }.toSet()
        assertEquals(setOf(21 to 20, 0 to 30), times)
        assertTrue(alarms.scheduledAlarms.all { it.triggerAtTime > System.currentTimeMillis() })
        val periodic = WorkManager.getInstance(app).getWorkInfosForUniqueWork("bill-export-hourly").get()
        assertTrue(periodic.single().state.toString(), periodic.single().state in setOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING))

        val work = WorkManager.getInstance(app)
        val today = LocalDate.now(zone)
        assertEquals(TimeUnit.HOURS.toMillis(1), periodic.single().initialDelayMillis)
        assertTrue(work.getWorkInfosForUniqueWork(BillExportScheduler.workName(today)).get().isEmpty())
        BillExportScheduler.enqueueImmediate(app, -1)
        assertEquals(1, WorkManager.getInstance(app).getWorkInfosForUniqueWork("bill-export-immediate-${LocalDate.now(zone).minusDays(1)}").get().size)

        BillExportScheduler.enqueueImmediate(app, 0)
        assertEquals(1, WorkManager.getInstance(app).getWorkInfosForUniqueWork("bill-export-immediate-${LocalDate.now(zone)}").get().size)
        // 固定一个尚未完成的前序任务，验证新的同日请求保留在后面，不能替换或并行。
        val date = today.minusDays(2)
        val name = BillExportScheduler.workName(date)
        val previous = OneTimeWorkRequestBuilder<BillExportWorker>()
            .setInitialDelay(1, TimeUnit.HOURS).build()
        work.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, previous).result.get()
        BillExportScheduler.enqueueDay(app, date)
        val chain = work.getWorkInfosForUniqueWork(name).get()
        assertEquals(2, chain.size)
        assertEquals(WorkInfo.State.ENQUEUED, chain.single { it.id == previous.id }.state)
        assertEquals(WorkInfo.State.BLOCKED, chain.single { it.id != previous.id }.state)
        work.cancelUniqueWork(name).result.get()
        PrefManager.billExportEnabled = false
        BillExportScheduler.configure(app)
        assertEquals(0, alarms.scheduledAlarms.size)
        assertEquals(WorkInfo.State.CANCELLED, WorkManager.getInstance(app).getWorkInfosForUniqueWork("bill-export-hourly").get().single().state)
    }
}
