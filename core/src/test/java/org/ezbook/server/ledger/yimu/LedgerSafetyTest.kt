package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.*
import net.ankio.auto.http.api.YiMuMcpAPI
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpHttpClient
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class LedgerSafetyTest : CoreTestBase() {
    private val now = System.currentTimeMillis()
    private val sample = BillInfoModel(id = 61, type = BillType.Expend, money = 100.0, time = now - 1000,
        state = BillState.Edited, cateName = "食品")
    private val audits get() = db.mcpWriteAuditDao()
    private val mirrors get() = db.externalBillDao()
    private suspend fun send(server: FakeYiMuMcpServer, bill: BillInfoModel = sample) =
        YiMuAdapter { server.config() }.syncBill(bill, LedgerSyncOptions()) { error("unexpected URI") }

    @Test fun brokenReceiptOrIntermediateStateNeverReplaysAfterRestart() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            for ((i, response) in listOf("{", """{"write_log_id":"L","bill_id":"B","status":"pending"}""",
                """{"write_log_id":"L","bill_id":"B","failed_count":1}""").withIndex()) {
                server.nextToolResponse = response
                assertTrue(send(server).needsReview)
                YiMuMcpAPI.resetForTest()
                assertFalse(send(server).success)
                assertEquals(i + 1, server.calls.size)
                assertEquals(0, mirrors.count())
                YiMuMcpAPI.dismiss(audits.unresolved().single())
            }
        }
    }

    @Test fun contradictoryReceiptAliasesCannotReleaseTheIntentOrReplayTheWrite() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val ambiguous = listOf(
                """{"write_log_id":"W1","writeLogId":"W2","bill_id":"B"}""",
                """{"write_log_id":"W3","data":{"write_log_id":"W4","bill_id":"B"}}""",
                """{"write_log_id":"W5","bill_id":"B","remote_id":"C"}""",
            )
            for (response in ambiguous) {
                server.nextToolResponse = response
                val before = server.calls.size
                assertTrue(send(server).needsReview)
                assertFalse(send(server).success)
                assertEquals(before + 1, server.calls.size)
                assertEquals(0, mirrors.count())
                YiMuMcpAPI.dismiss(audits.unresolved().single())
            }
            server.nextToolResponse = """{"write_log_id":"W6","writeLogId":"W6","id":"log","bill_id":"B","remoteId":"B"}"""
            assertTrue(send(server).success)
            assertEquals("B", audits.find("W6")!!.remoteBillId)
        }
    }

    @Test fun failedReservationCannotSendAndFailedCommitCannotLoseReservation() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val sql = db.openHelper.writableDatabase
            fun failIf(guard: String) = sql.execSQL("""CREATE TRIGGER deny BEFORE INSERT ON mcp_write_audit
                WHEN $guard BEGIN SELECT RAISE(ABORT,'disk full'); END""")
            failIf("1")
            assertFalse(send(server).success)
            assertTrue(server.calls.isEmpty())
            sql.execSQL("DROP TRIGGER deny")
            failIf("NEW.writeLogId NOT LIKE 'local-review:%'")
            assertTrue(send(server).needsReview)
            sql.execSQL("DROP TRIGGER deny")
            assertEquals(1, audits.unresolved().size)
            assertTrue(send(server).needsReview)
            assertEquals(1, server.calls.size)
            assertEquals(0, mirrors.count())
        }
    }

    @Test fun failedFirstRefundDeleteRetainsRealStepUntilManualReview() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val cfg = server.config().copy(refundStrategy = "strategy_a")
            cfg.seedBinding()
            val original = ExternalBillModel(source = "yimu_mcp", remoteId = "O1", money = 100.0,
                type = "expense", time = now - 3000)
            mirrors.insert(original)
            server.refundOrigin = original
            val refund = sample.copy(type = BillType.IncomeRefund, extendData = "O1")
            server.nextToolResponse = "{"
            assertFalse(YiMuMcpAPI.executeRefund(refund, cfg).success)
            val match = db.refundMatchDao().byLocalBill(61).single()
            assertEquals(listOf(audits.unresolved().single().writeLogId), match.auditIds())
            assertTrue(db.refundMatchDao().hasUnfinishedRefund("O1"))
            assertFalse(YiMuMcpAPI.executeRefund(refund, cfg).success)
            assertEquals(listOf("query_bills", "delete_bill"), server.calls.map { it.first })
        }
    }

    @Test fun probingNeverAdoptsAnotherLedgerEvenWithMatchingIds() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { a -> FakeYiMuMcpServer().use { b ->
            val first = send(a)
            val original = audits.list().single()
            assertTrue(original.boundTo(a.config().bindingLabel()))
            val client = YiMuConnection.client(a.config())
            YiMuMcpAPI.probe(b.config())
            assertSame(client, YiMuConnection.client(a.config()))
            assertEquals(1, mirrors.count())
            assertFalse(send(b, sample.copy(money = 20.0)).success)
            assertTrue(runCatching { YiMuMcpAPI.undo(b.config(), first.writeLogId) }.isFailure)
            assertTrue(runCatching { YiMuMcpAPI.deleteRemoteBill(b.config(), 61, first.writeLogId) }.isFailure)
            YiMuMcpAPI.confirmBinding(b.config())
            assertEquals(0, mirrors.count())
            assertFalse(send(b).success)
            assertTrue(b.calls.isEmpty())
            val second = send(b, sample.copy(id = 72))
            assertEquals(first.writeLogId, second.writeLogId)
            assertTrue(runCatching { YiMuMcpAPI.undo(b.config(), original) }.isFailure)
            assertTrue(runCatching { YiMuMcpAPI.undo(b.config(), first.writeLogId) }.isFailure)
            assertTrue(runCatching { YiMuMcpClient(b.config()).undoWrite(first.writeLogId) }.isFailure)
            assertEquals(1, b.calls.size)
            YiMuMcpAPI.undo(b.config(), audits.byLocalBill(72).single())
            assertFalse(audits.byLocalBill(61).single().undone)
            assertEquals(1, b.calls.count { it.first == "undo_write" })
        } }
    }

    @Test fun oldUnboundDatabaseNeedsExplicitIsolationAndNeverClaimsOldLog() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            audits.insert(McpWriteAuditModel(action = "add_bill", writeLogId = "L1", remoteBillId = "R1", localBillId = 61))
            mirrors.insert(ExternalBillModel(source = "yimu_mcp", remoteId = "R1"))
            assertFalse(send(server).success)
            YiMuMcpAPI.confirmBinding(server.config())
            assertEquals(0, mirrors.count())
            assertFalse(send(server).success)
            assertTrue(runCatching { YiMuMcpAPI.undo(server.config(), "L1") }.isFailure)
            assertTrue(server.calls.isEmpty())
            YiMuMcpAPI.dismiss(audits.list().single())
            assertTrue(send(server).success)
        }
    }

    @Test fun ambiguousNotFoundCannotUnlinkAndTwoExplicitReasonsCan() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val first = send(server)
            val changed = sample.copy(money = 30.0)
            server.nextToolResponse = """{"success":false,"message":"not found"}"""
            assertFalse(send(server, changed).remoteMissing)
            assertNotNull(mirrors.find("yimu_mcp", first.remoteId))
            server.nextToolResponse = """{"success":false,"message":"bill not found","error":"原账单已删除"}"""
            assertTrue(send(server, changed).remoteMissing)
            assertNull(mirrors.find("yimu_mcp", first.remoteId))
            assertEquals(1, server.calls.count { it.first == "add_bill" })
        }
    }

    @Test fun aContradictorySourceCannotAuthorizeRemoteEditOrDeletion() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val cfg = server.config()
            var extra = ""
            server.respond = { tool, _ ->
                if (tool == "query_bills") """{"bills":[{"remoteId":"RA","time":$now,"type":"expense",
                    "money":"10","book_name":"主账","account":{"name":"卡"},"tags":["甲","乙"]$extra}]}""" else null
            }
            val page = YiMuLedgerReader(cfg).listGrouped()
            val bill = page.groups.single().bills.single()
            val ref = page.remoteLinks.getValue(bill.id)
            suspend fun edit() = YiMuMcpAPI.updateRemoteOnlyBill(cfg, "RA", bill.copy(money = 13.0), ref.initialTags, ref)
            extra = ""","amount":10,"bill_id":"RB""""
            assertTrue(runCatching { edit() }.isFailure)
            extra = ""","book":"另一账本""""
            assertTrue(runCatching { YiMuMcpAPI.deleteRemoteOnlyBill(cfg, "RA", ref) }.isFailure)
            assertTrue(server.calls.all { it.first == "query_bills" })
            assertTrue(audits.list().isEmpty())
            assertEquals(0, mirrors.count())
            extra = ""","amount":"10.00","bill_id":"RA","from_account":"卡","book":"主账","remark":null"""
            edit()
            assertEquals(listOf("update_bill"), server.calls.map { it.first }.filterNot { it == "query_bills" })
        }
    }

    @Test fun decimalFlagsAreVisibleExcludedFromTotalsAndComparedBeforeAnyMutation() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val cfg = server.config()
            val initial = """"is_excluded":"1.00","is_reimburse":1.0"""
            var exact = ""
            server.respond = { tool, query ->
                if (tool == "query_bills") {
                    val flags = if (query.has("ids")) exact else initial
                    """{"bills":[{"bill_id":"RA","amount":10,"type":"expense","time":$now,$flags}]}"""
                } else null
            }
            val page = YiMuLedgerReader(cfg).listGrouped()
            val bill = page.groups.single().bills.single()
            val ref = page.remoteLinks.getValue(bill.id)
            val snapshot = checkNotNull(ref.remoteSnapshot)
            assertTrue(snapshot.isExcluded && snapshot.isReimburse)
            assertEquals(BillInfoModel.FLAG_NOT_COUNT, bill.flag)
            assertEquals(0.0, CacheTotals(listOf(CachedBill(snapshot, null))).monthly().getValue("expense"), 0.0)
            suspend fun edit() = YiMuMcpAPI.updateRemoteOnlyBill(cfg, "RA", bill.copy(money = 13.0), ref.initialTags, ref)
            suspend fun delete() = YiMuMcpAPI.deleteRemoteOnlyBill(cfg, "RA", ref)
            for (changed in listOf(
                """"excluded":false,"reimburse":true""",
                """"isExcluded":"1.0","is_reimburse":0.0""",
                """"is_excluded":1,"excluded":0,"reimburse":true""",
                """"excluded":"是","is_reimburse":[1]""",
            )) {
                exact = changed
                assertTrue(runCatching { edit() }.isFailure)
                assertTrue(runCatching { delete() }.isFailure)
            }
            assertTrue(server.calls.all { it.first == "query_bills" })
            assertTrue(audits.list().isEmpty())
            assertEquals(0, mirrors.count())
            exact = """"is_excluded":true,"excluded":1.0,"isExcluded":"是","reimburse":1,"is_reimburse":"1.00""""
            edit()
            assertEquals("RA", server.last("update_bill").str("id"))
        }
    }

    @Test fun equivalentBooleanFlagsPermitDeletionAndZeroStillCounts() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val cfg = server.config()
            server.respond = { tool, query ->
                val flags = if (query.has("ids")) """"isExcluded":"否","reimburse":true"""
                    else """"is_excluded":0.00,"is_reimburse":"1.0""""
                if (tool == "query_bills") """{"bills":[{"id":"B","amount":12,"type":"expense","time":$now,$flags}]}"""
                else null
            }
            val ref = YiMuLedgerReader(cfg).listGrouped().remoteLinks.values.single()
            val snapshot = checkNotNull(ref.remoteSnapshot)
            assertTrue(!snapshot.isExcluded && snapshot.isReimburse)
            assertEquals(12.0, CacheTotals(listOf(CachedBill(snapshot, null))).monthly().getValue("expense"), 0.0)
            YiMuMcpAPI.deleteRemoteOnlyBill(cfg, "B", ref)
            assertEquals("B", server.last("delete_bill").str("id"))
        }
    }

    @Test fun independentEditsCheckOriginalInsideLockAndOnlyPatchChangedFields() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val cfg = server.config()
            var amount = 100.0
            server.respond = { name, args ->
                if (name == "query_bills") """{"bills":[{"bill_id":"R0","time":$now,"type":"expense","amount":$amount,"category":"食品"}]}"""
                else { amount = args.number("amount"); null }
            }
            val page = YiMuLedgerReader(cfg).listGrouped()
            val before = page.groups.single().bills.single()
            val ref = page.remoteLinks.getValue(before.id)
            val results = listOf(22.0, 31.0).map { value -> async(Dispatchers.IO) {
                runCatching { YiMuMcpAPI.updateRemoteOnlyBill(cfg, "R0", before.copy(money = value), emptyList(), ref) }
            } }.awaitAll()
            assertEquals(1, results.count { it.isSuccess })
            assertEquals(1, server.calls.count { it.first == "update_bill" })
            assertEquals(setOf("id", "amount"), server.last("update_bill").keySet())
            assertEquals(amount, mirrors.find("yimu_mcp", "R0")!!.money, 0.0)
            assertTrue(runCatching { YiMuMcpAPI.deleteRemoteOnlyBill(cfg, "R0", ref) }.isFailure)
            assertTrue(runCatching { YiMuMcpAPI.updateRemoteOnlyBill(cfg, "R0", before, emptyList()) }.isFailure)
        }
    }

    @Test fun requestIdsAndShorterNumericReceiptIdsAreNotBodyEchoes() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            server.nextToolResponse = """{"write_log_id":"12345","bill_id":"2026"}"""
            val source = sample.copy(remark = "order-202612345", flag = BillInfoModel.FLAG_NOT_COUNT)
            assertTrue(send(server, source).success)
            assertTrue(server.last("add_bill").flag("is_excluded"))
            assertTrue(send(server, source.copy(remark = "2026")).success)
            assertEquals("2026", server.last("update_bill").str("id"))
        }
    }

    @Test fun unsupportedTransferBookIsNeverStoredAndExplicitBookWins() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            suspend fun transfer() = client.addTransfer("甲", "乙", 4.0, 0.0, now, "", bookName = "工作")
            val first = transfer()
            assertTrue(mirrors.find("yimu_mcp", first.remoteId)!!.bookName.isBlank())
            server.nextToolResponse = """{"write_log_id":"L2","bill_id":"R2","after":{"book":"家庭"}}"""
            assertEquals("家庭", mirrors.find("yimu_mcp", transfer().remoteId)!!.bookName)
        }
    }

    private fun MockWebServer.handshake(id: Int) {
        enqueue(MockResponse().setHeader("Mcp-Session-Id", "session-$id").setBody("""{"jsonrpc":"2.0","id":$id,"result":{}}"""))
        enqueue(MockResponse().setResponseCode(202))
    }

    @Test fun expiredReadReinitializesOnceAndExpiredWriteIsNotReplayed() = runBlocking<Unit> {
        MockWebServer().use { server ->
            val http = McpHttpClient(server.url("/").toString(), "fake")
            server.handshake(1)
            server.enqueue(MockResponse().setResponseCode(404))
            server.handshake(3)
            server.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":4,"result":{}}"""))
            http.ping()
            assertEquals(6, server.requestCount)
            server.enqueue(MockResponse().setResponseCode(404))
            val err = runCatching { YiMuMcpClient(http).deleteBill("D") }.exceptionOrNull() as McpException
            assertEquals(404, err.httpCode)
            assertEquals(7, server.requestCount)
            assertEquals("D", audits.unresolved().single().remoteBillId)
            server.handshake(6)
            server.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":7,"result":{}}"""))
            http.ping()
            assertEquals(10, server.requestCount)
        }
    }

    @Test fun cancellationAfterSendPreservesIntentEvenWhenClientIsRecreated() = runBlocking<Unit> {
        MockWebServer().use { server ->
            val cfg = YiMuMcpConfig(server.url("/").toString(), "fake", enabled = true)
            server.handshake(1)
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val call = launch(Dispatchers.IO) { YiMuMcpClient(cfg).deleteBill("D") }
            repeat(3) { assertNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
            assertEquals("D", audits.unresolved().single().remoteBillId)
            withTimeout(2000) { call.cancelAndJoin() }
            server.handshake(1)
            assertTrue(runCatching { YiMuMcpClient(cfg).deleteBill("D") }.isFailure)
            assertEquals(5, server.requestCount)
        }
    }

    @Test fun editorAlsoDetectsAnotherSaveWhenAReplicaStillReturnsTheOldVersion() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val cfg = server.config()
            server.respond = { name, _ ->
                if (name == "query_bills") """{"bills":[{"bill_id":"E","time":$now,"type":"expense","amount":100,"category":"食品"}]}""" else null
            }
            val view = YiMuLedgerReader(cfg).listGrouped()
            val bill = view.groups.single().bills.single()
            val ref = view.remoteLinks.getValue(bill.id)
            suspend fun edit(amount: Double) =
                YiMuMcpAPI.updateRemoteOnlyBill(cfg, "E", bill.copy(money = amount), emptyList(), ref)
            edit(33.0)
            assertTrue(runCatching { edit(56.0) }.isFailure)
            assertEquals(1, server.calls.count { it.first == "update_bill" })
            assertEquals(33.0, mirrors.find("yimu_mcp", "E")!!.money, 0.0)
        }
    }

    @Test fun reusedLogIdCannotMergeUnrelatedReceiptsAndBlockedIntentSurvives() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val first = send(server)
            val lowLevel = YiMuMcpClient(server.config())
            assertTrue(runCatching { lowLevel.addBill(BillInput("expense", 20.0, now, "食品"), 61) }.isFailure)
            server.nextToolResponse = """{"write_log_id":"${first.writeLogId}","bill_id":"second"}"""
            assertTrue(send(server, sample.copy(id = 72)).needsReview)
            assertEquals(61L, audits.forWrite(first.writeLogId).single().localBillId)
            assertEquals(72L, audits.unresolved().single().localBillId)
            assertNull(mirrors.find("yimu_mcp", "second"))
            assertEquals(2, server.calls.size)
        }
    }

    @Test fun portableSnapshotKeepsOnlyRollbackFieldsAndLegacyLossRequiresFreshTags() = runBlocking<Unit> {
        val old = """{"amount":3.5,"tags":["旧"],"account":"私有账户","remark":"私有备注","user":"未识别字段"}"""
        val sealed = AuditSnapshot.seal(old, "L", "B", true, setOf("account", "remark"))
        assertFalse("私有" in sealed || "未识别字段" in sealed)
        assertTrue("\"version\":2" in sealed)
        YiMuMcpAPI.resetForTest()
        val before = AuditSnapshot.open(sealed, "L", "B", true)!!
        assertEquals(3.5, before.number("amount"), 0.0)
        assertTrue(before.flag("clearRemark") && before.flag("clearAccount"))
        assertNull(AuditSnapshot.open(sealed, "L", "other", true))
        assertEquals(listOf("旧"), AuditSnapshot.open(old, "L", "B", false)!!.bill().tagNames())
        assertNull(AuditSnapshot.open("***:v1:invalid", "L", "B", false))
        FakeYiMuMcpServer().use { server ->
            val cfg = server.config()
            cfg.seedBinding()
            audits.insert(McpWriteAuditModel(action = "add_bill", localBillId = 61L, remoteBillId = "B", writeLogId = "L",
                summary = cfg.bindingLabel() + "|", afterJson = "***:v1:invalid"))
            server.respond = { name, _ ->
                when (name) {
                    "query_bills" -> """{"bills":[{"bill_id":"B","time":$now,"type":"expense","amount":100,"category":"食品","tags":["旧","不变"]}]}"""
                    "set_bill_tags" -> """{"write_log_id":"LT","after":{"tags":["不变","新","其他标签"]}}"""
                    else -> null
                }
            }
            YiMuMcpClient(cfg).updateLinkedBill("B", 61L,
                BillInput("expense", 100.0, now, "食品", tags = listOf("新","不变")), true)
            assertEquals(listOf("query_bills", "set_bill_tags"), server.calls.map { it.first })
            assertEquals(listOf("旧"), server.last("set_bill_tags").items("remove").map { it.asString })
            YiMuMcpAPI.resetForTest()
            YiMuMcpAPI.undo(cfg, "LT")
            assertEquals(setOf("旧","不变"), mirrors.find("yimu_mcp", "B")!!.tagNames().toSet())
        }
    }

    @Test fun officialMessageCannotOverrideTheStructuredResultAndUndoCountsMayBeBatched() = runBlocking<Unit> {
        MockWebServer().use { server ->
            val client = YiMuMcpClient(McpHttpClient(server.url("/").toString(), "fake"))
            server.handshake(1)
            server.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":2,"result":{
                "structuredContent":{"write_log_id":"L","bill_ids":["1","2"],"success_count":2},
                "content":[{"type":"text","text":"[成功]已创建两笔账单"}]}}"""))
            server.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":3,"result":{
                "structuredContent":{"undone_count":2},"content":[{"type":"text","text":"[成功]已撤销"}]}}"""))
            val input = BillInput("expense", 10.0, now, "食品")
            client.addBills(listOf(input, input.copy(amount = 30.0)))
            assertEquals(2, mirrors.count())
            client.undoWrite("L")
            assertTrue(audits.forWrite("L").all { it.undone })
            assertEquals(0, mirrors.count())
        }
    }

    @Test fun duplicateReviewClosesOnlyAfterUnambiguousAbsenceAndInvalidatesRunningReads() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val cfg = server.config()
            cfg.seedBinding()
            val id = mirrors.insert(ExternalBillModel(source = "yimu_mcp", remoteId = "D2",
                origin = "external_auto", reviewState = "duplicate_suspected"))
            server.nextToolResponse = """{"success":false,"message":"not found"}"""
            assertTrue(runCatching { YiMuMcpAPI.deleteDuplicateRemote(cfg, id) }.isFailure)
            assertNotNull(mirrors.byId(id))
            server.nextToolResponse = """{"success":false,"message":"原账单已删除"}"""
            YiMuSyncBatch.run {
                YiMuMcpAPI.deleteDuplicateRemote(cfg, id)
                assertTrue(YiMuSyncBatch.stale("D2"))
            }
            assertNull(mirrors.byId(id))
            assertTrue(audits.list().isEmpty())
        }
    }
}
