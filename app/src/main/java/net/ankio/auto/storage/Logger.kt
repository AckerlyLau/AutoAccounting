package net.ankio.auto.storage

import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong
import net.ankio.auto.BuildConfig
import org.ezbook.server.runtime.CoreRuntime
import net.ankio.auto.http.api.LogAPI
import net.ankio.auto.utils.DateUtils
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.LogLevel
import org.ezbook.server.db.model.LogModel
import org.ezbook.server.log.BaseLogger
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.*

/**
 * 日志工具类，支持写入核心日志库和按需导出到本地文件。
 *
 * 主要功能：
 * 1. 提供统一的日志输出接口（d, i, w, e）
 * 2. 自动获取调用类名作为日志标签
 * 3. 支持日志级别过滤（DEBUG模式下才输出DEBUG日志）
 * 4. 通过 LogAPI 将日志写入本地数据库
 * 5. 支持导出时生成本地日志文件
 * 6. 支持分页读取日志记录
 *
 * 使用示例：
 * ```
 * Logger.d("调试信息")
 * Logger.i("普通信息")
 * Logger.w("警告信息")
 * Logger.e("错误信息", exception)
 * ```
 */
object Logger : BaseLogger() {
    /** 日志文件存储目录名 */
    private const val LOG_DIR = "logs"

    /** 日志时间格式 */
    private const val FORMAT = "yyyy-MM-dd HH:mm:ss.SSS"

    /**
     * 删除日志文件夹并重新创建
     *
     * @param context 应用上下文
     */
    private fun cleanLogDir(context: Context) {
        val dir = File(context.cacheDir, LOG_DIR)
        if (dir.exists()) {
            dir.deleteRecursively()
        }
        dir.mkdirs()
    }

    private val scope = CoroutineScope(SupervisorJob())

    private val submitted = AtomicLong()
    private val processed = MutableStateFlow(0L)
    private val queue = Channel<LogModel>(256, BufferOverflow.DROP_OLDEST) {
        processed.update { it + 1 }
    }

    init {
        scope.launch(Dispatchers.IO) {
            for (log in queue) {
                try {
                    LogAPI.add(log)
                } catch (e: CancellationException) {
                    if (!isActive) throw e
                } catch (_: Exception) {
                    Log.e("Logger", "Failed to store log")
                } finally {
                    processed.update { it + 1 }
                }
            }
        }
    }

    private fun diagnostic(msg: String, tr: Throwable?): String =
        (LogPrivacy.clean(msg) + (tr?.let { "\n" + LogPrivacy.trace(it) } ?: "")).trimEnd()

    /**
     * 格式化日志模型为字符串
     *
     * @param logModel 日志模型对象
     * @return 格式化后的日志字符串
     */
    private fun formatLog(logModel: LogModel): String {
        val timestamp = DateUtils.stampToDate(logModel.time, FORMAT)
        val level = when (logModel.level) {
            LogLevel.DEBUG -> "D"
            LogLevel.INFO -> "I"
            LogLevel.WARN -> "W"
            LogLevel.ERROR -> "E"
            LogLevel.FATAL -> "F"
            else -> "D"
        }
        return "[$timestamp] $level/${logModel.app}/${logModel.location}: ${LogPrivacy.clean(logModel.message)}"
    }

    override fun logcatFormater(
        priority: LogLevel, file: String, line: Int, msg: String, tr: Throwable?
    ): String {
        var prefix = "[ 自动记账A ]"
        if (line != -1) prefix = "$prefix($file:$line) "

        return prefix + diagnostic(msg, tr)
    }

    override fun logModelFormater(
        priority: LogLevel, className: String, file: String, line: Int, msg: String, tr: Throwable?
    ): LogModel = LogModel(
        level = priority,
        app = BuildConfig.APPLICATION_ID,
        // location 统一为 "类名(File.kt:行号)"
        location = className + if (line != -1) "($file:$line)" else "",
        message = diagnostic(msg, tr)
    )

    override fun onLogModel(model: LogModel) {
        submitted.incrementAndGet()
        if (!queue.trySend(model).isSuccess) processed.update { it + 1 }
    }


    /**
     * 生成系统信息头部
     *
     * @param context 应用上下文
     * @return 系统信息字符串
     */
    private suspend fun generateSystemInfo(context: Context): String {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val appVersion = "${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE})"
        val androidVersion = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        val deviceInfo = "${Build.BRAND} ${Build.MODEL}"


        // 获取规则版本
        val ruleVersion = runCatching {
            net.ankio.auto.utils.PrefManager.ruleVersion.ifEmpty { "未知" }
        }.getOrElse { "获取失败" }

        return buildString {
            appendLine("=".repeat(60))
            appendLine("自动记账日志文件")
            appendLine("=".repeat(60))
            appendLine("导出时间: $timestamp")
            appendLine("应用版本: $appVersion")
            appendLine("规则版本: $ruleVersion")
            appendLine("核心版本: ${CoreRuntime.versionName}")
            appendLine("安卓版本: $androidVersion")
            appendLine("设备信息: $deviceInfo")
            appendLine("=".repeat(60))
            appendLine()
        }
    }

    /**
     * 打包日志文件
     * 删除日志文件夹并重建，然后按页读取本地日志并写入文件
     *
     * @param context 应用上下文
     * @return 打包后的日志文件
     */
    suspend fun packageLogs(context: Context): File = withContext(Dispatchers.IO) {
        // Drain entries already submitted without waiting for an idle application.
        val through = submitted.get()
        processed.first { it >= through }
        LogAPI.flush()
        LogAPI.withExportSnapshot { maxId -> writeLogFile(context, maxId) }
    }

    private suspend fun writeLogFile(context: Context, maxId: Int): File {
        cleanLogDir(context)
        val dir = File(context.cacheDir, LOG_DIR)
        if (!dir.exists()) dir.mkdirs()
        val date = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.getDefault()).format(Date())
        val file = File(dir, "AutoAccounting_$date.log")

        BufferedWriter(FileWriter(file, false)).use { writer ->
            writer.append(LogPrivacy.clean(generateSystemInfo(context)))
            var index = 1
            do {
                val logs = LogAPI.list(index, 1000, maxId = maxId)
                logs.forEach { writer.append(formatLog(it)).append('\n') }
                index++
            } while (logs.size == 1000 && index <= 20)
        }

        return file
    }

    // 日志绝不能拖垮调用方：配置存储未就绪（MMKV 未初始化，如进程早期/JVM 测试）时按非调试处理
    override fun isDebugMode(): Boolean = !net.ankio.auto.storage.backup.BackupGate.closed && runCatching { PrefManager.debugMode }.getOrDefault(false)
}
