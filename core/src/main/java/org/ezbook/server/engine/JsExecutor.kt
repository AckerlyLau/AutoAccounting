/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package org.ezbook.server.engine

import com.shiqi.quickjs.JSRuntime
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.shiqi.quickjs.JSBoolean
import com.shiqi.quickjs.JSNull
import com.shiqi.quickjs.JSNumber
import com.shiqi.quickjs.JSString
import com.shiqi.quickjs.JSUndefined
import com.shiqi.quickjs.JSValue
import com.shiqi.quickjs.QuickJS
import org.ezbook.server.log.ServerLog
import org.ezbook.server.platform.CoreProcess
import org.ezbook.server.tools.runCatchingExceptCancel
import java.io.Closeable

/**
 * 轻量级 JS 执行器，集中管理 QuickJS 生命周期，避免重复创建 Runtime/Context
 */
internal fun printable(value: JSValue?): String = when (value) {
    is JSString -> value.string
    is JSUndefined -> "undefined"
    is JSNull, null -> "null"
    is JSBoolean -> value.boolean.toString()
    is JSNumber -> value.double.let { if (it == it.toInt().toDouble()) it.toInt().toString() else it.toString() }
    else -> "[object Object]"
}

open class JsExecutor : Closeable {

    private val quickJs by lazy { QuickJS.Builder().build() }

    private suspend fun limitedRuntime(): JSRuntime {
        val context = currentCoroutineContext()
        context.ensureActive()
        val limit = JsBudget(context[Job])
        return quickJs.createJSRuntime().apply {
            setMallocLimit(32 * 1024 * 1024)
            setMaxStackSize(512 * 1024)
            setInterruptHandler { limit.interrupted() }
        }
    }

    open suspend fun run(code: String, data: String = ""): String =
        runCatchingExceptCancel {
            CoreProcess.ensureJsLoaded()
            ServerLog.d("执行JS")
            // 每次执行创建独立的 Runtime/Context，避免跨脚本污染
            limitedRuntime().use { rt ->
                rt.createJSContext().use { ctx ->
                    val output = StringBuilder()
                    var overflow = false

                    // 注入简单的 print 收集器，便于 JS 调试输出回传
                    ctx.globalObject.setProperty("print", ctx.createJSFunction { _, args ->
                        for ((index, arg) in args.withIndex()) {
                            if (overflow) break
                            val text = printable(arg)
                            if (output.length + text.length + index.coerceAtMost(1) > 1024 * 1024) {
                                overflow = true
                                break
                            }
                            if (index > 0) output.append(' ')
                            output.append(text)
                        }
                        ctx.createJSUndefined()
                    })

                    // 注入数据上下文，供规则或脚本读取
                    if (data.isNotEmpty()) {
                        ctx.globalObject.setProperty("data", ctx.createJSString(data))
                    }

                    // 执行脚本：优先返回 evaluate 结果，否则回退到 print 收集
                    val result = ctx.evaluate(code, "bill.js", JSValue::class.java)
                    currentCoroutineContext().ensureActive()
                    check(!overflow)
                    output.toString().ifEmpty { (result as? JSString)?.string.orEmpty() }
                }
            }
        }.getOrElse {
            // 失败时打印详细错误，包含异常与堆栈，便于定位问题；返回空串让上层决定回退策略
            currentCoroutineContext().ensureActive()
            ServerLog.e("JS 执行失败")
            ""
        }

    /** 云规则预检只生成字节码，不执行脚本、不注入数据或注册宿主函数。 */
    internal suspend fun compileOnly(code: String) {
        CoreProcess.ensureJsLoaded()
        try {
            limitedRuntime().use { runtime ->
                runtime.createJSContext().use { context ->
                    check(context.compileJsToBytecode(code).isNotEmpty())
                }
            }
        } finally {
            currentCoroutineContext().ensureActive()
        }
    }

    /** 校验和试跑不注册宿主函数，不打印脚本、输入或异常。 */
    internal suspend fun evaluateIsolated(code: String, data: String): String {
        CoreProcess.ensureJsLoaded()
        return try {
            limitedRuntime().use { runtime ->
                runtime.createJSContext().use { ctx ->
                    ctx.globalObject.setProperty("data", ctx.createJSString(data))
                    requireNotNull(ctx.evaluate(code, "preview.js", String::class.java))
                }
            }
        } finally {
            currentCoroutineContext().ensureActive()
        }
    }

    override fun close() {}
}

/** 单次识别或试跑的单调时钟预算，QuickJS 轮询时也同时观察调用方取消。 */
internal class JsBudget(private val job: Job?, private val start: Long = System.nanoTime()) {
    fun interrupted(now: Long = System.nanoTime()): Boolean =
        job?.isActive == false || now - start >= 3_000_000_000L
}
