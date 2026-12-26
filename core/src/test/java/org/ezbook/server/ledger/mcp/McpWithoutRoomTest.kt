package org.ezbook.server.ledger.mcp

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class McpWithoutRoomTest {
    @Test fun loggingDoesNotRequireAndroidOrAnInitializedDatabase() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":1,"result":{}}"""))
            server.enqueue(MockResponse().setResponseCode(202))
            server.enqueue(MockResponse().setBody("""{"jsonrpc":"2.0","id":2,"result":{}}"""))
            server.enqueue(MockResponse().setResponseCode(500))
            val client = McpHttpClient(server.url("/mcp").toString(), "test-only")
            client.ping()
            val error = runCatching { client.ping() }.exceptionOrNull()
            assertEquals("http_500", (error as McpException).reason)
            assertEquals(4, server.requestCount)
            val init = JsonParser.parseString(server.takeRequest().body.readUtf8()).asJsonObject
            assertEquals("BillBeacon", init.getAsJsonObject("params").getAsJsonObject("clientInfo")["name"].asString)
        }
    }
}
