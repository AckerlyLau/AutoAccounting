package net.ankio.auto.ui.page.settings

import kotlinx.coroutines.test.runTest
import org.ezbook.server.db.model.McpWriteAuditModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AuditPaginationTest {
    @Test fun overlappedSecondPageAdvancesAndRefreshKeepsDepth() = runTest {
        var top = 101
        val requests = mutableListOf<Int>()
        suspend fun load(page: AuditPage?, refresh: Boolean = false) = loadAuditPage(page, refresh, { number ->
            requests += number
            (top downTo 1).drop((number - 1) * 50).take(50).map { McpWriteAuditModel(id = it.toLong()) }
        }, { emptyList() })
        val one = load(null)
        top++
        val two = load(one)
        assertEquals(99, two.rows.size)
        val three = load(two)
        assertFalse(three.hasMore)
        assertEquals((101L downTo 1L).toList(), three.rows.map { it.id })
        assertEquals(102, load(three, refresh = true).rows.size)
        assertEquals(listOf(1, 2, 3, 1, 2, 3), requests)
    }
}
