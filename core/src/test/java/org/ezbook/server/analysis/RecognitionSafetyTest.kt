package org.ezbook.server.analysis

import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import net.ankio.auto.http.api.AssetsMapAPI
import net.ankio.auto.http.api.CategoryRuleAPI
import net.ankio.auto.http.api.SettingAPI
import net.ankio.auto.http.api.TagAPI
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.ezbook.server.ai.tools.parseAiBill
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.*
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class RecognitionSafetyTest : CoreTestBase() {
    @Test fun dailyTablesAreSingleFlightPerBaseAndUseBothLegsOfCrossRates() = runBlocking<Unit> {
        var day = "a"
        val loads = ConcurrentHashMap<String, Int>()
        val tables = CurrencyTables({ day }) { base ->
            loads.merge(base, 1, Int::plus)
            yield()
            when (base) {
                "CNY" -> mapOf("USD" to CurrencyModel("USD", base, 7.0),
                    "EUR" to CurrencyModel("EUR", base, 8.0), "CNY" to CurrencyModel())
                else -> mapOf(base to CurrencyModel(base, base))
            }
        }
        List(100) { i -> async(Dispatchers.Default) {
            val base = if (i % 2 == 0) "USD" else "EUR"
            val model = tables.getModel("eur", base.lowercase())
            assertEquals(base, model.baseCurrency)
            assertEquals(if (base == "USD") 8.0 / 7 else 1.0, model.rate, 0.0)
            tables.getModels(base)
        } }.awaitAll()
        assertEquals(mapOf("CNY" to 1, "EUR" to 1, "USD" to 1), loads)
        assertEquals(0.0, tables.getModel("USD", "JPY").rate, 0.0)
        assertEquals(0.0, tables.getModel("JPY", "USD").rate, 0.0)
        day = "b"
        assertEquals(1.0 / 7, tables.getModel("CNY", "USD").rate, 0.0)
        assertEquals(2, loads["CNY"])
    }

    @Test fun modelOutputRejectsNullAmountsAndDoesNotInjectNullsOrCurrencyParity() = runBlocking<Unit> {
        SettingAPI.setBatch(mapOf(Setting.SETTING_CURRENCY_MANAGER to "true", Setting.SETTING_BASE_CURRENCY to "USD"))
        for (json in listOf("[]", "{}", """{"money":null}""", """{"money":"NaN"}""", """{"money":{}}""")) {
            assertNull(parseAiBill(json, 123))
        }
        val result = parseAiBill("""回答 {"money":"6.5","timeText":null,"time":null,"type":"Alien",
            "currency":"eur","shopName":null,"accountNameFrom":{},"accountNameTo":[],"remark":null,"tags":null}""", 123) {
                code, base -> CurrencyModel(code, base, 1.125)
        }!!
        assertEquals(BillType.Expend, result.type)
        assertEquals(123L, result.time)
        assertEquals(6.5, result.money, 0.0)
        assertEquals(CurrencyModel("EUR", "USD", 1.125), result.currencyModel())
        assertEquals("", result.shopName + result.accountNameFrom + result.accountNameTo + result.remark + result.tags)
    }

    @Test fun transferDoesNotConsumeLocksSpecialTypesOrSameChannelPayments() = runBlocking<Unit> {
        SettingAPI.setBatch(mapOf(Setting.SETTING_ASSET_MANAGER to "true", Setting.AUTO_TRANSFER_RECOGNITION to "true"))
        val dao = db.billInfoDao()
        val transfer = BillInfoModel(type = BillType.Transfer, time = 10_000L, money = 77.0,
            channel = "A", shopName = "转账", accountNameFrom = "银行（1234）", accountNameTo = "现金")
        for (type in BillType.entries - listOf(BillType.Transfer, BillType.Income, BillType.Expend)) {
            dao.insert(transfer.copy(type = type, channel = "B"))
        }
        for (state in listOf(BillState.Synced, BillState.Edited)) {
            for (type in listOf(BillType.Income, BillType.Expend, BillType.Transfer)) {
                dao.insert(transfer.copy(type = type, state = state, channel = "C"))
            }
        }
        dao.insert(transfer.copy())
        dao.insert(transfer.copy(channel = "B", accountNameFrom = "银行（5678）"))
        assertNull(TransferRecognizer.recognize(transfer))
        assertFalse(DuplicateDetector.compatibleAccount("工商银行（1234）", "工商银行（5678）"))
        assertTrue(DuplicateDetector.compatibleAccount("工商银行（1234）", "工行(1234)"))
        val id = dao.insert(transfer.copy(channel = "B"))
        transfer.id = dao.insert(transfer)
        val match = TransferRecognizer.recognize(transfer)!!
        assertEquals(id, match.id)
        TransferRecognizer.process(transfer, match)
        val saved = dao.queryId(id)!!
        assertTrue(saved.channel.contains("A") && saved.channel.contains("B"))
        assertFalse(saved.copy(ruleName = "由多个账单合并生成").generateByAi())
        assertTrue(saved.copy(ruleName = "模型 生成").generateByAi())
    }

    @Test fun strictShopKeysAndExplicitRuleIdsSurviveReorder() = runBlocking<Unit> {
        fun rule(item: String) = CategoryRuleModel().apply {
            creator = "system"
            element = """[{"type":"shopName","content":"便利店"},{"type":"shopItem","content":"$item"},{}]"""
        }
        val first = CategoryRuleAPI.put(rule(""))
        val second = CategoryRuleAPI.put(rule("茶"))
        assertNotEquals(first, second)
        assertEquals(first, CategoryRuleAPI.put(rule("")))
        val id = CategoryRuleAPI.put(rule("茶").apply { this.id = first; sort = 17 })
        assertEquals(first, id)
        val rows = db.categoryRuleDao().loadAll()
        assertEquals(2, rows.size)
        assertEquals(17, rows.single { it.id == first }.sort)
        assertNotEquals(17, rows.single { it.id == second }.sort)
    }

    @Test fun batchTagInsertIsAdditiveAndSerializesDuplicateNames() = runBlocking<Unit> {
        fun tag(value: String, g: String) = TagModel().apply { name = value; group = g }
        TagAPI.batchInsert(listOf(tag("a", "old")))
        val original = TagAPI.all().single().id
        List(5) { async { TagAPI.batchInsert(listOf(tag("a", "b"), tag("b", "new"), tag("b", "dup"))) } }.awaitAll()
        val rows = TagAPI.all()
        assertEquals(2, rows.size)
        assertEquals("old", rows.single { it.id == original }.group)
        assertEquals("new", rows.single { it.name == "b" }.group)
    }

    @Test fun placeholdersNeverReplaceExistingRowsOrLoseSort() = runBlocking<Unit> {
        SettingAPI.setBatch(mapOf(Setting.SETTING_ASSET_MANAGER to "true", Setting.AUTO_ASSET_MAPPING to "true"))
        AssetsMapAPI.put(AssetsMapModel().apply { name = "first"; mapName = "现金"; sort = 4 })
        val id = AssetsMapAPI.put(AssetsMapModel().apply { name = "unknown"; mapName = "" })
        repeat(3) { AssetsMap().setAssetsMap(BillInfoModel(accountNameFrom = "unknown"), false) }
        val row = db.assetsMapDao().query("unknown")!!
        assertEquals(id, row.id)
        assertEquals(5, row.sort)
        db.assetsMapDao().ensurePlaceholder("first")
        assertEquals("现金", db.assetsMapDao().query("first")!!.mapName)
    }

    @Test fun aiSeesOnlyUnresolvedAssetSidesAndCannotChangeTheCounterparty() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.start()
            org.ezbook.server.runtime.CoreRuntime.setApiKeyProvider { "test" }
            SettingAPI.setBatch(mapOf(Setting.FEATURE_AI_AVAILABLE to "true", Setting.AI_ASSET_MAPPING to "true",
                Setting.SETTING_ASSET_MANAGER to "true", Setting.API_PROVIDER to "ChatGPT",
                Setting.API_MODEL to "test", Setting.API_URI to server.url("/").toString().trimEnd('/')))
            for (type in listOf(BillType.ExpendLending, BillType.ExpendRepayment, BillType.IncomeLending,
                BillType.IncomeRepayment, BillType.Transfer)) {
                val expense = type == BillType.ExpendLending || type == BillType.ExpendRepayment
                val input = BillInfoModel(type = type, accountNameFrom = if (expense || type == BillType.Transfer) "from777" else "person888",
                    accountNameTo = if (expense) "person888" else "to777")
                val reply = Gson().toJson("""{"asset1":"目标","asset2":"来源"}""")
                server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"role":"assistant","content":$reply}}]}"""))
                AssetsMap().setAssetsMap(input)
                val body = server.takeRequest(3, TimeUnit.SECONDS)!!.body.readUtf8()
                assertFalse(body.contains("person888"))
                assertEquals(if (expense || type == BillType.Transfer) "来源" else "person888", input.accountNameFrom)
                assertEquals(if (expense) "person888" else "目标", input.accountNameTo)
            }
            val logs = org.robolectric.shadows.ShadowLog.getLogs().joinToString { it.msg + it.throwable }
            assertFalse("from777" in logs || "to777" in logs || "person888" in logs)
            assertFalse("asset1" in logs && "asset2" in logs)
        }
    }

    @Test fun inclusiveSummaryCountsBothDaysAndNeverRepeatsFirstMillisecond() = runBlocking<Unit> {
        val date = LocalDate.of(2024, 3, 10)
        fun day(n: Long, zone: ZoneId = ZoneId.systemDefault()) =
            date.plusDays(n).atStartOfDay(zone).toInstant().toEpochMilli()
        val zone = ZoneId.of("America/New_York")
        val dst = SummaryPeriod(day(0, zone), day(2, zone) - 1, zone)
        assertEquals(2L, dst.days)
        assertEquals(day(-2, zone), dst.previousStart)
        val start = day(0)
        val end = day(2) - 1
        for ((time, amount) in listOf(start - 1 to 7.0, start to 3.0, end to 4.0, end + 1 to 13.0)) {
            db.billInfoDao().insert(BillInfoModel(type = BillType.Expend, money = amount, time = time, cateName = "a"))
        }
        val json = JsonParser.parseString(SummaryService.generateSummary(start, end, "two")).asJsonObject
        val stats = Gson().toJsonTree(StatisticsService.buildSummaryForWebView(start, end, "two")).asJsonObject
        for (doc in listOf(json, stats)) {
            assertEquals(2, doc["periodDays"].asInt)
            assertEquals(7.0, doc["basicStats"].asJsonObject["totalExpense"].asDouble, 0.0)
            val last = doc["historicalData"].asJsonObject["lastPeriod"].asJsonObject
            assertEquals(7.0, last["totalExpense"].asDouble, 0.0)
        }
    }

    @Test fun incompatibleLedgerOrCardWinsOverMatchingTimeOrDifferentChannels() = runBlocking<Unit> {
        SettingAPI.set(Setting.AUTO_GROUP, "true")
        val a = BillInfoModel(type = BillType.Expend, money = 10.0, time = 100000, shopName = "书店",
            channel = "微信", accountNameFrom = "卡(1234)", bookName = "日常", currency = CurrencyModel().toJson())
        val b = a.copy(channel = "银行")
        val cases = listOf(
            b.copy(currency = CurrencyModel(code = "USD", rate = 7.0).toJson()),
            b.copy(bookName = "旅行"),
            b.copy(accountNameFrom = "银行卡（5678）"),
            b.copy(accountNameFrom = "银行卡（5678）借记卡"),
            b.copy(accountNameFrom = "银行 尾号 5678 信用卡")
        )
        val parent = db.billInfoDao().insert(a)
        for (different in cases) {
            assertFalse(DuplicateDetector.isDuplicate(a, different))
            assertFalse(DuplicateDetector.isDuplicate(a, different.copy(time = a.time + 1)))
            assertNull(DuplicateDetector.detect(different))
        }
        assertTrue(DuplicateDetector.isDuplicate(a, b.copy(bookName = "默认账本", accountNameFrom = "银行卡（1234）")))
        assertTrue(db.billInfoDao().queryGroup(parent).isEmpty())
    }

    @Test fun transferRequiresDistinctChannelsAndCompatibleAccountSides() = runBlocking<Unit> {
        SettingAPI.set(Setting.AUTO_TRANSFER_RECOGNITION, "true")
        SettingAPI.set(Setting.SETTING_ASSET_MANAGER, "true")
        val transfer = BillInfoModel(type = BillType.Transfer, money = 40.0, time = 100000,
            accountNameFrom = "卡 1234", accountNameTo = "卡 5678", channel = "银行")
        val target = db.billInfoDao().insert(transfer)
        val income = transfer.copy(type = BillType.Income, accountNameFrom = "卡 5678", accountNameTo = "",
            rawAccountNameFrom = "原卡 5678", channel = "钱包")
        assertNull(TransferRecognizer.recognize(income.copy(channel = "银行")))
        assertNull(TransferRecognizer.recognize(income.copy(channel = "")))
        assertNull(TransferRecognizer.recognize(income.copy(accountNameFrom = "卡 9999")))
        assertNull(TransferRecognizer.recognize(income.copy(type = BillType.Expend)))
        assertEquals(target, TransferRecognizer.recognize(income)?.id)
        TransferRecognizer.normalizeAccountPosition(income)
        assertEquals("原卡 5678", income.rawAccountNameTo)
        assertEquals("", income.rawAccountNameFrom)
    }

    @Test fun remapUsesIdCursorAndNeverOverwritesConcurrentSyncOrChangedAccounts() = runBlocking<Unit> {
        SettingAPI.set(Setting.SETTING_ASSET_MANAGER, "true")
        AssetsMapAPI.put(AssetsMapModel().apply { name = "raw"; mapName = "mapped" })
        val dao = db.billInfoDao()
        val local = BillInfoModel(money = 20.0, time = System.currentTimeMillis(), type = BillType.Expend,
            accountNameFrom = "raw", rawAccountNameFrom = "raw", state = BillState.Edited)
        val ids = List(205) { dao.insert(local) }
        val snapshot = dao.queryId(ids.first())!!
        dao.updateStatus(snapshot.id, BillState.Synced)
        suspend fun reapply() = dao.remapIfCurrent(snapshot.id, snapshot.type, snapshot.accountNameFrom, "",
            snapshot.rawAccountNameFrom, "", "mapped", "")
        assertEquals(1, reapply())
        assertEquals(BillState.Synced, dao.queryId(snapshot.id)?.state)
        assertEquals(0, reapply())
        val stop = dao.lastForRemap(0)!!
        assertEquals(ids.takeLast(5), dao.recentForRemap(0, ids[199], stop, 100).map { it.id })
        assertTrue(AssetsMapAPI.reapply())
        assertEquals(205, dao.getBillsByTimeRange(0, Long.MAX_VALUE).count { it.accountNameFrom == "mapped" })
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER no_op BEFORE UPDATE ON BillInfoModel BEGIN SELECT RAISE(ABORT,'unexpected'); END")
        assertTrue(AssetsMapAPI.reapply())
    }

    @Test fun localDedupUsesConfiguredTimeAndConvertedAmountBeforeChannelRules() = runBlocking<Unit> {
        SettingAPI.setBatch(mapOf(
            Setting.AUTO_GROUP to "true", Setting.AUTO_GROUP_TIME_THRESHOLD to "12",
            Setting.SETTING_BASE_CURRENCY to "EUR",
        ))
        val base = BillInfoModel(
            type = BillType.Income, money = 9.0, time = 100000, channel = "银行", accountNameFrom = "卡(1234)",
            appDataId = 19L,
        )
        val bills = db.billInfoDao()
        val parent = bills.insert(base)
        val refund = base.copy(
            type = BillType.IncomeRefund, money = 10.0, time = base.time + 12000, channel = "支付",
            currency = CurrencyModel("USD", "EUR", 0.90).toJson(), accountNameFrom = "银行卡",
            rawAccountNameFrom = "尾号1234", appDataId = 20L,
        )
        for (invalid in listOf(
            refund.copy(time = refund.time + 1), refund.copy(rawAccountNameFrom = "尾号5678"),
            refund.copy(currency = "USD"), refund.copy(money = 11.0), refund.copy(channel = base.channel),
        )) assertNull(DuplicateDetector.detect(invalid))
        refund.id = bills.insert(refund)
        assertEquals(parent, DuplicateDetector.detect(refund)!!.id)
        assertEquals(19L, bills.queryId(parent)!!.appDataId)
        assertEquals(20L, bills.queryGroup(parent).single().appDataId)
    }
}
