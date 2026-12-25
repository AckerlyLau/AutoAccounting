package net.ankio.auto.http

import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.DatabaseAPI
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** 在回环地址上验证请求方法、请求头、请求体与错误映射 */
class RequestsUtilsTest {
    private val server = MockWebServer()
    private val base get() = server.url("/").toString().trimEnd('/')

    @Before fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.encodedPath) {
                "/local" -> MockResponse().setBody("""{"code":200,"data":"ok"}""")
                "/stream" -> MockResponse().setBody("data: hello\n\ndata: [DONE]\n\n")
                "/fail" -> MockResponse().setResponseCode(500).setBody("boom")
                "/empty-fail" -> MockResponse().setResponseCode(404)
                else -> MockResponse().setBody("ok:${request.method}")
            }
        }
        server.start()
    }

    @After fun stop() = runCatching { server.shutdown() }.let { }

    private fun client() = RequestsUtils().noProxy().apply { addHeader("Authorize", "k") }

    @Test fun localRequestsIncludeTheCurrentTokenAndFailClosedWhenStartupFails() = runBlocking {
        val oldUrl = LocalNetwork.baseUrl
        val oldToken = LocalNetwork.authToken
        val oldHook = LocalNetwork.beforeRequest
        try {
            LocalNetwork.baseUrl = base
            LocalNetwork.authToken = "process-token"
            LocalNetwork.beforeRequest = null
            assertEquals("ok", LocalNetwork.get<String>("local").getOrThrow().data)
            assertEquals("ok", LocalNetwork.post<String>("local", "{}").getOrThrow().data)
            val events = mutableListOf<Pair<String, String>>()
            LocalNetwork.postStream("stream", "{}") { event, data -> events += event to data }
            repeat(3) { assertEquals("process-token", server.takeRequest().getHeader("Authorize")) }

            LocalNetwork.authToken = "next-token"
            LocalNetwork.postStream("stream", "{}") { event, data -> events += event to data }
            assertEquals("next-token", server.takeRequest().getHeader("Authorize"))
            assertEquals(listOf("message" to "hello", "message" to "hello"), events)

            LocalNetwork.beforeRequest = { error("unavailable") }
            assertTrue(LocalNetwork.get<String>("local").isFailure)
            assertTrue(LocalNetwork.post<String>("local", "{}").isFailure)
            LocalNetwork.postStream("stream", "{}") { event, data -> events += event to data }
            assertEquals("error" to "unavailable", events.last())
            assertEquals(4, server.requestCount)
        } finally {
            LocalNetwork.beforeRequest = oldHook
            LocalNetwork.baseUrl = oldUrl
            LocalNetwork.authToken = oldToken
        }
    }

    @Test fun databaseFileRequestsUseTheLocalToken() = runBlocking {
        val file = File.createTempFile("database", ".db")
        val oldUrl = LocalNetwork.baseUrl
        val oldToken = LocalNetwork.authToken
        try {
            LocalNetwork.baseUrl = base
            LocalNetwork.authToken = "db-token"
            assertTrue(DatabaseAPI.export(file))
            assertEquals("ok:GET", file.readText())
            assertTrue(DatabaseAPI.import(file))
            for (path in listOf("/db/export", "/db/import")) {
                val request = server.takeRequest()
                assertEquals(path, request.path)
                assertEquals("db-token", request.getHeader("Authorize"))
            }
        } finally {
            LocalNetwork.baseUrl = oldUrl
            LocalNetwork.authToken = oldToken
            file.delete()
        }
    }

    @Test fun databaseRequestsReturnFalseOnStartupFailureAndPropagateCancellation() = runBlocking {
        val file = File.createTempFile("database", ".db")
        val oldUrl = LocalNetwork.baseUrl
        val oldHook = LocalNetwork.beforeRequest
        try {
            file.writeText("original")
            LocalNetwork.baseUrl = base
            LocalNetwork.beforeRequest = { error("unavailable") }
            assertFalse(DatabaseAPI.export(file))
            assertFalse(DatabaseAPI.import(file))

            LocalNetwork.beforeRequest = { throw CancellationException("cancelled") }
            assertTrue(runCatching { DatabaseAPI.export(file) }.exceptionOrNull() is CancellationException)
            assertTrue(runCatching { DatabaseAPI.import(file) }.exceptionOrNull() is CancellationException)
            assertEquals(0, server.requestCount)
            assertEquals("original", file.readText())
        } finally {
            LocalNetwork.beforeRequest = oldHook
            LocalNetwork.baseUrl = oldUrl
            file.delete()
        }
    }

    @Test fun getWithQueryAndHeader() = runBlocking {
        assertEquals("ok:GET", client().get("$base/a", mapOf("x" to "1 2")).getOrThrow())
        val r = server.takeRequest()
        assertEquals("/a?x=1%202", r.path)
        assertEquals("k", r.getHeader("Authorize"))
        assertTrue(r.getHeader("User-Agent")!!.startsWith("AutoAccounting/"))
    }

    @Test fun jsonFormAndRawPosts() = runBlocking {
        val c = client()
        c.json("$base/j", JsonObject().apply { addProperty("m", 1) }).getOrThrow()
        c.jsonStr("$base/s", "{\"a\":2}").getOrThrow()
        c.form("$base/f", hashMapOf("k" to "v")).getOrThrow()
        val j = server.takeRequest()
        assertEquals("application/json; charset=utf-8", j.getHeader("Content-Type"))
        assertEquals("{\"m\":1}", j.body.readUtf8())
        assertEquals("{\"a\":2}", server.takeRequest().body.readUtf8())
        val f = server.takeRequest()
        assertTrue(f.getHeader("Content-Type")!!.startsWith("application/x-www-form-urlencoded"))
        assertEquals("k=v", f.body.readUtf8())
    }

    @Test fun httpErrorsCarryStatusAndBody() = runBlocking {
        val e = client().get("$base/fail").exceptionOrNull() as RequestsUtils.HttpException
        assertEquals(500, e.code)
        assertEquals("HTTP 500: boom", e.message)
        val e2 = client().delete("$base/empty-fail").exceptionOrNull() as RequestsUtils.HttpException
        assertEquals(404, e2.code)
        assertTrue(e2.message!!.startsWith("HTTP 404"))
    }

    @Test fun invalidUrlAndUnreachableAreFailures() = runBlocking {
        assertTrue(client().get("not a url").isFailure)
        val dead = base
        server.shutdown()
        assertTrue(client().get(dead).isFailure)
    }

    @Test fun webdavStyleMethodsAndFiles() = runBlocking {
        val c = client()
        val f = File.createTempFile("req", ".txt").apply { writeText("hello"); deleteOnExit() }
        assertEquals("ok:PUT", c.put("$base/p", f).getOrThrow())
        assertEquals("hello", server.takeRequest().body.readUtf8())
        c.mkcol("$base/dir").getOrThrow()
        assertEquals("MKCOL", server.takeRequest().method)
        assertEquals("ok:DELETE", c.delete("$base/d").getOrThrow())
        server.takeRequest()
        val out = File.createTempFile("req", ".out").apply { deleteOnExit() }
        c.download("$base/dl", out).getOrThrow()
        assertEquals("ok:GET", out.readText())
        server.takeRequest()
        assertEquals("ok:POST", c.upload("$base/u", f).getOrThrow())
        assertTrue(server.takeRequest().getHeader("Content-Type")!!.startsWith("multipart/form-data"))
    }

    @Test fun concurrentHeaderMutationIsSafe() = runBlocking {
        val c = client()
        val errors = java.util.concurrent.atomic.AtomicInteger()
        val threads = (0 until 8).map { t ->
            Thread {
                repeat(2000) { i ->
                    runCatching {
                        c.addHeader("H${t}_$i", "v")
                        // 并发读取（构造请求时会遍历请求头）
                        okhttp3.Request.Builder().url(base).also { b -> c.addHeader("Authorize", "k") }
                    }.onFailure { errors.incrementAndGet() }
                }
            }
        }
        val reader = Thread { repeat(50) { runCatching { runBlocking { c.get("$base/r") } }.onFailure { errors.incrementAndGet() } } }
        threads.forEach { it.start() }; reader.start()
        threads.forEach { it.join() }; reader.join()
        assertEquals(0, errors.get())
    }
}
