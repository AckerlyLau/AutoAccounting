package net.ankio.auto.ui.screen.common

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** 旧版白色字形不能直接用于浅色背景，分类现已改用独立的彩绘渲染路径。 */
class CategoryIconContrastTest {
    @Test fun defaultCategoryIconOnlyViaTintedHelper() {
        val offenders = File("src/main/java").walkTopDown().filter { it.extension == "kt" }
            .filter { f -> f.readLines().any { "R.drawable.default_cate" in it && "fallbackTint" !in it } }
            .map { it.name }.toList()
        assertEquals(emptyList<String>(), offenders)
    }

    /** 通用 UrlIcon 若传入 fallbackTint，须在远程图加载完成之前一直用于单色占位图。 */
    @Test fun fallbackTintAppliesUntilRemoteImageLoads() {
        val src = File("src/main/java/net/ankio/auto/ui/screen/common/RemoteIcons.kt").readText()
        assertEquals(true, "fallbackTint.takeIf { !loaded }" in src && "onSuccess = { loaded = true }" in src)
    }
}
