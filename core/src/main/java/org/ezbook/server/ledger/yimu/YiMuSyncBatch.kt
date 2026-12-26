package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * 只跟踪进行中的同步，任务（包括取消）结束即释放。
 * 解除关联后，旧批次里尚未出队的账单不能转成新增。
 * 写入、撤销和删除后，在途的哨兵或退款查询也不能用旧响应覆盖最新镜像。
 */
internal class YiMuSyncBatch private constructor() : AbstractCoroutineContextElement(Key) {
    @Volatile private var invalidated = false
    private val detached = ConcurrentHashMap.newKeySet<Long>()
    private val changed = ConcurrentHashMap.newKeySet<String>()

    companion object Key : CoroutineContext.Key<YiMuSyncBatch> {
        private val running = CopyOnWriteArraySet<YiMuSyncBatch>()

        suspend fun <T> run(block: suspend () -> T): T {
            if (coroutineContext[Key] != null) return block()
            val batch = YiMuSyncBatch()
            running.add(batch)
            try {
                return withContext(batch) { block() }
            } finally {
                running.remove(batch)
            }
        }

        fun invalidateAll() { running.forEach { it.invalidated = true } }

        fun invalidate(localId: Long) {
            if (localId > 0) running.forEach { it.detached.add(localId) }
        }

        fun mirrorChanged(remoteId: String) {
            if (remoteId.isNotBlank()) running.forEach { it.changed.add(remoteId) }
        }

        suspend fun stale(remoteId: String) = coroutineContext[Key]?.let { it.invalidated || remoteId in it.changed } == true

        suspend fun detached(localId: Long) = coroutineContext[Key]?.let { it.invalidated || localId in it.detached } == true
    }
}
