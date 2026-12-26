package org.ezbook.server.analysis

import org.ezbook.server.tools.*

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import com.google.gson.Gson
import org.ezbook.server.ai.tools.AssetTool
import org.ezbook.server.ai.tools.CategoryTool
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DataType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.AssetsModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryModel
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.db.model.SettingModel
import org.ezbook.server.engine.JsExecutor
import org.ezbook.server.analysis.AnalysisParams
import org.ezbook.server.testing.CoreTestBase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test

/** 规则 -> AI 兜底 -> 分类 -> 入库 -> 去重 全流程（JS 引擎以假实现替代） */
class BillServicePipelineTest : CoreTestBase() {
    private val ai = MockWebServer()

    /** 含规则标记的代码返回该账单；分类等其他 JS 返回空对象 */
    private class FakeJs(var bill: String) : JsExecutor() {
        override suspend fun run(code: String, data: String): String =
            if (code.contains("/*RULE_MARK*/") && data.contains("已支付")) bill else "{}"
    }

    private val js = FakeJs("")

    private fun set(key: String, v: String) = runBlocking {
        db.settingDao().insert(SettingModel().apply { this.key = key; value = v })
    }

    @Before fun aiOn() {
        // 队列为空时立即返回 404，避免被意外的 AI 请求阻塞
        (ai.dispatcher as okhttp3.mockwebserver.QueueDispatcher).setFailFast(true)
        ai.start()
        set(Setting.FEATURE_AI_AVAILABLE, "true")
        set(Setting.AI_BILL_RECOGNITION, "true")
        set(Setting.AI_CATEGORY_RECOGNITION, "false")
        set(Setting.API_PROVIDER, "ChatGPT")
        set(Setting.API_URI, ai.url("/v1").toString())
        org.ezbook.server.runtime.CoreRuntime.setApiKeyProvider { "" }
        set(Setting.API_MODEL, "m")
        runBlocking {
            db.ruleDao().insert(RuleModel().apply {
                app = "com.tencent.mm"; type = "NOTICE"; name = "微信支付"; systemRuleName = "rule_1"
                js = "/*RULE_MARK*/"; creator = "system"; enabled = true
            })
        }
    }

    @After fun stopAi() = ai.shutdown()

    private fun analyze(pkg: String, data: String) = runBlocking {
        BillService(db, jsExecutor = js).analyze(AnalysisParams(pkg, "NOTICE", false, data), app)
    }

    private val now get() = System.currentTimeMillis()

    @Test fun ruleMatchSavesBillWithoutCallingAi() {
        js.bill = """{"type":"Expend","money":23.4,"shopName":"星巴克","channel":"微信","time":$now}"""
        val r = analyze("com.tencent.mm", """{"title":"微信支付","text":"已支付¥23.40","t":$now}""")
        assertEquals(200, r.code)
        val bill = r.data!!.billInfoModel
        assertEquals(23.4, bill.money, 0.0)
        assertEquals("星巴克", bill.shopName)
        assertEquals(0, ai.requestCount)
        assertEquals(1, runBlocking { db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE) }.size)
        // 原始数据被记录且标记命中
        val data = runBlocking { db.dataDao().load(10, 0, "", null, null, null) }.single()
        assertEquals(true, data.match)
        assertEquals(data.id, bill.appDataId)
        assertEquals(data.id, runBlocking { db.billInfoDao().queryId(bill.id) }!!.appDataId)
        assertEquals("", bill.syncError)
    }

    @Test fun mergedNotificationsKeepIndependentSourcesAndTheFirstParentLink() = runBlocking<Unit> {
        set(Setting.AUTO_GROUP, "true")
        val at = now
        suspend fun record(channel: String): BillInfoModel {
            js.bill = """{"type":"Expend","money":8,"channel":"$channel","time":$at}"""
            val raw = """{"text":"已支付","title":"$channel","t":$at}"""
            val result = BillService(db, jsExecutor = js).analyze(AnalysisParams("com.tencent.mm", "NOTICE", false, raw), app)
            val bill = result.data!!.billInfoModel
            assertEquals(raw, db.dataDao().byId(bill.appDataId)?.data)
            return bill
        }
        val first = record("银行")
        val second = record("支付")
        assertEquals(first.id, second.groupId)
        assertEquals(false, first.appDataId == second.appDataId)
        assertEquals(first.appDataId, db.billInfoDao().queryId(first.id)!!.appDataId)
        assertEquals(second.appDataId, db.billInfoDao().queryGroup(first.id).single().appDataId)
        assertEquals(0, ai.requestCount)
    }

    @Test fun repeatedRawDataIsSkipped() {
        js.bill = """{"type":"Expend","money":5,"channel":"微信","time":$now}"""
        val raw = """{"title":"微信支付","text":"已支付¥5.00","t":1}"""
        assertEquals(200, analyze("com.tencent.mm", raw).code)
        assertEquals(400, analyze("com.tencent.mm", raw).code)
    }

    @Test fun noRuleFallsBackToAiOnce() {
        ai.enqueue(MockResponse().setBody(
            """{"choices":[{"message":{"role":"assistant","content":"{\"type\":\"Expend\",\"money\":12.8,\"shopName\":\"便利店\",\"time\":\"\"}"}}]}"""
        ).setHeader("Content-Type", "application/json"))
        val r = analyze("com.unknown.app", """{"text":"消费12.80元","t":$now}""")
        assertEquals(1, ai.requestCount)
        assertNotNull(r)
    }

    private fun enqueueAi(content: String) {
        ai.enqueue(MockResponse().setHeader("Content-Type", "application/json")
            .setBody("""{"choices":[{"message":{"role":"assistant","content":${Gson().toJson(content)}}}]}"""))
    }

    @Test fun cardMatchPrecedesAiAndUnmatchedAccountStillUsesAi() {
        set(Setting.SETTING_ASSET_MANAGER, "true")
        set(Setting.AI_ASSET_MAPPING, "true")
        runBlocking {
            db.assetsDao().insert(AssetsModel().apply { name = "招商银行(1234)" })
            db.assetsDao().insert(AssetsModel().apply { name = "现金" })
            enqueueAi("""{"asset1":"","asset2":"现金"}""")
            val bill = BillInfoModel(accountNameFrom = "招商银行储蓄卡*1234")
            AssetsMap().setAssetsMap(bill)
            assertEquals("招商银行(1234)", bill.accountNameFrom)
            assertEquals(0, ai.requestCount)
            val unknown = BillInfoModel(accountNameFrom = "未知账户")
            AssetsMap().setAssetsMap(unknown)
            assertEquals(1, ai.requestCount)
            assertEquals("现金", unknown.accountNameFrom)
        }
    }

    @Test fun assetAndCategoryAcceptMarkdownFences() = runBlocking {
        enqueueAi("```json\n{\"asset1\":\"现金\",\"asset2\":\"零钱\"}\n```")
        val result = AssetTool().execute("", "零钱", "demo", BillType.Expend)
        assertEquals("零钱", result?.get("asset2")?.asString)
        enqueueAi("```json\n餐饮\n```")
        val choices = listOf("餐饮", "其他").map { CategoryModel().apply { name = it } }
        assertEquals("餐饮", CategoryTool().execute("{}", "demo", DataType.NOTICE, choices))
        assertEquals(2, ai.requestCount)
    }

    @Test fun invalidTypeIsRejected() = runBlocking {
        val r = BillService(db, jsExecutor = js).analyze(AnalysisParams("a", "BAD", false, "x"), app)
        assertEquals(400, r.code)
    }

    @Test fun previewSkipsPersistenceAndTransfersSkipCategorization() = runBlocking<Unit> {
        set(Setting.SETTING_ASSET_MANAGER, "true")
        set(Setting.AUTO_ASSET_MAPPING, "true")
        set(Setting.AI_ASSET_MAPPING, "false")
        var categoryRuns = 0
        var exports = 0
        var result = """{"type":"Transfer","money":23.4,"remark":"原备注","accountNameFrom":"未分配账户"}"""
        val fake = object : JsExecutor() {
            override suspend fun run(code: String, data: String): String {
                if ("RULE_MARK" in code) return result
                categoryRuns++
                return """{"category":"交通"}"""
            }
        }
        val request = AnalysisParams("com.tencent.mm", "NOTICE", true, "已支付")
        BillExportSignal.register { exports++ }
        try {
            val service = BillService(db, jsExecutor = fake)
            val transfer = service.analyze(request, app).data!!.billInfoModel
            assertEquals(BillType.Transfer, transfer.type)
            assertEquals("原备注", transfer.remark)
            assertEquals(0L, transfer.appDataId)
            assertEquals("", transfer.cateName)
            assertEquals(0, categoryRuns)
            result = """{"type":"Expend","money":2,"remark":"保留","accountNameFrom":"未分配账户"}"""
            val expense = service.analyze(request, app).data!!.billInfoModel
            assertEquals(1, categoryRuns)
            assertEquals("保留", expense.remark)
            assertEquals(0, exports)
            assertEquals(0, db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE).size)
            assertEquals(0, db.assetsMapDao().list().size)
            assertEquals(0, db.dataDao().load(10, 0, "", null, null, null).size)
            assertEquals(0, ai.requestCount)
        } finally {
            BillExportSignal.register(null)
        }
    }

    @Test fun userAndSystemNamesDoNotShareAutoRecord() = runBlocking<Unit> {
        val system = db.ruleDao().loadAllSystem().single()
        db.ruleDao().insert(RuleModel().apply {
            app = system.app
            type = system.type
            name = system.name
            creator = "user"
            systemRuleName = "user_rule"
            js = "/*RULE_MARK*/"
            autoRecord = true
        })
        js.bill = """{"type":"Expend","money":10,"ruleName":"微信支付"}"""
        val request = AnalysisParams(system.app, system.type, true, "已支付")
        val result = BillService(db, jsExecutor = js).analyze(request, app)
        assertEquals(true, result.data!!.billInfoModel.auto)
    }
}
