package org.ezbook.server.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.ezbook.server.testing.CoreTestBase
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class AgentModelLimitsTest : CoreTestBase() {
    private val server = MockWebServer()
    private val key = "synthetic-agent-key"

    @Before fun start() = server.start()
    @After fun close() = server.shutdown()

    private fun client(model: String, provider: String = "openai", path: String = "/compat/v1/chat/completions") =
        AgentLlmClient(AgentProfile(provider, server.url(path).toString(), key, model))

    private fun next() = requireNotNull(server.takeRequest(3, TimeUnit.SECONDS))

    @Test fun sharedAndCustomOptionsUseTheSameBudget() = runBlocking {
        val defaults = AgentProfileResolver.resolve()
        assertEquals(128_000, defaults.contextLength)
        assertEquals(8192, defaults.maxOutputReserve)
        assertEquals(85, defaults.compactThreshold)
        assertEquals(101_836, defaults.compactTriggerTokens)
        for (custom in listOf(true, false)) {
            val profile = AgentProfileResolver.resolve(AgentOptions(custom, contextLength = 4096,
                maxOutputTokens = 0, compactThreshold = 50))
            assertEquals(1024, profile.maxOutputReserve)
            assertEquals(1536, profile.compactTriggerTokens)
        }
        assertEquals(1024, compactTriggerTokens(4096, 4095, 95))
        assertEquals(1_899_999, compactTriggerTokens(2_000_000, 1, 95))
        for (invalid in listOf(-1, 4096, 9999)) {
            val profile = AgentProfile("custom", "", "", "", contextLength = 4096, maxOutputTokens = invalid)
            assertEquals(1024, profile.maxOutputReserve)
            assertFalse(profile.request(emptyList(), true).has("max_tokens"))
        }
    }

    @Test fun namespacedModelFallsBackToTheMatchingListEntry() = runBlocking {
        val name = "org/model:fast"
        val api = client(name)
        server.enqueue(MockResponse().setBody("""{"id":"org/model:fast"}"""))
        server.enqueue(MockResponse().setBody("""{"data":[
            {"id":"org/model","context_length":8192},
            {"id":"org/model:fast","top_provider":{"context_length":64000,"max_completion_tokens":22000}}
        ]}"""))
        assertEquals(ModelLimitsResult(64_000, 16_000, LimitsSource.API), api.fetchModelLimits())
        for (path in listOf("/compat/v1/models/$name", "/compat/v1/models")) {
            val req = next()
            assertEquals("GET", req.method)
            assertEquals(path, req.path)
            assertEquals("Bearer $key", req.getHeader("Authorization"))
            assertNull(req.getHeader("x-goog-api-key"))
            assertEquals(0L, req.bodySize)
        }
    }

    @Test fun allCompatibleLengthsTakePrecedenceOverEstimates() = runBlocking {
        val api = client("gpt-4o")
        for (field in listOf("context_length", "max_context_length", "max_model_len", "input_token_limit", "context_window")) {
            val output = when (field) {
                "context_length" -> "max_output_tokens"
                "max_model_len" -> "max_completion_tokens"
                else -> "output_token_limit"
            }
            server.enqueue(MockResponse().setBody(obj(field to "96000", output to 4096).toString()))
            assertEquals(ModelLimitsResult(96_000, 4096, LimitsSource.API), api.fetchModelLimits())
            assertEquals("/compat/v1/models/gpt-4o", next().path)
        }
        server.enqueue(MockResponse().setBody("""{"context_length":8192,"max_output_tokens":8192}"""))
        assertEquals(ModelLimitsResult(8192, null, LimitsSource.API), api.fetchModelLimits())
    }

    @Test fun nativeModelDetailsNeverCarryTheChatSuffixOrAuthorization() = runBlocking {
        val api = client("models/gemini-2.5-flash", "Gemini", "/native/v1beta/models/old:generateContent")
        server.enqueue(MockResponse().setBody("""{"inputTokenLimit":1048576,"outputTokenLimit":65536}"""))
        assertEquals(ModelLimitsResult(1_048_576, 32_768, LimitsSource.API), api.fetchModelLimits())
        val req = next()
        assertEquals("/native/v1beta/models/gemini-2.5-flash", req.path)
        assertEquals(key, req.getHeader("x-goog-api-key"))
        assertNull(req.getHeader("Authorization"))
        assertEquals(1, server.requestCount)
    }

    @Test fun noRedirectAndNoOtherModelsLimitsWhenEndpointIsUnavailable() = runBlocking<Unit> {
        MockWebServer().use { other ->
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/unexpected")))
            server.enqueue(MockResponse().setBody("""{"data":[{"id":"gpt-4o-mini","context_length":8000}]}"""))
            assertEquals(ModelLimitsResult(128_000, null, LimitsSource.SPEC_TABLE), client("gpt-4o").fetchModelLimits())
            assertEquals(0, other.requestCount)
        }
        server.enqueue(MockResponse().setBody("""{"context_length":0,"max_output_tokens":2048}"""))
        server.enqueue(MockResponse().setBody("unrecognized response"))
        assertEquals(ModelLimitsResult(null, null, LimitsSource.NONE), client("unknown").fetchModelLimits())
    }

    @Test fun estimatesUseSpecificModelsAndTokenBoundaries() {
        val examples = mapOf("models/gemini-1.5-pro" to 2_000_000, "gemini-1.5-flash" to 1_048_576,
            "gemini-2.0-flash" to 1_048_576, "gemini-3.1-pro-preview" to 1_048_576,
            "anthropic/claude-3.5-sonnet" to 200_000, "claude-3-7-sonnet" to 200_000,
            "claude-sonnet-4-6" to 1_000_000, "openai/gpt-4.1-mini" to 1_047_576, "GPT-4o-mini" to 128_000,
            "gpt-5" to 400_000, "gpt-5.4" to 1_050_000, "gpt-5.5" to 1_050_000,
            "gpt-5.4-mini" to 400_000, "gpt-5.4-nano" to 400_000,
            "o1" to 200_000, "o3-mini" to 200_000, "o4-mini" to 200_000,
            "deepseek-ai/DeepSeek-V3" to 128_000, "deepseek-r1:7b" to 128_000,
            "deepseek-chat" to 128_000, "deepseek-reasoner" to 128_000,
            "deepseek-flash" to 1_000_000, "deepseek-v4-pro" to 1_000_000,
            "Qwen/Qwen2.5-7B-Instruct" to 32_768, "qwen3:8b" to 32_768,
            "qwen-plus" to 1_000_000, "qwen-max" to 32_768, "qwen-turbo" to 1_000_000,
            "kimi-k2.5" to 262_144, "moonshot-v1-8k" to 8192, "moonshot-v1-128k" to 128_000,
            "GLM-4-Flash" to 128_000, "glm-z1-32b-0414" to 32_768, "doubao-1-5-pro-32k-250115" to 32_768)
        for ((name, expected) in examples) {
            assertEquals(name, ModelLimitsResult(expected, null, LimitsSource.SPEC_TABLE), estimatedLimits(name))
        }
        for (name in listOf("gpt-4.10", "gpt-5.50", "o12", "glm-40", "gemini-30", "deepseek-r11", "qwen35")) {
            assertEquals(name, LimitsSource.NONE, estimatedLimits(name).source)
        }
    }

    @Test fun cancellingDetailReadDoesNotStartListFallback() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val query = async(Dispatchers.IO) { client("gpt-4o").fetchModelLimits() }
        assertEquals("GET", next().method)
        withTimeout(3000) { query.cancelAndJoin() }
        assertTrue(query.isCancelled)
        assertEquals(1, server.requestCount)
    }
}
