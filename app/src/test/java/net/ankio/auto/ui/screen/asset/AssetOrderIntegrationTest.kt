package net.ankio.auto.ui.screen.asset

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.page.RuleManagePage
import net.ankio.auto.ui.screen.assetmap.AssetMapViewModel
import net.ankio.auto.ui.screen.rule.CategoryRulesViewModel
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.db.model.AssetsMapModel
import org.ezbook.server.db.model.CategoryRuleModel
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class AssetOrderIntegrationTest : AppServerTestBase() {
    private suspend fun await(predicate: suspend () -> Boolean) = withTimeout(5000) {
        while (!predicate()) delay(10)
    }

    @Test fun tiedRowsSwapInRoomAndStaySwappedAfterStaleEdits() = drive {
        val assets = db.assetsDao()
        val maps = db.assetsMapDao()
        val rules = db.categoryRuleDao()
        for (i in 1L..3L) {
            assets.insert(asset(i, "asset$i"))
            maps.insert(AssetsMapModel().apply { id = i; name = "source$i"; sort = 0 })
            rules.insertExact(CategoryRuleModel().apply { id = i; sort = 0 })
        }
        assets.insert(asset(4, "credit", AssetsType.CREDIT))
        val oldAsset = assets.getById(3L)!!
        val oldMap = maps.list().first()
        val oldRule = rules.loadAll().first()
        val before = listOf(3L, 2L, 1L)
        val after = listOf(2L, 3L, 1L)
        withContext(Dispatchers.Main) {
            val a = AssetViewModel().apply { reload() }
            val m = AssetMapViewModel()
            val r = CategoryRulesViewModel(RuleManagePage.Repo).apply { reload() }
            await { a.items.size == 4 && m.list.items.size == 3 && r.list.items.size == 3 }
            assertEquals(before + 4L, a.items.map { it.id })
            assertEquals(before, m.list.items.map { it.id })
            assertEquals(before, r.list.items.map { it.id })
            a.move(2, 1)
            a.move(0, 1)
            m.move(0, 1)
            r.move(0, 1)
            await {
                assets.load(AssetsType.NORMAL.name).map { it.id } == after &&
                    maps.list().map { it.id } == after && rules.loadAll().map { it.id } == after
            }
            a.reload()
            m.list.reload()
            r.reload()
            await {
                a.items.map { it.id } == after + 4L && m.list.items.map { it.id } == after &&
                    r.list.items.map { it.id } == after
            }
        }
        AssetRepository.Default.save(oldAsset.apply { name = "after" })
        net.ankio.auto.ui.screen.assetmap.AssetMapRepository.Default.put(oldMap.apply { mapName = "after" })
        RuleManagePage.Repo.putCategoryRule(oldRule.apply { enabled = false })
        assertEquals(0, assets.getById(4L)!!.sort)
        assertEquals(after, assets.load(AssetsType.NORMAL.name).map { it.id })
        assertEquals(after, maps.list().map { it.id })
        assertEquals(after, rules.loadAll().map { it.id })
    }
}
