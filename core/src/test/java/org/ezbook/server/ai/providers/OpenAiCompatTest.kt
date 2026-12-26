package org.ezbook.server.ai.providers

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.ezbook.server.ai.AiManager
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.SettingModel
import org.ezbook.server.testing.CoreTestBase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OpenAiCompatTest : CoreTestBase() {
    private val mock = MockWebServer()
    private val ai get() = AiManager.getInstance()

    private fun set(key: String, v: String) = runBlocking {
        db.settingDao().insert(SettingModel().apply { this.key = key; value = v })
    }

    @Before fun startMock() {
        mock.start()
        set(Setting.API_MODEL, "m1")
    }

    @After fun stopMock() = mock.shutdown()

    private fun ok() = MockResponse().setHeader("Content-Type", "application/json")
        .setBody("""{"choices":[{"message":{"role":"assistant","content":"ok"}}]}""")

    @Test
    fun normalizesTrailingV1AndSlash() = runBlocking {
        set(Setting.API_URI, mock.url("/v1/").toString())
        org.ezbook.server.runtime.CoreRuntime.setApiKeyProvider { "sk-1" }
        mock.enqueue(ok())
        val p = ai.getProvider("ChatGPT")
        assertEquals("ok", ai.request("s", "u", p).getOrThrow())
        val req = mock.takeRequest()
        assertTrue(req.path!!, req.path == "/v1/chat/completions")
        assertEquals("Bearer sk-1", req.getHeader("Authorization"))
    }

    @Test
    fun emptyKeySendsNoAuthorizationHeader() = runBlocking {
        set(Setting.API_URI, mock.url("/").toString().trimEnd('/'))
        org.ezbook.server.runtime.CoreRuntime.setApiKeyProvider { "  " }
        mock.enqueue(ok())
        val p = ai.getProvider("ChatGPT")
        assertEquals("ok", ai.request("s", "u", p).getOrThrow())
        assertNull(mock.takeRequest().getHeader("Authorization"))
    }
}
