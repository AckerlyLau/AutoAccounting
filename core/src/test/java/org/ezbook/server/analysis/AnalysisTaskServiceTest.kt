package org.ezbook.server.analysis

import com.google.gson.Gson
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import net.ankio.auto.http.api.AnalysisTaskAPI
import net.ankio.auto.http.api.SettingAPI
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.ezbook.server.constant.AnalysisTaskStatus
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.AnalysisTaskModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.runtime.CoreRuntime
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AnalysisTaskServiceTest : CoreTestBase() {
    private val dao get() = db.analysisTaskDao()

    private suspend fun enableSummary(mock: MockWebServer) {
        CoreRuntime.setApiKeyProvider { "test" }
        assertTrue(SettingAPI.setBatch(mapOf(
            Setting.FEATURE_AI_AVAILABLE to "true",
            Setting.AI_MONTHLY_SUMMARY to "true",
            Setting.API_PROVIDER to "ChatGPT",
            Setting.API_MODEL to "test",
            Setting.API_URI to mock.url("/").toString().trimEnd('/'),
        )))
    }

    private fun response(content: String) = MockResponse().setHeader("Content-Type", "application/json")
        .setBody("""{"choices":[{"message":{"role":"assistant","content":${Gson().toJson(content)}}}]}""")

    private suspend fun awaitTerminal(id: Long): AnalysisTaskModel = withTimeout(5_000) {
        db.invalidationTracker.createFlow("AnalysisTaskModel")
            .map { checkNotNull(dao.getById(id)) }
            .first { it.status == AnalysisTaskStatus.COMPLETED || it.status == AnalysisTaskStatus.FAILED }
    }

    @Test fun duplicateTimeRangesAreClaimedOnlyOnce() = runBlocking<Unit> {
        assertTrue(AnalysisTaskAPI.getAllTasks().isEmpty())
        MockWebServer().use { mock ->
            val arrived = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val valid = """{"period":"本月"}"""
            mock.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    arrived.complete(Unit)
                    if (!release.await(15, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                    return response(valid)
                }
            }
            mock.start()
            enableSummary(mock)
            db.billInfoDao().insert(BillInfoModel(money = 3.0, time = 1L))

            // 只有活动任务占用时间段。等全部申请返回后才放行首个模型响应。
            val id = try {
                withTimeout(10_000) {
                    val requests = List(6) { async { AnalysisTaskAPI.createTask("本月", 1, 2) } }
                    arrived.await()
                    val ids = requests.awaitAll()
                    val activeId = ids.filterNotNull().single()
                    val task = AnalysisTaskAPI.getTaskById(activeId)!!
                    assertEquals("本月", task.title)
                    assertEquals(AnalysisTaskStatus.PROCESSING, task.status)
                    assertEquals(1, dao.countByTimeRange(1, 2))
                    assertNull(AnalysisTaskAPI.createTask("本月", 1, 2))
                    assertEquals(activeId, AnalysisTaskAPI.getAllTasks().single().id)
                    assertEquals(1, mock.requestCount)
                    activeId
                }
            } finally {
                release.countDown()
            }
            val completed = awaitTerminal(id)
            assertEquals(AnalysisTaskStatus.COMPLETED, completed.status)
            assertEquals(valid, completed.resultHtml)
            assertEquals(1, mock.requestCount)
        }
    }

    @Test fun failedTimeRangeCanBeRetriedWithoutDeletingHistory() = runBlocking<Unit> {
        assertTrue(SettingAPI.setBatch(mapOf(Setting.FEATURE_AI_AVAILABLE to "false")))
        suspend fun submit(): Long {
            val id = checkNotNull(AnalysisTaskAPI.createTask("本月", 1, 2))
            val task = awaitTerminal(id)
            assertEquals("本月", AnalysisTaskAPI.getTaskById(id)!!.title)
            assertEquals(AnalysisTaskStatus.FAILED, task.status)
            assertEquals("AI功能未启用", task.errorMessage)
            assertEquals(0, dao.countByTimeRange(1, 2))
            return id
        }
        val id = submit()
        val retryId = submit()
        assertNotEquals(id, retryId)
        assertEquals(2, AnalysisTaskAPI.getAllTasks().size)
        assertTrue(AnalysisTaskAPI.deleteTask(id))
        assertNull(AnalysisTaskAPI.getTaskById(id))
        assertEquals(retryId, AnalysisTaskAPI.getAllTasks().single().id)
        assertTrue(AnalysisTaskAPI.clearAllTasks())
        assertTrue(AnalysisTaskAPI.getAllTasks().isEmpty())
        assertEquals(0, dao.getCount())
    }

    @Test fun pageClampsBoundsAndExpiresOnlyUnfinishedTasks() = runBlocking<Unit> {
        val states = listOf(AnalysisTaskStatus.PENDING, AnalysisTaskStatus.PROCESSING, AnalysisTaskStatus.COMPLETED)
        val ids = states.map { state ->
            dao.insert(AnalysisTaskModel().apply {
                status = state
                updateTime = System.currentTimeMillis() - 31 * 60_000
            })
        }
        val page = AnalysisTaskAPI.getPage(-1, 2)!!
        assertEquals(1, page.page)
        assertEquals(2, page.size)
        assertEquals(3, page.total)
        assertEquals(2, page.totalPages)
        assertEquals(2, page.tasks.size)
        assertEquals(1, AnalysisTaskAPI.getTasksPage(2, 2).size)
        assertEquals(100, AnalysisTaskAPI.getPage(1, 1000)!!.size)
        assertEquals(1, AnalysisTaskAPI.getPage(1, 0)!!.size)
        ids.take(2).forEach {
            assertEquals(AnalysisTaskStatus.FAILED, dao.getById(it)!!.status)
            assertEquals("任务超时", dao.getById(it)!!.errorMessage)
        }
        assertEquals(AnalysisTaskStatus.COMPLETED, dao.getById(ids.last())!!.status)
    }

    @Test fun lateProgressCannotRewriteTimedOutTask() = runBlocking<Unit> {
        val id = dao.insert(AnalysisTaskModel().apply {
            status = AnalysisTaskStatus.PROCESSING
            progress = 50
            updateTime = System.currentTimeMillis() - 31 * 60_000L
        })
        val failed = AnalysisTaskAPI.getTasksPage(1, 10).single { it.id == id }
        assertEquals(AnalysisTaskStatus.FAILED, failed.status)
        dao.updateProgress(id, 90, failed.updateTime + 1000)
        val after = dao.getById(id)!!
        assertEquals(50, after.progress)
        assertEquals(failed.updateTime, after.updateTime)
        assertEquals("任务超时", after.errorMessage)
        assertNull(after.resultHtml)
    }

    @Test fun pendingTaskResumesAndRetriesMalformedJsonExactlyOnce() = runBlocking<Unit> {
        MockWebServer().use { mock ->
            mock.start()
            val valid = """{"period":"本周"}"""
            mock.enqueue(response("""{"period":"""))
            mock.enqueue(response(valid))
            enableSummary(mock)
            db.billInfoDao().insert(BillInfoModel(money = 3.0, time = 1L))
            val id = dao.insert(AnalysisTaskModel().apply {
                title = "本周"
                startTime = 1
                endTime = 2
            })
            coroutineScope {
                repeat(2) { launch { AnalysisTaskService.resumePendingTasks() } }
            }
            val task = dao.getById(id)!!
            assertEquals(task.errorMessage, AnalysisTaskStatus.COMPLETED, task.status)
            assertEquals(100, task.progress)
            assertEquals(valid, task.resultHtml)
            assertEquals(2, mock.requestCount)
        }
    }

    @Test fun restartResolvesInterruptedTasksAndOnlyLiveStatesBlockResubmission() = runBlocking<Unit> {
        val id = dao.insert(AnalysisTaskModel().apply { startTime = 10; endTime = 20; status = AnalysisTaskStatus.PROCESSING })
        assertEquals(1, dao.countByTimeRange(10, 20))
        AnalysisTaskService.resumePendingTasks()
        assertEquals(AnalysisTaskStatus.FAILED, dao.getById(id)!!.status)
        assertEquals(0, dao.countByTimeRange(10, 20))
        dao.updateStatus(id, AnalysisTaskStatus.COMPLETED)
        assertEquals(0, dao.countByTimeRange(10, 20))
        dao.updateStatus(id, AnalysisTaskStatus.FAILED)
        assertNotNull(AnalysisTaskAPI.createTask("again", 10, 20))
    }

    @Test fun noAiRequestWhenBothTotalsAreEmpty() = runBlocking<Unit> {
        MockWebServer().use { mock ->
            mock.start()
            mock.enqueue(MockResponse().setResponseCode(500))
            enableSummary(mock)
            val id = dao.insert(AnalysisTaskModel().apply { startTime = 10; endTime = 20 })
            AnalysisTaskService.resumePendingTasks()
            assertEquals(AnalysisTaskStatus.FAILED, dao.getById(id)!!.status)
            assertEquals("收支数据为空", dao.getById(id)!!.errorMessage)
            assertEquals(0, mock.requestCount)
        }
    }
}
