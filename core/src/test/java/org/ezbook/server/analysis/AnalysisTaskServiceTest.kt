package org.ezbook.server.analysis

import com.google.gson.Gson
import kotlinx.coroutines.*
import net.ankio.auto.http.api.AnalysisTaskAPI
import net.ankio.auto.http.api.SettingAPI
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.ezbook.server.constant.AnalysisTaskStatus
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.AnalysisTaskModel
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class AnalysisTaskServiceTest : CoreTestBase() {
    private val dao get() = db.analysisTaskDao()

    @Test fun duplicateTimeRangesAreClaimedOnlyOnce() = runBlocking<Unit> {
        assertTrue(AnalysisTaskAPI.getAllTasks().isEmpty())
        val ids = List(6) { async { AnalysisTaskAPI.createTask("本月", 1, 2) } }.awaitAll()
        val id = ids.filterNotNull().single()
        assertEquals("本月", AnalysisTaskAPI.getTaskById(id)!!.title)
        withTimeout(5000) {
            while (dao.getById(id)?.status != AnalysisTaskStatus.FAILED) delay(10)
        }
        assertEquals("AI功能未启用", dao.getById(id)!!.errorMessage)
        assertTrue(AnalysisTaskAPI.deleteTask(id))
        assertNull(AnalysisTaskAPI.getTaskById(id))
        assertTrue(AnalysisTaskAPI.clearAllTasks())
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
            fun response(content: String) = MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":${Gson().toJson(content)}}}]}""")
            val valid = """{"period":"本周"}"""
            mock.enqueue(response("""{"period":"""))
            mock.enqueue(response(valid))
            assertTrue(SettingAPI.setBatch(mapOf(
                Setting.FEATURE_AI_AVAILABLE to "true",
                Setting.AI_MONTHLY_SUMMARY to "true",
                Setting.API_PROVIDER to "ChatGPT",
                Setting.API_MODEL to "test",
                Setting.API_KEY to "test",
                Setting.API_URI to mock.url("/").toString().trimEnd('/'),
            )))
            db.billInfoDao().insert(org.ezbook.server.db.model.BillInfoModel(money = 3.0, time = 1L))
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
            SettingAPI.setBatch(mapOf(Setting.FEATURE_AI_AVAILABLE to "true", Setting.AI_MONTHLY_SUMMARY to "true",
                Setting.API_PROVIDER to "ChatGPT", Setting.API_MODEL to "test", Setting.API_KEY to "test",
                Setting.API_URI to mock.url("/").toString().trimEnd('/')))
            val id = dao.insert(AnalysisTaskModel().apply { startTime = 10; endTime = 20 })
            AnalysisTaskService.resumePendingTasks()
            assertEquals(AnalysisTaskStatus.FAILED, dao.getById(id)!!.status)
            assertEquals("收支数据为空", dao.getById(id)!!.errorMessage)
            assertEquals(0, mock.requestCount)
        }
    }
}
