package org.ezbook.server.agent

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** Android JNI 库不可在宿主 JVM 加载。通过标准输入把合成样本交给独立 JS 运行时。 */
internal val hostJs = RuleScriptEngine { code, data ->
    val python = """
        import sys, quickjs, json
        p = json.load(sys.stdin)
        ctx = quickjs.Context()
        ctx.set_time_limit(3)
        ctx.set("data", p["data"])
        print(ctx.eval(p["code"]))
    """.trimIndent()
    val node = """
        const p=JSON.parse(require('fs').readFileSync(0,'utf8'));
        console.log(require('vm').runInNewContext(p.code, {data:p.data}, {timeout:3000}));
    """.trimIndent()
    val cmd = if (System.getenv("AGENT_TEST_QUICKJS") == "1") listOf("python3", "-c", python)
        else listOf("node", "-e", node)
    coroutineScope {
        val process = ProcessBuilder(cmd).start()
        try {
            val output = async(Dispatchers.IO) { process.inputStream.bufferedReader().use { it.readText().trim() } }
            process.outputStream.bufferedWriter().use { it.write(obj("code" to code, "data" to data).toString()) }
            check(process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0)
            output.await()
        } finally {
            process.destroyForcibly()
        }
    }
}
