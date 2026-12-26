package org.ezbook.server.refund

import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.ledger.yimu.FakeYiMuMcpServer
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.ledger.yimu.queryResponse
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class RefundSelectionTest : CoreTestBase() {
    private val now = System.currentTimeMillis()
    private val draft = BillInfoModel(type = BillType.IncomeRefund, time = now, money = 31.0,
        state = BillState.Edited, extendData = "611")
    private val matches get() = db.refundMatchDao()
    private val bills get() = db.billInfoDao()
    private val mirrors get() = db.externalBillDao()
    private val writes get() = db.mcpWriteAuditDao()

    private suspend fun FakeYiMuMcpServer.select(name: String): ExternalBillModel {
        respond = { tool, _ ->
            if (tool == "query_bills") """{"bills":[{"bill_id":"611","type":"expense","amount":31,"time":${now - 30000},"remark":"$name"}]}"""
            else null
        }
        YiMuMcpAPI.confirmBinding(config())
        return YiMuMcpAPI.refundCandidates(draft, config()).single()
    }

    private fun FakeYiMuMcpServer.business() = calls.map { it.first }.filterNot { it == "query_bills" }

    private suspend fun save(row: BillInfoModel, cfg: YiMuMcpConfig, target: ExternalBillModel, match: Long = 0) =
        YiMuMcpAPI.saveRefundDraft(row, match, cfg.bindingLabel(), YiMuMcpAPI.refundFingerprint(target))

    private suspend fun blocked(bill: BillInfoModel, cfg: YiMuMcpConfig) {
        val result = YiMuMcpAPI.executeRefund(bill, cfg.copy(refundStrategy = "strategy_a")) { error("unexpected URI") }
        assertFalse(result.success)
    }

    @Test fun queuedSameIdAcrossServersCannotDeleteUpdateOrAddUntilReselected() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { a -> FakeYiMuMcpServer().use { b ->
            val old = a.select("first")
            val full = draft.copy(id = save(draft, a.config(), old))
            val partial = draft.copy(money = 9.0)
            partial.id = BillAPI.put(partial) // 兼容只有 extendData 的旧队列
            assertTrue(full.id > 0 && partial.id > 0)
            val chosen = b.select("second")
            assertEquals(0L, save(draft, a.config(), old))
            assertEquals(0L, save(draft, b.config(), old))
            assertEquals(0L, save(full, a.config(), chosen))
            assertEquals(2, BillAPI.syncResult().getOrThrow().size)
            YiMuMcpAPI.resetForTest()
            for (item in listOf(full, partial)) {
                assertEquals(1, matches.byLocalBill(item.id).count { it.status == "isolated" })
                BillAPI.put(item.copy(remark = "edited"))
                blocked(bills.queryId(item.id)!!, b.config())
                blocked(item, b.config().copy(enabled = false))
            }
            assertTrue(a.business().isEmpty() && b.business().isEmpty())
            assertTrue(writes.list().isEmpty())
            val cfg = b.config().copy(refundStrategy = "strategy_a")
            repeat(2) { assertEquals(partial.id, save(partial, cfg, chosen)) }
            assertEquals(1, matches.byLocalBill(partial.id).count { it.status == "suggested" })
            repeat(2) { assertTrue(YiMuMcpAPI.executeRefund(partial, cfg).success) }
            assertEquals(listOf("update_bill", "set_bill_tags"), b.business())
            assertEquals(0L, save(partial, cfg, mirrors.find("yimu_mcp", "611")!!))
            assertEquals(2, writes.activeForBill(partial.id).size)
        } }
    }

    @Test fun sameBindingUsesFullVersionAtSaveAndBeforeSending() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val selected = server.select("one")
            val cfg = server.config().copy(refundStrategy = "strategy_a")
            val mirror = mirrors.find("yimu_mcp", "611")!!
            val changed = mirror.copy(tagsJson = """["new"]""")
            assertNotEquals(YiMuMcpAPI.refundFingerprint(mirror), YiMuMcpAPI.refundFingerprint(changed))
            val id = save(draft, cfg, selected)
            assertTrue(id > 0)
            val saved = draft.copy(id = id)
            mirrors.update(changed)
            assertEquals(0L, save(saved.copy(money = 22.0), cfg, selected))
            assertEquals(31.0, bills.queryId(id)!!.money, 0.0)
            blocked(saved, cfg)
            mirrors.update(mirror)
            val result = YiMuMcpAPI.executeRefund(saved, cfg, org.ezbook.server.ledger.LedgerSyncOptions(
                isCurrent = { mirrors.update(mirror.copy(remark = "two")); true }))
            assertFalse(result.success)
            assertTrue(server.business().isEmpty())
            assertTrue(writes.list().isEmpty())
            val fresh = mirrors.find("yimu_mcp", "611")!!
            server.refundOrigin = fresh
            assertEquals(id, save(saved, cfg, fresh))
            assertTrue(YiMuMcpAPI.executeRefund(saved, cfg).success)
            assertEquals(listOf("delete_bill"), server.business())
        }
    }

    @Test fun decimalFlagsInCandidateAndRereadMustAgreeBeforeRefund() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val cfg = server.config().copy(refundStrategy = "strategy_a")
            YiMuMcpAPI.confirmBinding(cfg)
            var excluded = "1.0"
            var reimburse = "false"
            server.respond = { tool, args ->
                if (tool == "query_bills") {
                    val flags = if (args.has("ids")) """"excluded":false,"reimburse":$reimburse"""
                        else """"is_excluded":$excluded,"is_reimburse":"1.00""""
                    """{"bills":[{"bill_id":"611","type":"expense","amount":31,"time":${now - 30000},$flags}]}"""
                } else null
            }
            assertTrue(YiMuMcpAPI.refundCandidates(draft, cfg).isEmpty())
            excluded = "0.0"
            val selected = YiMuMcpAPI.refundCandidates(draft, cfg).single()
            assertTrue(selected.isReimburse && !selected.isExcluded)
            val saved = draft.copy(id = save(draft, cfg, selected))
            val prior = matches.byLocalBill(saved.id).single()
            blocked(saved, cfg)
            assertTrue(server.business().isEmpty())
            assertEquals(prior, matches.byLocalBill(saved.id).single())
            assertTrue(writes.list().isEmpty())
            reimburse = "true"
            assertTrue(YiMuMcpAPI.executeRefund(saved, cfg).success)
            assertEquals(listOf("delete_bill"), server.business())
        }
    }

    @Test fun conflictingOrInvalidAliasesCannotAuthorizeARefundButAValidRereadCan() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val chosen = server.select("first")
            val cfg = server.config().copy(refundStrategy = "strategy_a")
            val saved = draft.copy(id = save(draft, cfg, chosen))
            val prior = matches.byLocalBill(saved.id).single()
            val mirror = mirrors.find("yimu_mcp", "611")
            val row = chosen.queryResponse().substringAfter('[').substringBeforeLast(']')
            val changes = listOf(
                """{"remote_id":"612"}""", """{"remoteId":false}""", """{"id":["611"]}""",
                """{"money":8}""", """{"amount":"bad","money":31}""", """{"amount":null,"money":null}""",
                """{"fee":[]}""", """{"refunded_amount":"x"}""", """{"refundedAmount":1}""",
                """{"book_name":"另一本"}""", """{"subCategory":"其他"}""", """{"from_account":"卡"}""",
                """{"to_account":true}""", """{"category":{}}""", """{"tags":false}""",
                """{"excluded":true}""", """{"isExcluded":"unknown"}""", """{"is_reimburse":2}""",
                """{"reimburse":"是"}""", """{"time":null,"created_at":${chosen.time}}""",
            )
            val invalid = changes.map { change ->
                val item = JsonParser.parseString(row).asJsonObject
                JsonParser.parseString(change).asJsonObject.entrySet().forEach { (k, v) -> item.add(k, v) }
                """{"bills":[$item]}"""
            } + listOf(
                """{"items":[],"bills":[$row]}""", """{"records":[$row,$row],"data":{"bills":[$row]}}""",
                """{"data":{"bills":[$row]},"meta":{"pagination":{"has_more":true}}}""",
                """{"bills":[$row],"total":2}""",
            )
            for (response in invalid) {
                server.respond = { tool, _ -> if (tool == "query_bills") response else null }
                blocked(saved, cfg)
                assertEquals(prior, matches.byLocalBill(saved.id).single())
                assertEquals(mirror, mirrors.find("yimu_mcp", "611"))
            }
            assertEquals(invalid.size, server.calls.count { it.first == "query_bills" } - 1)
            assertTrue(writes.list().isEmpty() && server.business().isEmpty())
            server.respond = { tool, _ ->
                if (tool == "query_bills") """{"bills":[{
                    "bill_id":null,"remote_id":"611","id":611,"remoteId":"611","type":"expense",
                    "time":${chosen.time},"date":"2024-01-01","created_at":$now,
                    "money":"31.00","amount":31,"refundedAmount":"0.00","refunded_amount":0,
                    "book":null,"book_name":"","sub_category":null,"from_account":null,"account":null,
                    "remark":"first","to_account":null,"tags":null,"is_excluded":"否","excluded":0,
                    "isExcluded":false,"reimburse":"0","is_reimburse":null,"other":{"id":"foreign","amount":1}
                }]}""" else null
            }
            assertTrue(YiMuMcpAPI.executeRefund(saved, cfg).success)
            assertEquals(listOf("delete_bill"), server.business())
        }
    }

    @Test fun authoritativeReadMustReturnOneCompleteUnchangedOriginBeforeAnyWrite() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val chosen = server.select("first")
            val cfg = server.config().copy(refundStrategy = "strategy_a")
            val saved = draft.copy(id = save(draft, cfg, chosen))
            val prior = matches.byLocalBill(saved.id).single()
            val row = chosen.queryResponse().substringAfter('[').substringBeforeLast(']')
            val cases = listOf(
                """{"bills":[]}""", """{"bills":[$row,$row]}""",
                """{"bills":[$row],"truncated":true,"next_offset":1}""",
                """{"success":false,"message":"不允许删除该账单"}""", "{",
                chosen.queryResponse().replace("\"refunded_amount\":0.0", "\"refunded_amount\":\"NaN\""),
                chosen.copy(remoteId = "unknown").queryResponse(),
                chosen.copy(money = 30.0).queryResponse(),
                chosen.copy(money = 41.0).queryResponse(),
                chosen.copy(refundedAmount = 1.0).queryResponse(),
                chosen.copy(remark = "different").queryResponse(),
                chosen.copy(tagsJson = """["changed"]""").queryResponse(),
                chosen.copy(category = "new").queryResponse(),
                chosen.copy(isExcluded = true).queryResponse(),
                chosen.copy(time = chosen.time + 1).queryResponse(),
            )
            for ((i, response) in cases.withIndex()) {
                server.respond = { tool, _ -> if (tool == "query_bills") response else null }
                val before = server.calls.size
                blocked(saved, cfg)
                assertEquals("case $i", before + 1, server.calls.size)
                val query = server.last("query_bills")
                assertEquals("611", query["ids"].asJsonArray.single().asString)
                assertTrue(query["include_excluded"].asBoolean)
                assertEquals(prior, matches.byLocalBill(saved.id).single())
                assertEquals(BillState.Edited, bills.queryId(saved.id)!!.state)
                assertTrue(writes.list().isEmpty() && server.business().isEmpty())
            }
            // 列表过滤的不可退行不能给旧的本地快照提供授权。
            server.respond = { tool, _ -> if (tool == "query_bills") chosen.copy(money = 2.0).queryResponse() else null }
            assertTrue(YiMuMcpAPI.refundCandidates(saved, cfg).isEmpty())
            blocked(saved, cfg)
            assertEquals(prior, matches.byLocalBill(saved.id).single())
            assertTrue(writes.list().isEmpty() && server.business().isEmpty())
            val fresh = server.select("replacement")
            blocked(saved, cfg)
            assertEquals(saved.id, save(saved, cfg, fresh))
            repeat(2) { assertTrue(YiMuMcpAPI.executeRefund(saved, cfg).success) }
            assertEquals(listOf("delete_bill"), server.business())
            assertEquals("", YiMuMcpAPI.refundMatches().single().reason)
        }
    }

    @Test fun legacyLinkedSelectionMustAlsoPassTheLiveRead() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val selected = server.select("old")
            val saved = draft.copy(id = BillAPI.put(draft))
            server.refundOrigin = selected.copy(account = "different")
            for (strategy in listOf("strategy_a", RefundExecutor.B)) {
                blocked(saved, server.config().copy(refundStrategy = strategy))
            }
            mirrors.delete("yimu_mcp", selected.remoteId)
            blocked(saved, server.config())
            assertTrue(matches.byLocalBill(saved.id).isEmpty())
            assertTrue(writes.list().isEmpty() && server.business().isEmpty())
        }
    }

    @Test fun unknownOriginIsIsolatedEvenOnImplicitFirstBindingAndUnlinkDoesNotRefund() = runBlocking<Unit> {
        val old = draft.copy(id = BillAPI.put(draft))
        FakeYiMuMcpServer().use { server ->
            val cfg = server.config().copy(refundStrategy = "strategy_a")
            blocked(old, cfg)
            server.select("first")
            blocked(old, cfg)
            assertEquals("isolated", matches.byLocalBill(old.id).single().status)
            assertTrue(server.business().isEmpty())
            val detached = old.copy(extendData = "")
            BillAPI.put(detached)
            assertTrue(YiMuMcpAPI.executeRefund(detached, cfg).success)
            assertEquals(listOf("add_bill"), server.business())
        }
    }

    @Test fun existingLegacySameBindingCanSyncAndAnotherAccountCannotAdoptReceipt() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { a -> FakeYiMuMcpServer().use { b ->
            a.select("one")
            val saved = draft.copy(id = BillAPI.put(draft))
            val cfg = a.config().copy(refundStrategy = "strategy_a")
            assertTrue(YiMuMcpAPI.executeRefund(saved, cfg).success)
            assertEquals(listOf("delete_bill"), a.business())
            val target = b.select("two")
            assertEquals(0L, save(saved, b.config(), target))
            blocked(saved, b.config())
            assertTrue(b.business().isEmpty())
            assertEquals(1, writes.activeForBill(saved.id).size)
        } }
    }

    @Test fun pendingMatchAndDifferentTargetCannotBeOverwrittenAndSqlFailureRollsBack() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val one = server.select("one")
            val cfg = server.config()
            val two = one.copy(id = 0, remoteId = "612")
            mirrors.insert(two)
            db.settingDao().set(Setting.FEATURE_AI_AVAILABLE, "true")
            val tool = RefundMatchTool { _, _ ->
                """{"candidateIndex":1,"confidence":0.92,"matchType":"full","reason":"已匹配"}"""
            }
            val match = tool.match(draft, listOf(one), cfg).matchId
            assertEquals(0L, save(draft.copy(extendData = "612"), cfg, two, match))
            assertEquals(0L, save(draft.copy(money = 10.0), cfg, one, match))
            assertTrue(BillAPI.syncResult().getOrThrow().isEmpty())
            val id = save(draft, cfg, one, match)
            assertTrue(id > 0)
            assertEquals(id, matches.byId(match)!!.localBillId)
            val saved = draft.copy(id = id, extendData = "612")
            val sql = db.openHelper.writableDatabase
            sql.execSQL("CREATE TRIGGER deny BEFORE UPDATE ON refund_match BEGIN SELECT RAISE(ABORT, 'test'); END")
            assertEquals(0L, save(saved, cfg, two))
            sql.execSQL("DROP TRIGGER deny")
            assertEquals("611", bills.queryId(id)!!.extendData)
            assertEquals(id, save(saved, cfg, two))
            assertEquals("612", matches.byLocalBill(id).single().targetRemoteId)
            writes.insert(McpWriteAuditModel(localBillId = id, action = "add_bill", writeLogId = "local-review:test"))
            assertEquals(0L, save(draft.copy(id = id), cfg, one))
            blocked(saved, cfg)
            assertTrue(server.business().isEmpty())
        }
    }

    @Test fun delayedRecommendationCannotReauthorizeIsolatedDraft() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { a -> FakeYiMuMcpServer().use { b ->
            val selected = a.select("first")
            val saved = draft.copy(id = save(draft, a.config(), selected))
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            db.settingDao().set(Setting.FEATURE_AI_AVAILABLE, "true")
            val tool = RefundMatchTool { _, _ ->
                entered.complete(Unit)
                release.await()
                """{"candidateIndex":1,"confidence":0.9,"matchType":"full"}"""
            }
            val late = async(Dispatchers.IO) { runCatching { tool.match(saved, listOf(selected), a.config()) } }
            try {
                withTimeout(5000) { entered.await() }
                b.select("second")
            } finally { release.complete(Unit) }
            assertTrue(late.await().isFailure)
            val id = matches.insert(RefundMatchModel(targetRemoteId = "611", status = "suggested", refundAmount = 31.0))
            YiMuMcpAPI.attachRefundSuggestion(id, saved)
            assertEquals(0L, matches.byId(id)!!.localBillId)
            blocked(saved, b.config())
            assertTrue(b.business().isEmpty())
        } }
    }
}
