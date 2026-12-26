package net.ankio.auto.http.api

import kotlinx.coroutines.runBlocking
import org.ezbook.server.testing.CoreTestBase
import org.ezbook.server.constant.*
import org.ezbook.server.db.model.*
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import java.util.concurrent.TimeUnit

class AiApiTest : CoreTestBase() {
    private val mock = MockWebServer()
    private val uri get() = mock.url("/").toString().trimEnd('/')

    @Before fun startMock() = mock.start()
    @After fun stopMock() = mock.shutdown()

    @Test fun providerInfoNeverChangesConfiguration() = runBlocking<Unit> {
        val names = AiAPI.getProviders()
        assertTrue(names.containsAll(listOf("ChatGPT", "Gemini")))
        assertTrue(AiAPI.getInfo("DeepSeek").containsKey("apiUri"))
        assertNull(db.settingDao().query(Setting.API_PROVIDER))
        SettingAPI.set(Setting.API_PROVIDER, "ChatGPT")
        val before = SettingAPI.list().associate { it.key to it.value }
        AiAPI.getInfo("Gemini")
        assertEquals(before, SettingAPI.list().associate { it.key to it.value })
    }

    @Test fun requestPersistsSettingsAndReturnsContent() = runBlocking<Unit> {
        mock.enqueue(MockResponse().setHeader("Content-Type", "application/json")
            .setBody("""{"choices":[{"message":{"role":"assistant","content":"OK-42"}}]}"""))
        val result = AiAPI.request("S", "U", "ChatGPT", "", uri, "gpt-x")
        assertEquals("OK-42", result.getOrThrow())
        assertNull(db.settingDao().query(Setting.API_KEY))
        assertNull(db.settingDao().query(Setting.API_MODEL))
        assertNull(db.settingDao().query(Setting.API_PROVIDER))
        val body = mock.takeRequest().body.readUtf8()
        assertTrue(body, body.contains("gpt-x") && body.contains("\"S\"") && body.contains("\"U\""))
        mock.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":{"message":"boom"}}"""))
        val error = AiAPI.request("S", "U", "ChatGPT", "", uri).exceptionOrNull()
        assertTrue(error.toString(), error?.message == "AI request failed")
    }

    @Test fun modelsList() = runBlocking<Unit> {
        mock.enqueue(MockResponse().setHeader("Content-Type", "application/json")
            .setBody("""{"data":[{"id":"m-a"},{"id":"m-b"}]}"""))
        assertEquals(listOf("m-a", "m-b"), AiAPI.getModels("ChatGPT", "k", uri))
        assertNull(db.settingDao().query(Setting.API_KEY))
    }

    private fun success() = MockResponse().setHeader("Content-Type", "text/event-stream")
        .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"你\"}}]}\n\n" +
            "data: {\"choices\":[{\"delta\":{\"content\":\"好\\n世界\"}}]}\n\ndata: [DONE]\n\n")
    private fun failure() = MockResponse().setResponseCode(401).setBody("""{"error":{"message":"bad key"}}""")
    private fun stream() = AiAPI.requestStreamFlow("s", "u", "ChatGPT", "k", uri, "m")

    @Test fun flowIsColdAndForwardsChunksAndProviderErrors() = runBlocking<Unit> {
        mock.enqueue(success())
        mock.enqueue(failure())
        val flow = stream()
        assertEquals(0, mock.requestCount)
        assertEquals(listOf("你", "好\n世界"), flow.toList())
        val error = runCatching { flow.toList() }.exceptionOrNull()
        assertTrue(error.toString(), error?.message == "AI request failed")
    }

    @Test fun cancellationDoesNotWaitForSlowFirstChunk() = runBlocking<Unit> {
        mock.enqueue(success().setBodyDelay(4, TimeUnit.SECONDS))
        val consumer = launch { stream().collect { fail("No chunk after cancellation") } }
        val request = withContext(Dispatchers.IO) { mock.takeRequest(3, TimeUnit.SECONDS) }
        assertNotNull(request)
        withTimeout(1500) { consumer.cancelAndJoin() }
        assertTrue(consumer.isCancelled)
    }

    @Test fun callbacksRespectCompletionErrorsAndCancellation() = runBlocking<Unit> {
        val received = mutableListOf<String>()
        suspend fun collect(cancel: Boolean = false) = AiAPI.requestStream(
            "s", "u", onChunk = {
                if (cancel) throw CancellationException("stopped")
                received.add(it)
            },
            onComplete = { received.add("done") }, onError = { received.add(it) },
            provider = "ChatGPT", apiKey = "k", apiUri = uri, model = "m"
        )
        mock.enqueue(success())
        collect()
        assertEquals(listOf("你", "好\n世界", "done"), received)
        received.clear()
        mock.enqueue(failure())
        collect()
        assertTrue(received.single() == "AI request failed")
        received.clear()
        mock.enqueue(success())
        assertTrue(runCatching { collect(true) }.exceptionOrNull() is CancellationException)
        assertTrue(received.isEmpty())
        mock.enqueue(success().throttleBody(48, 50, TimeUnit.MILLISECONDS))
        assertEquals(listOf("你"), stream().take(1).toList())
    }

    @Test fun temporaryProfilesLeaveLiveConfigurationUntouchedForAllRequestTypes() = runBlocking<Unit> {
        org.ezbook.server.runtime.CoreRuntime.setApiKeyProvider { "saved" }
        val saved = mapOf(Setting.API_MODEL to "prod", Setting.API_URI to "https://saved.invalid",
            Setting.API_PROVIDER to "DeepSeek")
        assertTrue(SettingAPI.setBatch(saved))
        mock.enqueue(MockResponse().setBody("""{"data":[{"id":"draft-model"}]}"""))
        assertEquals(listOf("draft-model"), AiAPI.getModels("ChatGPT", "draft", uri))
        mock.enqueue(failure())
        assertTrue(AiAPI.request("s", "u", "ChatGPT", "draft", uri, "m").isFailure)
        mock.enqueue(success())
        assertEquals(2, stream().toList().size)
        repeat(3) { assertFalse(mock.takeRequest().getHeader("Authorization").orEmpty().contains("saved")) }
        assertEquals(saved, SettingAPI.list().associate { it.key to it.value })
        assertEquals("saved", org.ezbook.server.settings.SettingUtils.apiKey(""))
        assertNull(db.settingDao().query(Setting.API_KEY))
    }

    @Test fun roomRejectsDeviceOnlyCredentialsEvenInsideAMixedBatch() = runBlocking<Unit> {
        for (key in listOf(Setting.BILL_EXPORT_TOKEN, Setting.YIMU_MCP_TOKEN, Setting.WEBDAV_PASSWORD,
            Setting.TOKEN, Setting.AGENT_API_KEY, "yimu_mcp_token")) {
            SettingAPI.set(key, "private")
            assertFalse(SettingAPI.setBatch(mapOf("public" to "yes", key to "private")))
            assertNull(db.settingDao().query(key))
            assertNull(db.settingDao().query("public"))
        }
    }
}
