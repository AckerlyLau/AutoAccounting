package net.ankio.auto.ui.screen.common

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import net.ankio.auto.http.api.CategoryMapAPI
import org.ezbook.server.db.model.CategoryMapModel

/** 完整路径优先。已知父类时只允许退到裸子名，不能取另一父类下同名的映射。 */
internal data class CategoryIconMappings(
    private val exact: Map<String, List<String>>,
    private val children: Map<String, List<String>>,
) {
    fun sources(name: String): List<String> {
        val (parent, child) = CategoryIconResolver.path(name.trim())
        return if (child.isEmpty()) exact[parent] ?: children[parent].orEmpty()
        else exact["$parent - $child"] ?: exact[child].orEmpty()
    }

    companion object {
        fun from(rows: List<CategoryMapModel>): CategoryIconMappings {
            val exact = mutableMapOf<String, MutableList<String>>()
            val children = mutableMapOf<String, MutableList<String>>()
            // CategoryMapAPI.list(1, 0) 按 id 降序，保留同一目标的来源次序。
            for (row in rows) {
                val name = row.name.trim()
                val target = row.mapName.trim()
                if (name.isEmpty() || target.isEmpty() || name == target) continue
                val (parent, child) = CategoryIconResolver.path(target)
                val path = if (child.isEmpty()) target else "$parent - $child"
                exact.getOrPut(path) { mutableListOf() }.add(name)
                if (child.isNotEmpty()) children.getOrPut(child) { mutableListOf() }.add(name)
            }
            return CategoryIconMappings(exact, children)
        }
    }
}

/** 所有在屏图标共用一个 Room 观察流。短暂保留订阅，避免滚动换行反复加载。 */
internal fun sharedIconMappings(
    scope: CoroutineScope,
    rows: Flow<List<CategoryMapModel>>,
): StateFlow<CategoryIconMappings> = rows.map { CategoryIconMappings.from(it) }.stateIn(
    scope,
    SharingStarted.WhileSubscribed(stopTimeoutMillis = 500, replayExpirationMillis = 0),
    CategoryIconMappings.from(emptyList()),
)

internal val categoryIconMappings = sharedIconMappings(
    CoroutineScope(Dispatchers.IO),
    CategoryMapAPI.observeAll(),
)
