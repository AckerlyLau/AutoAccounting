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

package net.ankio.auto.http.api

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.ezbook.server.constant.LogLevel
import org.ezbook.server.db.model.LogModel
import org.ezbook.server.tools.runCatchingExceptCancel

import org.ezbook.server.db.Db
import org.ezbook.server.platform.CoreProcess

object LogAPI {
    // 导出时固定自增 ID 上限，并推迟旧行清理。新日志仍可入库，文件写入期间无需锁住整个数据库。
    private val cleanupMutex = Mutex()

    suspend fun <T> withExportSnapshot(export: suspend (maxId: Int) -> T): T = cleanupMutex.withLock {
        export(Db.get().logDao().latestId())
    }

    // 日志缓冲队列
    private val buffer = mutableListOf<LogModel>()
    private var lastFlushTime = System.currentTimeMillis()
    private var pending: Job? = null
    // takeAllLocked 先卸下计时器再执行 IO，关库前也要等待这段已经开始的发送。
    private val timers = mutableSetOf<Job>()

    suspend fun resetForTest() {
        val jobs = synchronized(buffer) {
            buffer.clear()
            lastFlushTime = System.currentTimeMillis()
            pending = null
            timers.toList()
        }
        jobs.forEach { it.cancel() }
        jobs.forEach { it.join() }
    }

    // 批量发送参数：达到50条或超过3秒则发送
    private const val BATCH_SIZE = 50
    private const val FLUSH_INTERVAL = 3000L

    /**
     * 添加日志
     */
    suspend fun add(level: LogLevel, app: String, location: String, message: String) = withContext(Dispatchers.IO) {
        val log = LogModel(level = level, app = app, location = location, message = message)
        add(logModel = log)
    }

    /**
     * 添加日志（支持批量缓冲）
     * 当缓冲区达到BATCH_SIZE或距离上次发送超过FLUSH_INTERVAL时自动批量发送
     */
    suspend fun add(logModel: LogModel) = withContext(Dispatchers.IO) {
        val toSend = synchronized(buffer) {
            buffer.add(logModel)
            val shouldFlush = buffer.size >= BATCH_SIZE ||
                    System.currentTimeMillis() - lastFlushTime > FLUSH_INTERVAL
            if (shouldFlush) {
                takeAllLocked()
            } else {
                // 缓冲区刚开始积攒时安排一次延迟发送，否则空闲前的最后几条日志会一直滞留在内存中
                if (pending == null) {
                    pending = CoreProcess.scope.launch {
                        delay(FLUSH_INTERVAL)
                        val logs = synchronized(buffer) {
                            if (pending !== coroutineContext[Job]) return@launch
                            takeAllLocked()
                        }
                        if (logs.isNotEmpty()) send(logs)
                    }.also { job ->
                        timers.add(job)
                        job.invokeOnCompletion { synchronized(buffer) { timers.remove(job) } }
                    }
                }
                null
            }
        }
        toSend?.let { send(it) }
    }

    /** 立即发送缓冲区中的全部日志 */
    suspend fun flush() = withContext(Dispatchers.IO) {
        val toSend = synchronized(buffer) { takeAllLocked() }
        if (toSend.isNotEmpty()) send(toSend)
    }

    private fun takeAllLocked(): List<LogModel> {
        val snapshot = buffer.toList()
        buffer.clear()
        lastFlushTime = System.currentTimeMillis()
        pending = null
        return snapshot
    }

    private suspend fun send(logs: List<LogModel>) {
        runCatchingExceptCancel {
            val dao = Db.get().logDao()
            dao.insert(logs)
            cleanupMutex.withLock { dao.clearOld() }
        }.onFailure { Log.e("LogAPI", "Failed to store logs") }
    }

    suspend fun list(
        page: Int = 1, limit: Int = 10, appFilter: String = "", levelFilter: List<String> = emptyList(),
        maxId: Int = Int.MAX_VALUE,
    ): List<LogModel> = coreCall(emptyList()) {
        val validPage = page.coerceAtLeast(1)
        val validLimit = limit.coerceIn(1, 1000)
        val offset = (validPage - 1).toLong() * validLimit
        if (offset > Int.MAX_VALUE) return@coreCall emptyList()
        Db.get().logDao().loadPage(validLimit, offset.toInt(), appFilter, levelFilter.ifEmpty { null }, maxId)
    }

    suspend fun getApps(): List<String> = coreCall(emptyList()) { Db.get().logDao().getApps() }

    suspend fun clear() = coreCall(Unit) {
        flush()
        cleanupMutex.withLock { Db.get().logDao().clear() }
    }
}
