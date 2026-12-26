package net.ankio.auto.utils

import android.content.Context
import android.content.Intent
import android.os.Build
import net.ankio.auto.BuildConfig
import net.ankio.auto.ui.activity.ErrorActivity
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.system.exitProcess

class ExceptionHandler private constructor(private val context: Context) :
    Thread.UncaughtExceptionHandler {

    private var mDefaultHandler: Thread.UncaughtExceptionHandler? = null

    init {
        mDefaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler(this)
    }

    companion object {

        // 初始化，在Application的onCreate里调用即可
        fun init(context: Context) {
            ExceptionHandler(context)
            runCatching { prune(context) }
        }


        // 崩溃文件只保留异常类型和位置，不收录第三方异常正文。
        private fun buildExceptionLog(e: Throwable, label: String = "主线程异常"): String {
            val sb = StringBuilder()
            sb.append("【$label】\n")
            sb.append("App版本: ${BuildConfig.VERSION_NAME}\n")
            sb.append("版本号: ${BuildConfig.VERSION_CODE}\n")
            sb.append("设备型号: ${Build.MODEL}\n")
            sb.append("系统版本: ${Build.VERSION.RELEASE}\n")
            sb.append("品牌: ${Build.BRAND}\n")
            sb.append(
                "异常时间: ${
                    SimpleDateFormat(
                        "yyyy-MM-dd HH:mm:ss",
                        Locale.getDefault()
                    ).format(Date())
                }\n\n"
            )
            collectStackTrace(e, sb)
            return sb.toString()
        }

        private fun collectStackTrace(e: Throwable, sb: StringBuilder) {
            val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
            var current: Throwable? = e
            while (current != null && seen.add(current)) {
                if (current !== e) sb.append("Caused by: ")
                sb.appendLine(current.javaClass.name)
                current.stackTrace.forEach { sb.appendLine("\tat $it") }
                current = current.cause
            }
        }

        internal fun prune(context: Context) {
            val oldest = System.currentTimeMillis() - 7 * 86_400_000L
            File(context.cacheDir, "crash").listFiles()?.filter { it.isFile }
                ?.sortedByDescending { it.lastModified() }?.forEachIndexed { index, file ->
                    if (index >= 10 || file.lastModified() < oldest) file.delete()
                }
        }

        private fun saveLogToLocal(ctx: Context, msg: String, tag: String = "crash") {
            try {
                val logDir = File(ctx.cacheDir, "crash")
                if (!logDir.exists()) logDir.mkdirs()
                val file = File(logDir, "${tag}_${System.currentTimeMillis()}.log")
                FileOutputStream(file).use { it.write(msg.toByteArray()) }
                prune(ctx)
            } catch (ex: Exception) {
                // ignore
            }
        }
    }

    private val handling = java.util.concurrent.atomic.AtomicBoolean()

    override fun uncaughtException(
        t: Thread,
        e: Throwable,
    ) {
        val msg = buildExceptionLog(e, "主线程未捕获异常")
        saveLogToLocal(context, msg)

        if (!AppForegroundTracker.isForeground() || AppForegroundTracker.showingError() ||
            e.stackTrace.any { it.className == ErrorActivity::class.java.name } ||
            !handling.compareAndSet(false, true)) {
            mDefaultHandler?.uncaughtException(t, e)
            return
        }
        try {
            val intent = Intent(context, ErrorActivity::class.java)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK) // 清除其他Activity
            intent.putExtra("msg", msg.take(64 * 1024))
            intent.putExtra("isErrorActivity", true)
            context.startActivity(intent)
        } catch (ex: Exception) {
            mDefaultHandler?.uncaughtException(t, e)
            return
        }

        exitProcess(0)
    }
}


