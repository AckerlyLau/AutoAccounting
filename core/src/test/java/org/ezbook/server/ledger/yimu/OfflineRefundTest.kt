package org.ezbook.server.ledger.yimu

import com.google.gson.JsonParser
import java.time.YearMonth
import java.time.ZoneId
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.agent.AgentToolRegistry
import org.ezbook.server.agent.STATS
import org.ezbook.server.agent.obj
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class OfflineRefundTest : CoreTestBase() {
    private val month = YearMonth.of(2026, 2)
    private val spent = month.atEndOfMonth().atTime(17, 30).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val returned = spent + 86_400_000
    private val origin = BillInfoModel(time = spent, money = 90.0, type = BillType.Expend, state = BillState.Synced,
        bookName = "家庭", cateName = "餐饮 - 午餐", remark = "餐点", accountNameFrom = "卡", tags = "早,晚")

    private suspend fun assertProjection(period: YearMonth, amounts: List<Double>, total: Double = amounts.sum()) {
        fun start(m: YearMonth) = m.atDay(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val rows = db.offlineRows(start(period), start(period.plusMonths(1)) - 1)
        assertEquals(amounts.sorted(), rows.map { it.row.money }.sorted())
        assertEquals(total, CacheTotals(rows).monthly()["expense"]!!, 0.0)
        val tool = AgentToolRegistry(db).call(STATS, obj("metric" to "overview", "month" to period.toString()))
        val result = JsonParser.parseString(tool.content).asJsonObject
        assertTrue(result["degraded"].asBoolean)
        assertEquals(total, result["expense"].asDouble, 0.0)
    }

    private suspend fun refund(amount: Double, linked: Boolean) {
        FakeYiMuMcpServer().use { fake ->
            val cfg = fake.config().copy(refundStrategy = "strategy_a")
            fake.respond = { tool, _ ->
                if (tool == "query_bills") """{"bills":[{"bill_id":"R55","type":"expense","amount":90,"time":$spent,
                    "category":"餐饮","sub_category":"午餐","remark":"餐点","book":"家庭","account":"卡","tags":["晚","早"]}]}"""
                else null
            }
            val localId = BillAPI.put(origin)
            if (linked) db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = localId,
                action = "add_bill", remoteBillId = "R55", writeLogId = "original"))
            val refund = BillInfoModel(time = returned, money = amount, type = BillType.IncomeRefund,
                state = BillState.Edited, bookName = "家庭", extendData = "R55")
            val target = YiMuMcpAPI.refundCandidates(refund, cfg).single()
            assertProjection(month, listOf(90.0))
            refund.id = YiMuMcpAPI.saveRefundDraft(refund, 0, YiMuMcpAPI.refundFingerprint(target))
            assertTrue(refund.id > 0)
            assertTrue(YiMuMcpAPI.executeRefund(refund, cfg).success)
            db.billInfoDao().updateStatus(refund.id, BillState.Synced)
            val net = if (amount == origin.money) emptyList() else listOf(origin.money - amount)
            assertProjection(month, net)
            assertProjection(month.plusMonths(1), emptyList())
            assertEquals(net, db.offlineRows(spent, returned).map { it.row.money })
            val mirror = db.externalBillDao().find("yimu_mcp", "R55")
            if (net.isEmpty()) assertNull(mirror) else assertEquals(90.0, mirror!!.money, 0.0)
            db.externalBillDao().delete("yimu_mcp", "R55")
            assertProjection(month, net)
            assertProjection(month.plusMonths(1), emptyList())
            assertEquals(net, db.offlineRows(spent, returned).map { it.row.money })
            assertEquals(90.0, db.billInfoDao().queryId(localId)!!.money, 0.0)
        }
    }

    @Test fun unlinkedPartialReducesOnlyTheOriginalPeriod() = runBlocking { refund(20.0, false) }
    @Test fun unlinkedFullConsumesTheLocalTwinBeforeHidingTheMirror() = runBlocking { refund(90.0, false) }
    @Test fun linkedPartialAlsoProjectsWhenTheMirrorIsGone() = runBlocking { refund(20.0, true) }
    @Test fun linkedFullAlsoDisappearsWhenTheMirrorIsGone() = runBlocking { refund(90.0, true) }

    /** 用实际发出的改价、备注和标签重建一木回读值，不能依赖退款前的镜像正文。 */
    private suspend fun sequence(firstIsIncome: Boolean, reloadByPull: Boolean, loseMirror: Boolean = false) {
        FakeYiMuMcpServer().use { fake ->
            val cfg = fake.config().copy(refundStrategy = "strategy_a")
            val originId = BillAPI.put(origin.copy())
            val stored = db.billInfoDao().queryId(originId)!!
            var remote = origin.localRow().copy(remoteId = "R55")
            fake.respond = { tool, _ -> if (tool == "query_bills") remote.queryResponse() else null }
            val draft = BillInfoModel(time = returned, type = BillType.IncomeRefund, state = BillState.Edited,
                bookName = "家庭", extendData = remote.remoteId)
            suspend fun apply(amount: Double, income: Boolean): Long {
                val config = if (income) fake.config() else cfg
                val bill = draft.copy(money = amount)
                val target = YiMuMcpAPI.refundCandidates(bill, config).single()
                bill.id = YiMuMcpAPI.saveRefundDraft(bill, 0, YiMuMcpAPI.refundFingerprint(target))
                assertTrue(bill.id > 0)
                val prior = db.refundMatchDao().byLocalBill(bill.id).single()
                if (amount == 10.0) {
                    // 同一选择，权威原单在第一次退款后回读到旧余额时不能执行下一笔。
                    fake.refundOrigin = remote.copy(money = remote.money + 20.0)
                    val count = fake.calls.size
                    assertFalse(YiMuMcpAPI.executeRefund(bill, config) { error("unexpected URI") }.success)
                    assertEquals(listOf("query_bills"), fake.calls.drop(count).map { it.first })
                    assertEquals(prior, db.refundMatchDao().byLocalBill(bill.id).single())
                    fake.refundOrigin = null
                }
                repeat(2) { assertTrue(YiMuMcpAPI.executeRefund(bill, config).success) }
                db.billInfoDao().updateStatus(bill.id, BillState.Synced)
                if (!income) {
                    val patch = fake.last("update_bill")
                    val net = remote.money - amount
                    assertEquals(net, patch["amount"].asDouble, 0.0)
                    remote = remote.copy(money = net, remark = patch.str("remark"))
                }
                val tags = fake.last("set_bill_tags")["add"].asJsonArray.map { it.asString }
                remote = remote.copy(tagsJson = com.google.gson.Gson().toJson((remote.tags() + tags).distinct()))
                if (loseMirror) db.externalBillDao().delete("yimu_mcp", remote.remoteId)
                delay(5) // 查询起点必须晚于本次写入，否则旧快照受保护。
                if (reloadByPull) YiMuBillPuller(YiMuMcpClient(config)) { returned }.pullAndReview(7)
                else YiMuMcpAPI.refundCandidates(draft.copy(money = 1.0), config)
                val mirror = db.externalBillDao().find("yimu_mcp", remote.remoteId)!!
                assertEquals(remote.remark, mirror.remark)
                assertEquals(remote.tags(), mirror.tags())
                assertEquals(90.0, mirror.money, 0.0)
                assertEquals(if (amount == 20.0) 20.0 else 30.0, mirror.refundedAmount, 0.0)
                val match = db.refundMatchDao().byId(prior.id)!!
                assertEquals(origin.localRow().consumptionDigest(), match.originDigest)
                assertFalse(origin.remark in match.reason)
                assertProjection(month, listOf(remote.money))
                return prior.id
            }

            apply(20.0, firstIsIncome)
            apply(10.0, false)
            assertEquals(if (firstIsIncome) 80.0 else 60.0, remote.money, 0.0)
            assertEquals(2, fake.calls.count { it.first == "set_bill_tags" })
            assertEquals(30.0, db.externalBillDao().find("yimu_mcp", remote.remoteId)!!.refundedAmount, 0.0)
            db.externalBillDao().delete("yimu_mcp", remote.remoteId)
            assertProjection(month, listOf(remote.money))
            val current = db.billInfoDao().queryId(originId)!!
            assertEquals(stored.localRow(), current.localRow())
        }
    }

    @Test fun consecutiveAdjustmentsUseLiveNetAndOriginalIdentity() = runBlocking {
        sequence(firstIsIncome = false, reloadByPull = true)
    }

    @Test fun incomeFollowedByAdjustmentNeverChargesTheIncomeTwice() = runBlocking {
        sequence(firstIsIncome = true, reloadByPull = false)
    }

    @Test fun missingMirrorDuringPullRestoresGrossThroughTwoAdjustments() = runBlocking {
        sequence(firstIsIncome = false, reloadByPull = true, loseMirror = true)
    }

    @Test fun missingMirrorInCandidatesRestoresOnlyTheAdjustedPrincipalAfterRefundIncome() = runBlocking {
        sequence(firstIsIncome = true, reloadByPull = false, loseMirror = true)
    }

    @Test fun editingReducedExpensePreservesGrossAndUsesNetOnTheWire() = runBlocking {
        editAfterPartialRefund(reduceOrigin = true)
    }

    @Test fun editingExpenseAfterRefundIncomeNeverAddsTheIncomeBack() = runBlocking {
        editAfterPartialRefund(reduceOrigin = false)
    }

    private suspend fun editAfterPartialRefund(reduceOrigin: Boolean) {
        FakeYiMuMcpServer().use { fake ->
            val cfg = fake.config().copy(refundStrategy = if (reduceOrigin) "strategy_a" else "strategy_b")
            val reader = YiMuLedgerReader(cfg)
            val offline = YiMuLedgerReader(cfg.copy(token = "offline"))
            var remote = origin.copy(tags = "", time = spent + 1234).localRow().copy(remoteId = "R55")
            fake.respond = { tool, _ -> if (tool == "query_bills") remote.queryResponse() else null }
            val draft = BillInfoModel(time = returned, type = BillType.IncomeRefund, state = BillState.Edited,
                money = 20.0, bookName = "家庭", extendData = remote.remoteId)
            val selected = YiMuMcpAPI.refundCandidates(draft, cfg).single()
            draft.id = YiMuMcpAPI.saveRefundDraft(draft, 0, YiMuMcpAPI.refundFingerprint(selected))
            assertTrue(YiMuMcpAPI.executeRefund(draft, cfg).success)
            BillAPI.status(draft.id, true)
            if (reduceOrigin) {
                val patch = fake.last("update_bill")
                remote = remote.copy(money = patch.number("amount"), remark = patch.str("remark"))
            }
            remote = remote.copy(tagsJson = fake.last("set_bill_tags")["add"].toString())

            suspend fun read() = reader.listGrouped(year = month.year, month = month.monthValue)
            suspend fun verify(gross: Double, net: Double) {
                val cached = db.externalBillDao().find("yimu_mcp", remote.remoteId)!!
                assertTrue(cached.sameVersion(remote.copy(money = gross, refundedAmount = 20.0)))
                val online = read()
                assertTrue(online.fromRemote)
                assertEquals(net, online.groups.single().bills.single().money, 0.0)
                val fallback = offline.listGrouped(year = month.year, month = month.monthValue)
                assertTrue(fallback.degraded)
                assertEquals(net, fallback.groups.single().bills.single().money, 0.0)
                assertEquals(net, offline.monthlyStats(month.year, month.monthValue).getValue("expense"), 0.0)
                val next = draft.copy(id = 0, money = if (gross == 90.0) 60.0 else 30.0)
                val candidate = YiMuMcpAPI.refundCandidates(next, cfg.copy(enabled = false)).single()
                assertEquals(gross, candidate.money, 0.0)
                assertEquals(20.0, candidate.refundedAmount, 0.0)
            }

            val view = read()
            val ref = view.remoteLinks.values.single()
            val net = if (reduceOrigin) 70.0 else 90.0
            val note = view.groups.single().bills.single().copy(remark = "补注")
            assertTrue(YiMuMcpAPI.updateRemoteBill(cfg, ref.remoteId, note, ref.initialTags).success)
            val sent = fake.last("update_bill")
            assertEquals(setOf("id", "remark"), sent.keySet())
            remote = remote.copy(remark = sent.str("remark"))
            verify(90.0, net)

            val tagged = note.copy(tags = "复查")
            val count = fake.calls.size
            assertTrue(YiMuMcpAPI.updateRemoteBill(cfg, ref.remoteId, tagged, ref.initialTags).success)
            assertEquals(listOf("set_bill_tags"), fake.calls.drop(count).map { it.first })
            val tags = fake.last("set_bill_tags")
            assertEquals(ref.initialTags, tags.items("remove").map { it.asString })
            assertEquals(listOf("复查"), tags.items("add").map { it.asString })
            remote = remote.copy(tagsJson = tags["add"].toString())
            verify(90.0, net)

            assertTrue(YiMuMcpAPI.updateRemoteBill(cfg, ref.remoteId, tagged.copy(money = 50.01), remote.tags()).success)
            val price = fake.last("update_bill")
            assertEquals(setOf("id", "amount"), price.keySet())
            remote = remote.copy(money = price.number("amount"))
            verify(if (reduceOrigin) 70.01 else 50.01, 50.01)
        }
    }

    @Test fun linkedLocalResyncUsesTheOriginalExpenseBeforeReduction() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val id = BillAPI.put(origin.copy())
            db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = id, action = "add_bill", remoteBillId = "R55"))
            db.externalBillDao().insert(origin.localRow().copy(source = "yimu_mcp", remoteId = "R55", refundedAmount = 20.0))
            db.refundMatchDao().insert(RefundMatchModel(targetRemoteId = "R55", status = "applied",
                strategy = ADJUST_ORIGIN, matchType = "partial", refundAmount = 20.0))
            suspend fun sync(gross: Double) {
                val result = YiMuAdapter { fake.config() }.syncBill(origin.copy(id = id, money = gross, remark = "补注"),
                    LedgerSyncOptions()) { error("unexpected URI") }
                assertTrue(result.success)
                assertEquals(gross, db.externalBillDao().find("yimu_mcp", "R55")!!.money, 0.0)
            }
            sync(90.0)
            assertEquals(setOf("id", "remark"), fake.last("update_bill").keySet())
            sync(85.0)
            assertEquals(65.0, fake.last("update_bill").number("amount"), 0.0)
        }
    }

    @Test fun evictionCannotEnlargeTheRefundableAmount() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val cfg = fake.config().copy(refundStrategy = "strategy_a")
            val local = BillAPI.put(origin.copy())
            val dao = db.externalBillDao()
            val original = origin.localRow().copy(remoteId = "R55")
            var remote = original
            fake.respond = { tool, _ -> if (tool == "query_bills") remote.queryResponse() else null }
            val draft = BillInfoModel(time = returned, money = 20.0, type = BillType.IncomeRefund,
                state = BillState.Edited, bookName = "家庭", extendData = remote.remoteId)
            suspend fun candidates(amount: Double) = YiMuMcpAPI.refundCandidates(draft.copy(money = amount), cfg)
            val selected = candidates(20.0).single()
            draft.id = YiMuMcpAPI.saveRefundDraft(draft, 0, YiMuMcpAPI.refundFingerprint(selected))
            assertTrue(YiMuMcpAPI.executeRefund(draft, cfg).success)
            db.billInfoDao().updateStatus(draft.id, BillState.Synced)
            dao.delete("yimu_mcp", remote.remoteId)
            delay(5)
            // 权威端暂时读到冲减前的 90，不能复原成 110 并允许再退 80。
            assertTrue(candidates(80.0).isEmpty())
            YiMuBillPuller(YiMuMcpClient(cfg)) { returned }.pullAndReview(7)
            assertNull(dao.find("yimu_mcp", remote.remoteId))
            assertProjection(month, listOf(70.0))
            remote = remote.copy(money = 70.0, refundedAmount = 20.0)
            val restored = candidates(70.0).single()
            assertEquals(90.0, restored.money, 0.0)
            assertEquals(20.0, restored.refundedAmount, 0.0)
            fake.redirect = true
            assertEquals(90.0, candidates(70.0).single().money, 0.0)
            fake.redirect = false
            dao.delete("yimu_mcp", remote.remoteId)
            assertEquals(90.0, db.billInfoDao().queryId(local)!!.money, 0.0)
            assertEquals(listOf("update_bill", "set_bill_tags"), fake.calls.map { it.first }.filterNot { it == "query_bills" })
        }
    }

    @Test fun recoveryDoesNotForgetPreexistingRefundsOrDoubleCountTheServerTotal() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val cfg = fake.config().copy(refundStrategy = "strategy_a")
            val dao = db.externalBillDao()
            var remote = origin.localRow().copy(remoteId = "R55", refundedAmount = 20.0)
            fake.respond = { tool, _ -> if (tool == "query_bills") remote.queryResponse() else null }
            val draft = BillInfoModel(time = returned, money = 20.0, type = BillType.IncomeRefund,
                state = BillState.Edited, bookName = "家庭", extendData = remote.remoteId)
            suspend fun select(value: Double) = YiMuMcpAPI.refundCandidates(draft.copy(money = value), cfg)
            val first = select(20.0).single()
            draft.id = YiMuMcpAPI.saveRefundDraft(draft, 0, YiMuMcpAPI.refundFingerprint(first))
            assertTrue(YiMuMcpAPI.executeRefund(draft, cfg).success)
            delay(5)
            for (reported in listOf(20.0, 40.0)) {
                remote = remote.copy(money = 70.0, refundedAmount = reported)
                dao.delete("yimu_mcp", remote.remoteId)
                assertTrue(select(50.01).isEmpty())
                assertEquals(40.0, select(50.0).single().refundedAmount, 0.0)
            }
            val last = draft.copy(id = 0, money = 50.0)
            last.id = YiMuMcpAPI.saveRefundDraft(last, 0, YiMuMcpAPI.refundFingerprint(select(50.0).single()))
            assertTrue(YiMuMcpAPI.executeRefund(last, cfg).success)
            delay(5)
            dao.delete("yimu_mcp", remote.remoteId)
            assertTrue(select(1.0).isEmpty())
            YiMuBillPuller(YiMuMcpClient(cfg)) { returned }.pullAndReview(7)
            assertNull(dao.find("yimu_mcp", remote.remoteId))
        }
    }

    @Test fun aRevisedMirrorConsumesOneOriginalAndNeverItsRevisedTwinToo() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val cfg = fake.config()

            val remote = origin.localRow().copy(source = "yimu_mcp", remoteId = "ABC")
            val adjusted = remote.copy(refundedAmount = 15.0, remark = "退款标记", tagsJson = """["新"]""")
            db.externalBillDao().insert(adjusted)
            val match = RefundMatchModel(strategy = ADJUST_ORIGIN, status = "applied", targetRemoteId = remote.remoteId,
                matchType = "partial", refundAmount = 15.0)
            db.refundMatchDao().insert(match.withOrigin(remote.consumptionDigest(), remote.money, adjusted.refundedAmount))
            repeat(2) { db.billInfoDao().insert(origin.copy()) }
            db.billInfoDao().insert(origin.copy(remark = adjusted.remark, tags = "新"))
            db.billInfoDao().insert(origin.copy(fee = 1.0))
            assertProjection(month, listOf(75.0, 90.0, 90.0, 90.0))
            db.externalBillDao().delete("yimu_mcp", remote.remoteId)
            assertProjection(month, listOf(75.0, 90.0, 90.0, 90.0))
            db.refundMatchDao().insert(match.copy(targetRemoteId = "OLD"))
            assertProjection(month, listOf(75.0, 90.0, 90.0, 90.0))
        }
    }

    @Test fun eachGrossMirrorOffsetsOnlyOneExactSyncedCopyBeforeAdjustments() = runBlocking<Unit> {
        repeat(3) { db.billInfoDao().insert(origin) }
        val refunds = db.refundMatchDao()
        val mirror = origin.localRow().copy(source = "yimu_mcp", tagsJson = """["晚","早"]""")
        db.externalBillDao().insert(mirror.copy(remoteId = "a", refundedAmount = 90.0))
        db.externalBillDao().insert(mirror.copy(remoteId = "b", refundedAmount = 21.0))
        val adjustment = RefundMatchModel(strategy = ADJUST_ORIGIN, status = "applied", targetRemoteId = "b",
            matchType = "partial", refundAmount = 10.0)
        refunds.insert(adjustment.copy(targetRemoteId = "a", matchType = "full", refundAmount = 90.0))
        refunds.insert(adjustment)
        refunds.insert(adjustment.copy(refundAmount = 11.0))
        assertProjection(month, listOf(90.0, 69.0))
        db.billInfoDao().insert(origin.copy(money = 69.0))
        db.billInfoDao().insert(origin.copy(tags = "早"))
        db.billInfoDao().insert(origin.copy(flag = BillInfoModel.FLAG_NOT_COUNT))
        db.billInfoDao().insert(origin.copy(state = BillState.Edited))
        assertProjection(month, listOf(90.0, 69.0, 69.0, 90.0, 90.0, 90.0), 408.0)
    }
}
