package org.ezbook.server.ledger.yimu

import org.junit.Assert.*
import org.junit.Test

class YiMuMcpConfigParserTest {
    @Test fun importsStudioCursorClaudeAndRemoteArgsWithoutMixingServers() {
        val direct = """{"url":"http://localhost:8067/mcp","headers":{"Authorization":"Bearer alpha.b_c-3"}}"""
        val command = """{"command":"npx","args":["-y","mcp-remote","http://localhost:8067/mcp","--header","Authorization: Bearer alpha.b_c-3"]}"""
        listOf(
            direct, """{"mcpServers":{"yimu":$direct}}""",
            """{"mcpServers":{"remote":$command}}""",
            """{"endpoint":"http://localhost:8067/mcp","token":"alpha.b_c-3"}""",
            "地址 http://localhost:8067/mcp\nAuthorization: Bearer alpha.b_c-3",
            "npx mcp-remote http://localhost:8067/mcp --header 'Authorization: Bearer alpha.b_c-3'",
        ).forEach {
            val cfg = YiMuMcpConfigParser.parse(it)
            assertEquals("alpha.b_c-3", cfg.token)
            assertFalse(cfg.toString().contains(cfg.token))
            assertEquals("http://localhost:8067/mcp", cfg.endpoint)
            assertNull(cfg.suggestedLoopback)
        }
        assertTrue(runCatching {
            YiMuMcpConfigParser.parse("""{"a":{"url":"http://localhost"},"b":{"token":"secret"}}""")
        }.isFailure)
    }

    @Test fun recognizesOnlyPrivateNetworkRangesAndPreservesPort() {
        listOf("192.168.1.7", "10.101.0.7", "172.16.2.3", "172.31.255.254").forEach {
            val cfg = YiMuMcpConfigParser.parse("http://$it:9999/mcp\ntoken=any")
            assertEquals("http://127.0.0.1:9999/mcp", cfg.suggestedLoopback)
        }
        listOf("1.2.3.4", "172.32.0.1", "172.15.0.1", "www.example.com", "bad:pass@localhost").forEach {
            val error = runCatching { YiMuMcpConfigParser.parse("http://$it:8067/mcp\ntoken=secret") }.exceptionOrNull()
            assertNotNull(error)
            assertFalse(error!!.stackTraceToString().contains("secret"))
        }
    }
}
