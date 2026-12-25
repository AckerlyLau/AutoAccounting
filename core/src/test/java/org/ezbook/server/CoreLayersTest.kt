package org.ezbook.server

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 以核心顶层包为粒度检测循环依赖。Room 的实体、DAO 与迁移属于同一层。 */
class CoreLayersTest {
    @Test fun corePackagesFormAnAcyclicGraph() {
        val root = File("src/main/java/org/ezbook/server")
        val edges = mutableMapOf<String, MutableSet<String>>()
        val dependency = Regex("""^import org\.ezbook\.server\.(\w+)\.""")
        root.walkTopDown().filter { it.extension == "kt" }.forEach { file ->
            val layer = file.relativeTo(root).firstSegment()
            val dependencies = edges.getOrPut(layer) { mutableSetOf() }
            file.forEachLine { line ->
                val target = dependency.find(line)?.groupValues?.get(1)
                if (target != null && target != layer) dependencies.add(target)
            }
        }
        assertTrue(edges.keys.containsAll(setOf("runtime", "analysis", "ledger", "db")))
        val visited = mutableSetOf<String>()
        fun visit(layer: String, ancestors: List<String>) {
            check(layer !in ancestors) { (ancestors + layer).joinToString(" -> ") }
            if (visited.add(layer)) edges[layer]?.forEach { visit(it, ancestors + layer) }
        }
        edges.keys.forEach { visit(it, emptyList()) }
    }

    private fun File.firstSegment() = invariantSeparatorsPath.substringBefore('/')
}
