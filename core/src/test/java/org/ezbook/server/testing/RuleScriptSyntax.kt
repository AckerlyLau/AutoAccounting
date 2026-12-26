package org.ezbook.server.testing

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 宿主没有 Android QuickJS JNI。只校验语法，不执行包内代码，错误原文不进入测试日志。 */
internal fun checkRuleScript(script: String) {
    val process = ProcessBuilder("node", "--check")
        .redirectErrorStream(true)
        .redirectOutput(java.io.File(if (java.io.File.separatorChar == '/') "/dev/null" else "NUL"))
        .start()
    try {
        val input = CompletableFuture.runAsync {
            process.outputStream.bufferedWriter().use { it.write(script) }
        }
        check(process.waitFor(10, TimeUnit.SECONDS))
        input.get(1, TimeUnit.SECONDS)
        check(process.exitValue() == 0)
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
}
