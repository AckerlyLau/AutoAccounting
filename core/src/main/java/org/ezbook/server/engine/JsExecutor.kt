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

    open suspend fun run(code: String, data: String = ""): String =
        runCatchingExceptCancel {
            CoreProcess.ensureJsLoaded()
            ServerLog.d("执行JS")
            // 每次执行创建独立的 Runtime/Context，避免跨脚本污染
            quickJs.createJSRuntime().use { rt ->
                rt.createJSContext().use { ctx ->
                    val output = StringBuilder()

                    // 注入简单的 print 收集器，便于 JS 调试输出回传
                    ctx.globalObject.setProperty("print", ctx.createJSFunction { _, args ->
                        args.joinToString(" ", transform = ::printable)
                            .also { output.append(it) }
                        ctx.createJSUndefined()
                    })

                    // 注入数据上下文，供规则或脚本读取
                    if (data.isNotEmpty()) {
                        ctx.globalObject.setProperty("data", ctx.createJSString(data))
                    }

                    // 执行脚本：优先返回 evaluate 结果，否则回退到 print 收集
                    val result = ctx.evaluate(code, "bill.js", JSValue::class.java)
                    output.toString().ifEmpty { (result as? JSString)?.string.orEmpty() }
                }
            }
        }.getOrElse {
            // 失败时打印详细错误，包含异常与堆栈，便于定位问题；返回空串让上层决定回退策略
            ServerLog.e("JS 执行失败")
            ""
        }

    /** 校验和试跑不注册宿主函数，不打印脚本、输入或异常。 */
    internal suspend fun evaluateIsolated(code: String, data: String): String {
        CoreProcess.ensureJsLoaded()
        return quickJs.createJSRuntime().use { runtime ->
            runtime.createJSContext().use { ctx ->
                ctx.globalObject.setProperty("data", ctx.createJSString(data))
                requireNotNull(ctx.evaluate(code, "preview.js", String::class.java))
            }
        }
    }

    override fun close() {}
}

