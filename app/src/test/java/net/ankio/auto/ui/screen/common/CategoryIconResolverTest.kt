package net.ankio.auto.ui.screen.common

import android.content.res.Configuration
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import coil3.imageLoader
import coil3.request.ErrorResult
import coil3.request.SuccessResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import net.ankio.auto.R
import net.ankio.auto.http.api.BookNameAPI
import net.ankio.auto.http.api.CategoryAPI
import net.ankio.auto.http.api.CategoryMapAPI
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.testing.field
import net.ankio.auto.ui.page.LocalCategoryEditRepository
import net.ankio.auto.ui.screen.categoryedit.CategoryEditArgs
import net.ankio.auto.ui.screen.categoryedit.CategoryEditEvent
import net.ankio.auto.ui.screen.categoryedit.CategoryEditScreen
import net.ankio.auto.ui.screen.categoryedit.CategoryEditTags
import net.ankio.auto.ui.screen.categoryedit.CategoryEditViewModel
import net.ankio.auto.ui.screen.categoryedit.filterIcons
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.db.model.CategoryMapModel
import org.ezbook.server.db.model.CategoryModel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

private fun mapping(source: String, target: String) = CategoryMapModel().apply {
    name = source
    mapName = target
}

class CategoryIconResolverTest {
    @Test fun everySuppliedWebpHasOneStableReversibleKey() {
        val files = File("src/main/res/drawable-nodpi").listFiles()!!
            .filter { it.extension == "webp" && it.name.startsWith("cate_icon_") }
        val icons = CategoryIconResolver.icons
        assertEquals(49, files.size)
        assertEquals(files.size, icons.size)
        assertEquals(files.map { "builtin:${it.nameWithoutExtension}" }.toSet(), icons.map { it.value }.toSet())
        assertEquals(49, icons.map { it.drawable }.distinct().size)
        icons.forEach { assertSame(it, CategoryIconResolver.builtin(it.value)) }
        assertNull(CategoryIconResolver.builtin("builtin:cate_icon_missing"))
        assertNull(CategoryIconResolver.builtin("https://example.invalid/cate_icon_meal.webp"))
    }

    @Test fun pathOrderKeywordsAndCase() {
        val cases = mapOf(
            "餐饮 - 早餐" to R.drawable.cate_icon_meal,
            "餐饮-未知" to R.drawable.cate_icon_dining,
            "购物 - 宠物" to R.drawable.cate_icon_pet,
            "手机费" to R.drawable.cate_icon_telecom,
            "周末瑞幸咖啡" to R.drawable.cate_icon_coffee,
            "星巴克咖啡" to R.drawable.cate_icon_coffee,
            "小区奶茶" to R.drawable.cate_icon_coffee,
            "Shopping - Milk Tea" to R.drawable.cate_icon_coffee,
            "补货猫粮" to R.drawable.cate_icon_pet,
            "进口狗粮" to R.drawable.cate_icon_pet,
            "通勤滴滴" to R.drawable.cate_icon_taxi,
            "高德打车" to R.drawable.cate_icon_taxi,
            "下班网约车" to R.drawable.cate_icon_taxi,
            "社区盒马" to R.drawable.cate_icon_grocery,
            "叮咚买菜" to R.drawable.cate_icon_grocery,
            "视频会员" to R.drawable.cate_icon_subscription,
            "每年VIP" to R.drawable.cate_icon_subscription,
            "iCloud+" to R.drawable.cate_icon_subscription,
            "unknown category" to R.drawable.cate_icon_other,
        )
        for ((name, expected) in cases) assertEquals(name, expected, CategoryIconResolver.resolveByName(name))
    }

    @Test fun reverseMappingPrecedesNameAndConflictsUseStableSpecificIcons() {
        fun resolve(target: String, vararg sources: String) =
            CategoryIconResolver.resolveWithMappings(target, sources.toList())
        assertEquals(R.drawable.cate_icon_pet, resolve("日用", " 宠物 "))
        assertEquals(R.drawable.cate_icon_dining, resolve("干饭", "餐饮"))
        assertEquals(R.drawable.cate_icon_meal, resolve("正餐", "早餐", "午餐"))
        assertEquals(R.drawable.cate_icon_meal, resolve("餐饮", "早餐", "午餐"))
        assertEquals(R.drawable.cate_icon_dining, resolve("餐饮", "早餐", "外卖"))
        assertEquals(R.drawable.cate_icon_meal, resolve("杂项", "早餐", "外卖"))
        assertEquals(R.drawable.cate_icon_takeout, resolve("杂项", "无匹配", "外卖", "早餐"))
        assertEquals(R.drawable.cate_icon_pet, resolve("日用", "其他", "", "日用", "猫粮"))
        assertEquals(R.drawable.cate_icon_daily, resolve("日用", "其他", "未知项目"))
        assertEquals(R.drawable.cate_icon_other, resolve("  ", "宠物"))
        assertEquals(R.drawable.cate_icon_refund,
            CategoryIconResolver.resolveWithMappings("杂项", listOf("其它", "无匹配"), BillType.IncomeRefund))
        assertEquals(R.drawable.cate_icon_pet,
            CategoryIconResolver.resolveWithMappings("日用", listOf("无匹配", "宠物"), BillType.Transfer))
    }

    @Test fun pathsAreScopedAndOnlyExactNamesMatch() {
        val index = CategoryIconMappings.from(listOf(
            mapping("  早餐 ", "  公司 - 日用  "), mapping("零食", "家庭 - 日用"),
            mapping("宠物", "日用"), mapping("外卖", "公司 - 其他"), mapping("", "日用"),
            mapping("日用 ", " 日用"), mapping("打车", "   "),
        ))
        assertEquals(listOf("早餐"), index.sources(" 公司 - 日用 "))
        assertEquals(listOf("零食"), index.sources("家庭 - 日用"))
        assertEquals(listOf("宠物"), index.sources("日用"))
        assertEquals(listOf("宠物"), index.sources("旅行 - 日用"))
        assertEquals(listOf("外卖"), index.sources("其他"))
        assertTrue(index.sources("家庭 - 其他").isEmpty())
        assertTrue(index.sources("日用品").isEmpty())
        assertTrue(index.sources("").isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun sharedSnapshotsCoalesceCollectorsAndStopAfterLeavingTheScreen() = runTest {
        var calls = 0
        val changes = MutableStateFlow("宠物")
        val feed = sharedIconMappings(backgroundScope, changes.map { source ->
            calls++
            listOf(mapping(source, "日用"))
        })
        val rows = List(64) { backgroundScope.launch { feed.collect() } }
        runCurrent()
        assertEquals(1, calls)
        assertEquals(listOf("宠物"), feed.value.sources("日用"))
        advanceTimeBy(3_600_000)
        assertEquals(1, calls)
        changes.value = "早餐"
        runCurrent()
        assertEquals(2, calls)
        assertEquals(listOf("早餐"), feed.value.sources("日用"))
        rows.forEach { it.cancel() }
        advanceTimeBy(5000)
        changes.value = "外卖"
        runCurrent()
        assertEquals(2, calls)
        assertTrue(feed.value.sources("日用").isEmpty())
        backgroundScope.launch { feed.collect() }
        runCurrent()
        assertEquals(3, calls)
        assertEquals(listOf("外卖"), feed.value.sources("日用"))
    }

    @Test fun typeFallbackOnlyForUnrecognizedNames() {
        for (type in BillType.entries) {
            val expected = when (type) {
                BillType.Income, BillType.Expend -> R.drawable.cate_icon_other
                BillType.Transfer -> R.drawable.cate_icon_transfer
                BillType.IncomeRefund -> R.drawable.cate_icon_refund
                BillType.IncomeReimbursement, BillType.ExpendReimbursement -> R.drawable.cate_icon_reimburse
                else -> R.drawable.cate_icon_debt
            }
            assertEquals(type.name, expected, CategoryIconResolver.resolveByName("", type))
            assertEquals(type.name, expected, CategoryIconResolver.resolveByName("未命名", type))
            assertEquals(R.drawable.cate_icon_salary, CategoryIconResolver.resolveByName("工资", type))
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class CategoryIconIntegrationTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()

    @Test fun bothLanguageLabelsAndCompiledResourcesMatchTheGrid() {
        for (locale in listOf(Locale.ENGLISH, Locale.SIMPLIFIED_CHINESE)) {
            val context = app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocale(locale) })
            for (entry in CategoryIconResolver.icons) {
                assertEquals("cate_icon_${entry.key}", context.resources.getResourceEntryName(entry.drawable))
                val label = context.getString(entry.label)
                assertTrue(label.isNotBlank())
                assertEquals(label, entry.drawable, CategoryIconResolver.resolveByName(label))
            }
        }
        val list = drive { LocalCategoryEditRepository(app).icons() }
        assertEquals(CategoryIconResolver.icons.map { it.value }, list.take(49).map { it.icon })
        assertTrue(list.size > 49)
        for ((query, key) in mapOf("StarBucks" to "coffee", " 奶茶 " to "coffee", "猫粮" to "pet",
                "高德打车" to "taxi", "VIP" to "subscription", "Side jobs" to "sidejob")) {
            assertEquals(query, "builtin:cate_icon_$key", filterIcons(list, query).first().icon)
        }
    }

    @Test fun bookDirectionAndParentScopeAreReadOnly() = drive {
        assertNull(findCategoryIcon("支出", "", "Expend", "不存在"))
        assertTrue(BookNameAPI.list(ensureDefault = false).isEmpty())
        for (book in listOf("1", "2")) {
            BookNameAPI.add(BookNameModel().apply { remoteId = book; name = "账本$book" })
        }
        suspend fun category(book: String, direction: BillType, label: String, key: String, parent: String = "-1") {
            db.categoryDao().insert(CategoryModel().apply {
                name = label; remoteBookId = book; type = direction; remoteParentId = parent
                remoteId = label; icon = "builtin:cate_icon_$key"
            })
        }
        category("1", BillType.Expend, "同名", "meal")
        category("1", BillType.Income, "同名", "salary")
        category("2", BillType.Expend, "同名", "daily")
        category("1", BillType.Expend, "甲", "dining")
        category("1", BillType.Expend, "乙", "shopping")
        category("1", BillType.Expend, "同名", "coffee", "甲")
        category("1", BillType.Expend, "同名", "pet", "乙")
        assertEquals("builtin:cate_icon_meal", findCategoryIcon("同名", "", "Expend", "账本1"))
        assertEquals("builtin:cate_icon_salary", findCategoryIcon("同名", "", "Income", "账本1"))
        assertEquals("builtin:cate_icon_daily", findCategoryIcon("同名", "2", "Expend", "账本1"))
        assertEquals("builtin:cate_icon_coffee", findCategoryIcon("甲 - 同名", "1", "Expend", ""))
        assertEquals("builtin:cate_icon_pet", findCategoryIcon("乙 - 同名", "", "Expend", "账本1"))
        assertNull(findCategoryIcon("甲 - 同名", "2", "Expend", ""))
        assertNull(findCategoryIcon("同名", "", "Expend", "不存在"))
    }

    @Test fun editorSearchPickSaveAndReopenPreservesIdentity() {
        val repo = LocalCategoryEditRepository(app)
        val oldName = app.getString(R.string.cate_label_office)
        val id = drive {
            CategoryAPI.save(CategoryModel().apply {
                name = oldName; icon = "builtin:cate_icon_office"
                remoteBookId = "second"; remoteParentId = "parent"; type = BillType.Income
            })
        }
        val events = CopyOnWriteArrayList<CategoryEditEvent>()
        val args = CategoryEditArgs(categoryId = id)
        val vm = CategoryEditViewModel(args, repo) { events += it }
        compose.setContent { TestTheme { CategoryEditScreen(vm) {} } }
        compose.waitUntil(6000) { ShadowLooper.idleMainLooper(); vm.loaded }
        compose.field(CategoryEditTags.SEARCH).performTextReplacement("STARBUCKS")
        compose.onNodeWithTag(CategoryEditTags.icon(0)).performClick().assertIsSelected()
        assertEquals(oldName, vm.name)
        assertEquals("builtin:cate_icon_coffee", vm.selected?.icon)
        compose.onNodeWithTag(CategoryEditTags.SAVE).assertIsEnabled().performClick()
        compose.waitUntil(6000) { ShadowLooper.idleMainLooper(); CategoryEditEvent.Close in events }
        assertTrue(events.contains(CategoryEditEvent.Toast(R.string.save_category_success, false)))
        val row = drive { CategoryAPI.getById(id)!! }
        assertEquals("builtin:cate_icon_coffee", row.icon)
        assertEquals(oldName, row.name)
        assertEquals("second", row.remoteBookId)
        assertEquals("parent", row.remoteParentId)
        assertEquals(BillType.Income, row.type)
        val reopened = CategoryEditViewModel(args, repo)
        compose.waitUntil(6000) { ShadowLooper.idleMainLooper(); reopened.loaded }
        assertEquals(row.icon, reopened.selected?.icon)
        assertEquals(oldName, reopened.name)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun builtinAndFallbackKeepOriginalColorsAndValidRemoteTakesOver() {
        val icon = mutableStateOf<String?>(null)
        compose.setContent {
            CategoryUrlIcon(icon.value, Modifier.size(64.dp).testTag("sample"),
                name = "奶茶", tint = Color.Magenta)
        }
        fun pixels(): List<Int> {
            val image = compose.onNodeWithTag("sample").captureToImage().toPixelMap()
            return List(image.width * image.height) {
                image[it % image.width, it / image.width].toArgb() and 0x00ffffff
            }
        }
        val coffee = pixels()
        assertTrue(coffee.distinct().size > 32)
        compose.runOnIdle { icon.value = "builtin:cate_icon_pet" }
        assertNotEquals(coffee.hashCode(), pixels().hashCode())
        compose.runOnIdle { icon.value = "builtin:cate_icon_coffee" }
        assertEquals(coffee.hashCode(), pixels().hashCode())
        license.enqueue(MockResponse().setResponseCode(404))
        compose.runOnIdle { icon.value = license.url("/missing.png").toString() }
        compose.waitForIdle()
        compose.waitUntil(6000) { ShadowLooper.idleMainLooper(); license.requestCount == 1 }
        assertEquals(coffee.hashCode(), pixels().hashCode())

        val webp = app.resources.openRawResource(R.drawable.cate_icon_pet).use { it.readBytes() }
        license.enqueue(MockResponse().setHeader("Content-Type", "image/webp").setBody(Buffer().write(webp)))
        compose.runOnIdle { icon.value = license.url("/pet.webp").toString() }
        compose.waitForIdle()
        compose.waitUntil(6000) {
            ShadowLooper.idleMainLooper()
            val rendered = pixels()
            rendered.distinct().size > 32 && rendered != coffee
        }
        assertEquals(2, license.requestCount)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun visibleIconsFollowMapWritesAndKeepExplicitImagesFirst() {
        val id = drive { CategoryMapAPI.put(mapping("宠物", "日用")) }
        assertTrue(id > 0)
        val explicit = mutableStateOf("builtin:cate_icon_coffee")
        val target = mutableStateOf("日用")
        compose.setContent {
            Row {
                CategoryIconByName(target.value, Modifier.size(48.dp).testTag("lookup"))
                CategoryUrlIcon(explicit.value, Modifier.size(48.dp).testTag("icon"), name = target.value)
                CategoryUrlIcon("builtin:cate_icon_pet", Modifier.size(48.dp).testTag("pet"))
            }
        }
        fun pixels(tag: String): Int {
            val image = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
            var hash = 0
            for (x in 0 until image.width) for (y in 0 until image.height) {
                hash = 31 * hash + image[x, y].toArgb()
            }
            return hash
        }
        fun awaitMap(key: String, vararg expected: String) {
            compose.waitUntil(6000) {
                ShadowLooper.idleMainLooper()
                categoryIconMappings.value.sources(key) == expected.toList()
            }
            compose.waitForIdle()
        }
        awaitMap("日用", "宠物")
        val pet = pixels("pet")
        assertEquals(pet, pixels("lookup"))
        assertNotEquals(pet, pixels("icon"))

        license.enqueue(MockResponse().setResponseCode(404))
        compose.runOnIdle { explicit.value = license.url("/missing.webp").toString() }
        compose.waitUntil(6000) { ShadowLooper.idleMainLooper(); license.requestCount == 1 }
        assertEquals(pet, pixels("icon"))
        val webp = app.resources.openRawResource(R.drawable.cate_icon_coffee).use { it.readBytes() }
        license.enqueue(MockResponse().setHeader("Content-Type", "image/webp").setBody(Buffer().write(webp)))
        compose.runOnIdle { explicit.value = license.url("/coffee.webp").toString() }
        compose.waitUntil(6000) {
            ShadowLooper.idleMainLooper()
            license.requestCount == 2 && pixels("icon") != pet
        }
        assertEquals(pet, pixels("lookup"))

        assertEquals(id, drive { CategoryMapAPI.put(mapping("宠物", "干饭")) })
        awaitMap("干饭", "宠物")
        assertNotEquals(pet, pixels("lookup"))
        compose.runOnIdle { target.value = "干饭" }
        assertEquals(pet, pixels("lookup"))
        drive { CategoryMapAPI.remove(id) }
        awaitMap("干饭")
        assertNotEquals(pet, pixels("lookup"))
    }

    @Test fun replacementDatabaseSuppliesOneOrderedReadForAllVisibleRows() {
        val reads = AtomicInteger()
        val restored = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .setQueryCallback(RoomDatabase.QueryCallback { sql, _ ->
                if (sql.startsWith("SELECT") && sql.contains("FROM CategoryMapModel") && !sql.contains("LIMIT")) {
                    reads.incrementAndGet()
                }
            }, Executor { it.run() }).build()
        try {
            drive {
                CategoryMapAPI.put(mapping("宠物", "杂项"))
                restored.categoryMapDao().insert(mapping("外卖", "杂项"))
                restored.categoryMapDao().insert(mapping("早餐", "杂项"))
            }
            val visible = mutableStateOf(true)
            compose.setContent {
                if (visible.value) Column {
                    repeat(20) { CategoryUrlIcon(null, Modifier.size(18.dp), name = "杂项") }
                }
            }
            fun awaitSources(vararg names: String) = compose.waitUntil(6000) {
                ShadowLooper.idleMainLooper()
                categoryIconMappings.value.sources("杂项") == names.toList()
            }
            awaitSources("宠物")
            compose.runOnIdle { visible.value = false }
            awaitSources()
            Db.useForTest(restored)
            compose.runOnIdle { visible.value = true }
            awaitSources("早餐", "外卖")
            assertEquals(1, reads.get())
            assertEquals(R.drawable.cate_icon_meal, CategoryIconResolver.resolveWithMappings(
                "杂项", categoryIconMappings.value.sources("杂项")))

            // AI 批量操作可直接在 Room 事务里改表，不能只观察 CategoryMapAPI.put/remove。
            drive {
                restored.withTransaction {
                    restored.categoryMapDao().clear()
                    restored.categoryMapDao().insert(mapping("牛奶", "杂项"))
                    restored.categoryMapDao().insert(mapping("聚餐", "杂项"))
                }
            }
            awaitSources("聚餐", "牛奶")
            assertEquals(2, reads.get())
            compose.runOnIdle { visible.value = false }
            awaitSources()
        } finally {
            Db.useForTest(db)
            restored.close()
        }
    }

    @Test fun subscribingWithClosedDatabaseReturnsEmptyAndCanReopenOnAnotherInstance() {
        val changes = CategoryMapAPI.observeAll()
        val closed = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        drive { closed.categoryMapDao().insert(mapping("早餐", "日用")) }
        closed.close()
        Db.useForTest(closed)
        try {
            assertTrue(drive { withTimeout(3000) { changes.first() } }.isEmpty())
        } finally {
            Db.useForTest(db)
        }
        drive { CategoryMapAPI.put(mapping("宠物", "日用")) }
        assertEquals("宠物", drive { withTimeout(3000) { changes.first() } }.single().name)
    }

    @Test fun coilUsesLoopbackWebpAndRejectsFailedOrOversizedResponses() {
        val webp = app.resources.openRawResource(R.drawable.cate_icon_pet).use { it.readBytes() }
        license.enqueue(MockResponse().setHeader("Content-Type", "image/webp").setBody(Buffer().write(webp)))
        license.enqueue(MockResponse().setResponseCode(404))
        license.enqueue(MockResponse().setBody(Buffer().write(ByteArray(2 * 1024 * 1024 + 1))))
        fun load(path: String) = drive { app.imageLoader.execute(categoryImageRequest(app, license.url(path))) }
        assertTrue(load("/valid") is SuccessResult)
        assertTrue(load("/missing") is ErrorResult)
        assertTrue(load("/oversized") is ErrorResult)
        assertEquals(3, license.requestCount)
    }
}
