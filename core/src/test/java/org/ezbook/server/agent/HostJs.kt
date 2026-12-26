package org.ezbook.server.agent

import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** 每个测试 JVM 共用进程，但每次执行都创建全新的 JS 上下文。每行一个 JSON 请求和响应。 */
internal class HostJsWorker : RuleScriptEngine, AutoCloseable {
    private val mutex = Mutex()
    private var worker: Worker? = null
    internal val process get() = worker?.process

    override suspend fun evaluate(code: String, data: String): String = withContext(Dispatchers.IO) {
        mutex.withLock {
            val request = obj("code" to code, "data" to data).toString()
            try {
                exchange(request)
            } catch (_: IOException) {
                close()
                try {
                    exchange(request)
                } catch (_: IOException) {
                    val last = worker
                    close()
                    error("JS worker disconnected exit=${last?.exit()} stderr=${last?.diagnostic}")
                }
            }
        }
    }

    private fun exchange(request: String): String {
        val active = worker ?: Worker().also { worker = it }
        // 子进程或管道失去响应时，JVM 的 readLine 无法靠协程超时中断。
        val deadline = timer.schedule({ active.process.destroyForcibly() }, 10, TimeUnit.SECONDS)
        val line = try {
            active.writer.apply { write(request); newLine(); flush() }
            active.reader.readLine() ?: throw IOException()
        } finally {
            deadline.cancel(false)
        }
        val result = JsonParser.parseString(line).asJsonObject
        check(result.has("value")) { "JS evaluation failed (${result["error"].asString})" }
        return result["value"].asString
    }

    override fun close() {
        worker?.let {
            it.process.destroyForcibly().waitFor(2, TimeUnit.SECONDS)
            it.drain.join(1000)
            it.reader.close()
            runCatching { it.writer.close() }
        }
        worker = null
    }

    private class Worker {
        val process = ProcessBuilder(if (System.getenv("AGENT_TEST_QUICKJS") == "1")
            listOf("python3", "-u", "-c", python) else listOf("node", "-e", node)).start()
        val writer = process.outputStream.bufferedWriter()
        val reader = process.inputStream.bufferedReader()
        @Volatile var diagnostic = "empty"
        // 只汇总错误类型，不回显子进程可能带出的脚本、账单或凭据。
        val drain = thread(isDaemon = true, name = "host-js-stderr") {
            runCatching {
                process.errorStream.bufferedReader().forEachLine { line ->
                    diagnostic = when {
                        "ModuleNotFoundError" in line -> "missing module"
                        "SyntaxError" in line -> "syntax error"
                        "memory" in line.lowercase() -> "memory error"
                        else -> if (diagnostic == "empty") "worker error" else diagnostic
                    }
                }
            }
        }
        fun exit() = if (process.isAlive) null else process.exitValue()
    }

    private companion object {
        val timer = java.util.concurrent.ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "host-js-watchdog").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
        val python = """
            import sys, quickjs, json
            for line in sys.stdin:
                try:
                    p = json.loads(line)
                    ctx = quickjs.Context()
                    ctx.set_time_limit(3)
                    ctx.set("data", p["data"])
                    print(json.dumps({"value": str(ctx.eval(p["code"]))}))
                except Exception:
                    print('{"error":"script"}')
        """.trimIndent()
        val node = """
            const vm = require('vm');
            require('readline').createInterface({input: process.stdin}).on('line', line => {
              try {
                const p = JSON.parse(line);
                const value = vm.runInNewContext(p.code, {data:p.data}, {timeout:3000});
                console.log(JSON.stringify({value:String(value)}));
              } catch {
                console.log('{"error":"script"}');
              }
            });
        """.trimIndent()
    }
}

internal val hostJs: RuleScriptEngine = HostJsWorker()
