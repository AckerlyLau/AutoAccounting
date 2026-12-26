package org.ezbook.server.ledger.yimu

import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class WriteReceiptTest : CoreTestBase() {
    private val now = System.currentTimeMillis()
    private val audits get() = db.mcpWriteAuditDao()
    private val mirrors get() = db.externalBillDao()
    private val input = BillInput("expense", 12.0, now, "食品")

    @Test fun conflictingAddsBlockLinkDeleteReplayAndFallback() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val config = server.config().copy(fallbackUri = true)
            YiMuMcpAPI.confirmBinding(config)
            val adapter = YiMuAdapter { config }
            val evidence = listOf(
                """"data":{"bill_id":"B"}""",
                """"result":{"data":{"remote_id":"B"}}""",
                """"bill":{"remoteId":"B"}""",
                """"data":{"after":{"id":"B"}}""",
                """"results":[{"success":true,"data":{"bill_id":"B"}}]""",
                """"bill_ids":["B"]""",
                """"ids":["A","B"]""",
                """"data":[{"id":"op","remoteId":"B"}]""",
                """"result":{"bills":[{"bill_id":"B"}]}""",
                """"after":{"remote_id":false}""",
                """"successes":[{"bill_id":"B","success":true}]""",
                """"after_summary":{"id":"B"}""",
                """"after_summary":"{\"bill_id\":\"B\"}"""",
                """"data":"[\"B\"]"""",
                """"result":{"successes":[{"bill":{"id":5}}]}""",
                """"payload":{"results":[{"afterSummary":{"remote_bill_ids":["B"]}}]}""",
                """"after_summary":{"successes":[{"data":{"write_log_id":"other"}}]}""",
                """"successes":[{"after_summary":{"writeLogIds":["other"]}}]""",
                """"write_log_ids":["other"]""",
                """"results":[{"content":[{"type":"text","text":"{\"bill_id\":\"B\"}"}]}]""",
                """"results":[{"id":"op","bill_id":"A","writeLogId":"other"}]""",
            )
            for ((i, extra) in evidence.withIndex()) {
                val bill = BillInfoModel(money = 12.0, type = BillType.Expend, state = BillState.Edited, time = now + i)
                bill.id = BillAPI.put(bill)
                server.nextToolResponse = """{"success":true,"bill_id":"A","write_log_id":"L$i",$extra}"""
                suspend fun send() = adapter.syncBill(bill, LedgerSyncOptions()) { error("unexpected URI") }
                val outcome = send()
                assertTrue("variant $i", !outcome.success && outcome.needsReview)
                assertNull(YiMuMcpAPI.deletableWrite(bill.id))
                assertTrue(runCatching { YiMuMcpAPI.deleteRemoteBill(config, bill.id, "L$i") }.isFailure)
                YiMuMcpAPI.resetForTest()
                assertFalse(send().success)
                assertTrue(audits.hasUnconfirmedAdd(bill.id))
                assertEquals(listOf("add_bill"), server.calls.drop(i).map { it.first })
                assertEquals(0, mirrors.count())
                val pending = audits.unresolved().single()
                assertTrue(pending.remoteBillId.isBlank())
                YiMuMcpAPI.dismiss(pending)
            }
        }
    }

    @Test fun structuredAuthorityAndFirstTextFallbackUseOnlyProtocolFields() {
        fun verify(result: JsonObject, expected: String) {
            val proof = YiMuWriteTarget.forWrite(input.params(), "add_bill")
            val rpc = args("jsonrpc" to "2.0", "id" to 1, "result" to result)
            McpJsonRpc.result(rpc, 1, proof::check)
            assertEquals(listOf(expected), proof.remoteIds)
            assertEquals("L", proof.writeLogId)
        }
        val other = args("bill_id" to "extra", "write_log_id" to "other")
        val display = args("type" to "text", "text" to other.toString())
        val same = args("write_log_id" to "L", "id" to "op", "bill_id" to "7",
            "remark" to other.toString(), "trace" to other, "metadata" to other,
            "before" to other, "message" to "[成功]已创建账单",
            "data" to args("ids" to listOf(7), "writeLogId" to "L", "id" to "op2",
                "after" to args("remoteId" to "7"), "results" to listOf(args("bill_id" to 7))))
        verify(args("structuredContent" to same, "content" to listOf(display)), "7")
        val legacy = args("write_log_id" to "L", "id" to "9")
        verify(args("content" to listOf(args("type" to "text", "text" to legacy.toString()), display)), "9")
        verify(args("writeLogId" to "L", "result" to args("bill" to args("id" to 1))), "1")
    }

    @Test fun batchKeepsPositionAndRejectsContradictoryOrMalformedRows() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val inputs = listOf(input, input.copy(amount = 25.0))
            val extra = listOf(
                """"ids":["b","a"]""",
                """"data":{"remoteIds":["a","x"]}""",
                """"results":[{"bill_id":"a"},{"remoteId":"b","remote_id":"x"}]""",
                """"results":[{"bill_id":"a"},{"data":{"bill":{"id":"x"}}}]""",
                """"results":[{"bill_id":"a"},{"writeLogId":"different","bill_id":"b"}]""",
                """"results":[{"bill_id":"x","success":true},{"success":false,"message":"拒绝"}]""",
                """"bill_id":"x"""",
                """"bills":[{"id":"a"},false]""",
                """"successes":[{"bill_id":"b"},{"bill_id":"a"}]""",
                """"successes":[{"bill_id":"a"}]""",
                """"after_summary":{"bills":[{"id":"a"},{"id":"wrong"}]}""",
                """"results":[{},{"successes":[{"bill_id":"a"}]}]""",
            )
            for ((i, fields) in extra.withIndex()) {
                server.nextToolResponse = """{"success":true,"write_log_id":"W$i","bill_ids":["a","b"],$fields}"""
                repeat(2) {
                    val failure = runCatching { client.addBills(inputs, 21) }.exceptionOrNull()
                    assertTrue("variant $i", failure is McpException && failure.uncertainWrite)
                }
                assertEquals(i + 1, server.calls.size)
                assertTrue(audits.hasUnconfirmedAdd(21))
                assertEquals(0, mirrors.count())
                YiMuMcpAPI.dismiss(audits.unresolved().single())
            }
            server.nextToolResponse = """{"write_log_id":"W","ids":["b","a"],"data":{"bill_ids":["b","a"],
                "successes":[{"bill_id":"b"},{"data":{"bill":{"id":"a"}}}],
                "after_summary":[{"id":"b"},{"remoteId":"a"}],
                "results":[{"data":{"bill_id":"b"}},{"success":true,"id":"op","remoteId":"a"}],
                "bills":[{"id":"b"},{"id":"a"}]}}"""
            assertEquals(listOf("b", "a"), client.addBills(inputs, 21).remoteIds)
            assertEquals(12.0, mirrors.find("yimu_mcp", "b")!!.money, 0.0)
            assertEquals(25.0, mirrors.find("yimu_mcp", "a")!!.money, 0.0)
        }
    }

    @Test fun summaryAndSuccessDetailsCanCheckButNeverSupplyTargetsOrUndoHandles() {
        fun read(vararg fields: Pair<String, Any>) = YiMuWriteTarget.forWrite(input.params(), "add_bill").apply {
            check(args(*fields))
        }
        val check = args("bill_id" to 7, "write_log_id" to "W")
        val details = listOf(args("id" to "operation", "after_summary" to check.toString()))
        val witness = read("success" to true, "successes" to details, "afterSummary" to check)
        assertTrue(witness.writeLogId.isBlank() && witness.remoteIds.isEmpty())
        assertTrue(read("bill_id" to "7", "successes" to details).writeLogId.isBlank())
        assertTrue(read("write_log_id" to "W", "after_summary" to check).remoteIds.isEmpty())
        val confirmed = read("successes" to details, "after_summary" to check, "writeLogId" to "W", "id" to "7")
        assertEquals(listOf("7"), confirmed.remoteIds)
        assertEquals("W", confirmed.writeLogId)
        for (field in listOf("successes" to details, "afterSummary" to check)) {
            assertTrue(runCatching { read("id" to 8, field) }.isFailure)
        }
    }

    @Test fun emptySuccessDetailsPreserveExplicitRejectionAndPlainTextCannotSupplyAnId() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            server.nextToolResponse = """{"success":false,"message":"拒绝写入","successes":[]}"""
            val refusal = runCatching { client.addBill(input, 17) }.exceptionOrNull()
            assertTrue(refusal is McpException && !refusal.uncertainWrite)
            assertTrue(audits.list().isEmpty())
            server.nextToolResponse = """{"write_log_id":"L","id":"op","data":"[7]",
                "successes":["已保存",{"id":"operation","remark":{"bill_id":"other"}}],
                "before_summary":{"bill_id":"other"},"after_summary":["A","B"]}"""
            assertEquals("7", client.addBill(input, 17).remoteId)
            assertEquals(listOf("add_bill", "add_bill"), server.calls.map { it.first })
        }
    }

    @Test fun partialSuccessChecksOnlyTheSuccessfulRequestPositionsBeforeKeepingTheBatchHandle() =
        runBlocking<Unit> {
            FakeYiMuMcpServer().use { server ->
                val client = YiMuMcpClient(server.config())
                suspend fun partial(id: String) {
                    server.nextToolResponse = """{"success":true,"write_log_id":"W","bill_ids":["A","B"],
                        "successes":[{"bill_id":"$id"}],
                        "results":[{"success":false,"message":"拒绝写入"},{"success":true,"bill_id":"B"}]}"""
                    assertTrue(runCatching { client.addBills(listOf(input, input), 33) }.isFailure)
                    assertEquals(0, mirrors.count())
                    assertTrue(audits.hasUnconfirmedAdd(33))
                }
                partial("A")
                assertTrue(audits.forWrite("W").isEmpty())
                YiMuMcpAPI.dismiss(audits.unresolved().single())
                partial("B")
                assertTrue(audits.unresolved().isEmpty())
                assertTrue(audits.forWrite("W").single().remoteBillId.isBlank())
                client.undoWrite("W")
                assertFalse(audits.hasUnconfirmedAdd(33))
                assertEquals(listOf("add_bills", "add_bills", "undo_write"), server.calls.map { it.first })
            }
        }

    @Test fun conflictingUndoDetailsCannotClearAnExistingLink() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val first = client.addBill(input, 41)
            server.nextToolResponse = """{"undone":1,"successes":[{"bill_id":"other"}]}"""
            repeat(2) { assertTrue(runCatching { client.undoWrite(first.writeLogId) }.isFailure) }
            assertFalse(audits.forWrite(first.writeLogId).single().undone)
            assertEquals("undo_write", audits.unresolved().single().action)
            assertEquals(1, mirrors.count())
            assertEquals(listOf("add_bill", "undo_write"), server.calls.map { it.first })
        }
    }

    @Test fun transferConflictCannotAuthorizeAnUnrelatedBill() =
        transferConflict(""""data":{"bill_ids":["B"]}""")

    @Test fun transferSuccessRowCannotPointAtADifferentBill() =
        transferConflict(""""successes":[{"remoteId":"B"}]""")

    private fun transferConflict(fields: String) = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val adapter = YiMuAdapter { server.config() }
            val bill = BillInfoModel(id = 27, money = 12.0, type = BillType.Transfer, time = now,
                state = BillState.Edited, accountNameFrom = "甲", accountNameTo = "乙")
            server.nextToolResponse = """{"write_log_id":"W","remote_id":"A",$fields}"""
            repeat(2) {
                assertFalse(adapter.syncBill(bill, LedgerSyncOptions()) { error("unexpected URI") }.success)
            }
            assertEquals(listOf("add_transfer"), server.calls.map { it.first })
            assertEquals(1, audits.unresolved().size)
            assertNull(YiMuMcpAPI.deletableWrite(bill.id))
            assertEquals(0, mirrors.count())
        }
    }

    @Test fun equivalentFlagsSurviveEnvelopeAndBusinessDecoding() {
        val positive = listOf("true", "1", "1.00", "10e-1", "\"1.00\"", "\" Yes \"")
        val negative = listOf("false", "0", "-0.00", "0e+1", "\"0.00\"", "\" No \"")
        for ((yes, no) in positive.zip(negative)) {
            val reply = McpJsonRpc.parse("""{"jsonrpc":"2.0","id":2,"result":{"isError":$no,
                "structuredContent":{"bill_id":"A","write_log_id":"L","ok":$yes,"error":$no,
                "data":{"is_error":$no,"refused":$no,"success":$yes,"failed":$no,
                    "unconfirmed":$no,"pending":$no,"needs_review":$no,"added":$yes,
                    "addedCount":1.00,"failed_count":"0e+1","successes":[{"bill_id":"A","is-error":$no}]},
                "before":{"refused":true},"after_summary":{"bill_id":"A","isError":true},
                "metadata":{"failed":1},"remark":"拒绝写入"}}}""")
            val proof = YiMuWriteTarget.forWrite(input.params(), "add_bill")
            val selected = McpJsonRpc.result(reply, 2, proof::check)
            assertEquals("A", McpJsonRpc.toolData(selected).str("bill_id"))
            assertEquals(listOf("A"), proof.remoteIds)
            assertEquals("L", proof.writeLogId)
        }
    }

    @Test fun onlyConsistentExplicitRefusalsReleaseTheIntent() {
        fun failure(body: String): McpException {
            val reply = McpJsonRpc.parse(body)
            val verify = YiMuWriteTarget.verifier(input.params(), "add_bill")
            return runCatching { verify(reply) }.exceptionOrNull() as McpException
        }
        // 未报错与成功不同。数字字符串的零也不能当作未知错误正文。
        for (body in listOf(
            """{"isError":false,"refused":" 1e0 ","error":"0.00"}""",
            """{"success":"0e-2","message":"拒绝写入","failed":"no"}""",
            """{"is_error":1.00,"isError":"yes","message":"拒绝写入"}""",
            """{"isError":false,"error":"permission denied"}""",
            """{"refused":true,"error":false,"message":"拒绝写入"}""",
        )) assertFalse(failure(body).uncertainWrite)
        for (fields in listOf(
            """"refused":1e-400""", """"refused":2""", """"is_error":{}""",
            """"isError":false,"is_error":1.00""", """"success":true,"ok":0.00""",
            """"failed":null""", "\"failed\":\"\"", """"success":null""", """"isError":"unknown"""", """"status":"unknown"""",
            """"unconfirmed":"1e-400"""", """"pending":1.00""", """"errorCount":1e-400""",
            """"committed":1.00000000000000000001""", """"added":0.999999999999999999999""",
        )) assertTrue(fields, failure("""{"message":"拒绝写入","refused":true,"data":{$fields}}""").uncertainWrite)
        assertTrue(failure("""{"isError":1.00}""").uncertainWrite)
        assertTrue(failure("""{"error":"confirmation timed out"}""").uncertainWrite)
    }

    @Test fun batchAndUndoRequireExactCountsAndPrimaryConfirmation() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val bills = listOf(input, input.copy(amount = 10.0))
            server.nextToolResponse = """{"write_log_id":"L","ids":["A","B"],"added_count":2.00000000000000001}"""
            assertTrue(runCatching { client.addBills(bills, 18) }.isFailure)
            assertNull(audits.find("L"))
            assertEquals(0, mirrors.count())
            YiMuMcpAPI.dismiss(audits.unresolved().single())
            server.nextToolResponse = """{"write_log_id":"L","ids":["A","B"],"added_count":"20e-1",
                "success_count":2.00,"results":[{"success":"yes"},{"success":1.00}]}"""
            assertEquals(listOf("A", "B"), client.addBills(bills, 18).remoteIds)
            for (reply in listOf(
                """{"undone":1,"refused":1.00}""",
                """{"undone_count":1.00000000000000001}""",
                """{"error":0e+1,"successes":[{"undone":1}]}""",
                """{"isError":false,"after_summary":{"undone":true}}""",
            )) {
                server.nextToolResponse = reply
                repeat(2) { assertTrue(runCatching { client.undoWrite("L") }.isFailure) }
                assertEquals(2, mirrors.count())
                assertTrue(audits.forWrite("L").none { it.undone })
                val pending = audits.unresolved()
                assertEquals(setOf("A", "B"), pending.map { it.remoteBillId }.toSet())
                YiMuMcpAPI.dismiss(pending.first())
            }
            server.nextToolResponse = """{"undoneCount":"10e-1","isError":"0e0","error":0.00}"""
            client.undoWrite("L")
            assertTrue(audits.forWrite("L").all { it.undone })
            assertEquals(0, mirrors.count())
            assertEquals(5, server.calls.count { it.first == "undo_write" })
        }
    }
}
