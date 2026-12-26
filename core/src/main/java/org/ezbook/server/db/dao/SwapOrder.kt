package org.ezbook.server.db.dao

data class SortRow(val id: Long, val sort: Int)

/**
 * 保留各显示位置的原 sort。仅在同值的 id 降序会破坏新顺序时挪动相邻位置，
 * 向两侧试排，优先使用变动较少的一侧，避免触及 Int 上界或引入负数。
 */
internal suspend fun List<SortRow>.swapRows(
    firstId: Long, secondId: Long, update: suspend (Long, Int) -> Int,
): Boolean {
    val first = indexOfFirst { it.id == firstId }
    val second = indexOfFirst { it.id == secondId }
    if (first < 0 || second < 0 || first == second) return false
    val rows = toMutableList()
    java.util.Collections.swap(rows, first, second)
    fun step(i: Int) = if (rows[i - 1].id > rows[i].id) 0L else 1L
    val right = LongArray(size) { this[it].sort.toLong() }
    val left = right.copyOf()
    for (i in 1 until size) right[i] = maxOf(right[i], right[i - 1] + step(i))
    for (i in lastIndex downTo 1) left[i - 1] = minOf(left[i - 1], left[i] - step(i))
    fun changes(order: LongArray) = indices.count { order[it] != rows[it].sort.toLong() }
    val order = when {
        left.first() >= 0 && changes(left) < changes(right) -> left
        right.last() <= Int.MAX_VALUE -> right
        else -> {
            right[lastIndex] = Int.MAX_VALUE.toLong()
            for (i in lastIndex downTo 1) right[i - 1] = minOf(right[i - 1], right[i] - step(i))
            right
        }
    }
    for ((index, row) in rows.withIndex()) {
        val sort = Math.toIntExact(order[index])
        if (sort != row.sort) check(update(row.id, sort) == 1)
    }
    return true
}
