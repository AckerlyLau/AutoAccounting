package net.ankio.auto.ui.screen.common

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class PagedListTest {
    @Test fun lateLoadCannotUnlockOrTruncateNewQuery() = runTest {
        val old = CompletableDeferred<Unit>()
        val fresh = CompletableDeferred<Unit>()
        val pages = mutableListOf<Int>()
        val list = PagedList(this, 1) { page, _ ->
            pages += page
            when (pages.size) {
                1 -> listOf(1)
                2 -> withContext(NonCancellable) { old.await(); emptyList() }
                3 -> { fresh.await(); listOf(2) }
                else -> listOf(3)
            }
        }
        list.reload(); runCurrent()
        list.loadMore(); runCurrent()
        list.reload(); runCurrent()
        old.complete(Unit); runCurrent()
        assertTrue(list.loading)
        assertFalse(list.endReached)
        assertEquals(listOf(1), list.items)
        fresh.complete(Unit); runCurrent()
        list.loadMore(); runCurrent()
        assertEquals(listOf(2, 3), list.items)
        assertEquals(listOf(1, 2, 1, 2), pages)
    }

    @Test fun cancelledLoaderDoesNotCommitAnEmptyPage() = runTest {
        var first = true
        val list = PagedList(this, 1) { page, _ ->
            if (first) { first = false; throw kotlinx.coroutines.CancellationException() }
            listOf(page)
        }
        list.reload(); runCurrent()
        assertFalse(list.loaded || list.loading || list.endReached)
        list.loadMore(); runCurrent()
        assertEquals(listOf(1), list.items)
    }
}
