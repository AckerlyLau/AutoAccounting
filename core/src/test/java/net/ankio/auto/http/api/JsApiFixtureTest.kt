package net.ankio.auto.http.api

import kotlinx.coroutines.runBlocking
import net.ankio.test.TransferTest
import org.ezbook.server.constant.DataType
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JsApiFixtureTest : CoreTestBase() {
    @Test fun concurrentTransferNotificationsRetainTheirOriginalPayloads() = runBlocking<Unit> {
        val scenario = TransferTest()
        val expected = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val results = scenario.runTest { item ->
            val data = item.data.toString()
            expected.add(data)
            val result = JsAPI.analysis(DataType.valueOf(item.type), data, item.app, item.fromAppData)
            // 内存库未安装规则，入口应持久化原文并返回未命中。
            check(result.code == 404) { result.msg }
            result.toString()
        }
        assertEquals(3, results.size)
        assertTrue(results.toString(), results.all { it.success })
        val records = db.dataDao().load(10, 0, "", null, null, null)
        assertEquals(expected, records.map { it.data }.toSet())
    }
}
