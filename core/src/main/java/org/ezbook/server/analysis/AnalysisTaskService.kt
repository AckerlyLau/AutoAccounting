package org.ezbook.server.analysis

import androidx.room.withTransaction
import org.ezbook.server.ai.AiManager
import org.ezbook.server.constant.AnalysisTaskStatus
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.AnalysisTaskModel
import org.ezbook.server.log.ServerLog
import org.ezbook.server.platform.CoreProcess
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.extractJsonObject
import org.ezbook.server.tools.runCatchingExceptCancel
import java.util.concurrent.ConcurrentHashMap

object AnalysisTaskService {
    private val running = ConcurrentHashMap.newKeySet<Pair<AppDatabase, Long>>()
    private const val TIMEOUT_MS = 30 * 60 * 1000L

    data class TaskPage(
        val tasks: List<AnalysisTaskModel>,
        val total: Int,
        val page: Int,
        val size: Int,
        val totalPages: Int,
    )

    suspend fun page(page: Int, size: Int): TaskPage {
        val index = page.coerceAtLeast(1)
        val limit = size.coerceIn(1, 100)
        val offset = ((index - 1L) * limit).coerceAtMost(Int.MAX_VALUE.toLong())
        val db = Db.get()
        return db.withTransaction {
            val dao = db.analysisTaskDao()
            dao.markTimeoutTasks(System.currentTimeMillis() - TIMEOUT_MS)
            val total = dao.getCount()
            TaskPage(dao.getPage(limit, offset.toInt()), total, index, limit, ((total + limit - 1L) / limit).toInt())
        }
    }

    suspend fun create(title: String, startTime: Long, endTime: Long): Long? {
        val db = Db.get()
        val dao = db.analysisTaskDao()
        val id = db.withTransaction {
            if (dao.countByTimeRange(startTime, endTime) > 0) return@withTransaction null
            dao.insert(AnalysisTaskModel().apply {
                this.title = title
                this.startTime = startTime
                this.endTime = endTime
            })
        } ?: return null
        CoreProcess.withIO { executeTask(db, id) }
        return id
    }

    suspend fun resumePendingTasks(db: AppDatabase = Db.get()) {
        val dao = db.analysisTaskDao()
        dao.markTimeoutTasks(System.currentTimeMillis() - TIMEOUT_MS)
        val pending = db.withTransaction {
            dao.getByStatus(AnalysisTaskStatus.PROCESSING).forEach { task ->
                if ((db to task.id) !in running) finish(db, task.id, error = "分析被中断，请重新发起")
            }
            dao.getByStatus(AnalysisTaskStatus.PENDING)
        }
        pending.forEach { executeTask(db, it.id) }
    }

    private suspend fun executeTask(db: AppDatabase, taskId: Long) {
        val key = db to taskId
        if (!running.add(key)) return
        try {
            runTask(db, taskId)
        } finally {
            running.remove(key)
        }
    }

    private suspend fun runTask(db: AppDatabase, taskId: Long) {
        val dao = db.analysisTaskDao()

        runCatchingExceptCancel {
            ServerLog.d("AI分析任务开始执行，ID: $taskId")
            val task = db.withTransaction {
                val row = dao.getById(taskId) ?: return@withTransaction null
                if (row.status != AnalysisTaskStatus.PENDING) return@withTransaction null
                dao.updateStatus(taskId, AnalysisTaskStatus.PROCESSING)
                row
            } ?: return

            if (!SettingUtils.featureAiAvailable() || !SettingUtils.aiMonthlySummary()) {
                finish(db, taskId, error = "AI功能未启用")
                return
            }

            dao.updateProgress(taskId, 10)
            ServerLog.d("AI分析任务进入处理中，ID: $taskId")

            // 获取账单摘要、样本与结构化数据，减少AI解析歧义
            val dataSummary = SummaryService.generateSummary(task.startTime, task.endTime, task.title)
            ServerLog.d("AI分析摘要已生成，ID: $taskId")

            if (dataSummary.isEmpty()) {
                finish(db, taskId, error = "收支数据为空")
                return
            }

            dao.updateProgress(taskId, 30)

            // 构建AI分析请求，并明确字段范围避免模型臆造
            val userInput = """
                请严格基于以下结构化数据（JSON）与账单样本生成财务分析报告：

                时间范围：${task.title}（${fmtDay(task.startTime)} 至 ${fmtDay(task.endTime)}）
                措辞要求：所有文案都用“${task.title}”或“本期”指代该时间范围，禁止使用“本月”“本周”“今年”等与所选范围不一致的说法。
                输出要求：只输出一个合法 JSON 对象，不要代码块、不要解释。

                结构化数据JSON：
                $dataSummary
            """.trimIndent()

            dao.updateProgress(taskId, 50)

            val prompt = SettingUtils.aiSummaryPrompt()
            suspend fun request() = AiManager.getInstance().request(prompt, userInput)
                .getOrElse { error("AI分析失败") }
            val first = request()
            val content = extractJsonObject(first) ?: run {
                ServerLog.w("AI分析结果不是合法 JSON，重试一次，ID: $taskId")
                val retry = request()
                extractJsonObject(retry) ?: retry
            }
            dao.updateProgress(taskId, 90)
            finish(db, taskId, content)
        }.onFailure {
            ServerLog.e("执行AI分析任务失败，ID: $taskId")
            finish(db, taskId, error = "AI分析失败，请重试")
        }
    }

    /** 任务可能已被清理或标为超时，迟到的 AI 响应不得覆盖最终状态。 */
    private suspend fun finish(db: AppDatabase, id: Long, content: String? = null, error: String? = null) {
        db.withTransaction {
            val dao = db.analysisTaskDao()
            val task = dao.getById(id) ?: return@withTransaction
            if (task.status != AnalysisTaskStatus.PROCESSING) return@withTransaction
            task.updateTime = System.currentTimeMillis()
            task.errorMessage = error
            task.resultHtml = content
            if (error == null) {
                task.status = AnalysisTaskStatus.COMPLETED
                task.progress = 100
            } else {
                task.status = AnalysisTaskStatus.FAILED
            }
            dao.update(task)
        }
    }

    private fun fmtDay(t: Long): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA).format(java.util.Date(t))
}
