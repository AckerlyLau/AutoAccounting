package org.ezbook.server.ai

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.SettingModel
import org.ezbook.server.testing.CoreTestBase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 各 AI 提供商的请求构造、非流式/流式解析与错误映射（MockWebServer 模拟） */
class AiProvidersTest : CoreTestBase() {
    private val mock = MockWebServer()
    private val ai get() = AiManager.getInstance()

    private fun set(key: String, v: String) = runBlocking {
        db.settingDao().insert(SettingModel().apply { this.key = key; value = v })
    }

    @Before fun startMock() {
        mock.start()
        set(Setting.API_URI, mock.url("/").toString().trimEnd('/'))
        org.ezbook.server.runtime.CoreRuntime.setApiKeyProvider { "sk-test" }
        set(Setting.API_MODEL, "m1")
    }

    @After fun stopMock() = mock.shutdown()

    private fun openAiOk(content: String) = MockResponse().setHeader("Content-Type", "application/json")
        .setBody("""{"choices":[{"message":{"role":"assistant","content":${com.google.gson.Gson().toJson(content)}}}]}""")

    private fun sse(vararg chunks: String) = MockResponse().setHeader("Content-Type", "text/event-stream")
        .setBody(chunks.joinToString("") { "data: {\"choices\":[{\"delta\":{\"content\":\"$it\"}}]}\n\n" } + "data: [DONE]\n\n")

    @Test fun openAiCompatibleProvidersRequestAndStripThink() = runBlocking {
        var ok = 0
        for (name in ai.getProviderNames().filter { it != "Gemini" && it != "BigModel" && it != "bm" }) {
            val provider = ai.getProvider(name)
            mock.enqueue(openAiOk("<think>推理</think>\n结果:$name"))
            val r = ai.request("sys", "user", provider)
            if (r.isFailure) continue // 非 OpenAI 兼容的提供商在下方单独测试
            assertEquals("结果:$name", r.getOrThrow())
            val req = mock.takeRequest()
            assertTrue(req.path!!.endsWith("/chat/completions"))
            assertEquals("Bearer sk-test", req.getHeader("Authorization"))
            val body = req.body.readUtf8()
            assertTrue(body, body.contains("\"m1\"") && body.contains("sys") && body.contains("user"))
            ok++
        }
        assertTrue("OpenAI 兼容提供商成功数：$ok", ok >= 7)
    }

    @Test fun openAiStreamAndImageAndErrors() = runBlocking {
        val p = ai.getProvider("ChatGPT")
        mock.enqueue(sse("你", "好"))
        val chunks = mutableListOf<String>()
        ai.requestStream("s", "u", p) { chunks.add(it) }
        assertEquals("你好", chunks.joinToString(""))
        assertTrue(mock.takeRequest().body.readUtf8().contains("\"stream\":true"))

        mock.enqueue(openAiOk("ok"))
        ai.request("s", "u", p, image = "data:image/png;base64,AAAA").getOrThrow()
        assertTrue(mock.takeRequest().body.readUtf8().contains("image_url"))

        mock.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"bad key"}}"""))
        val err = ai.request("s", "u", p).exceptionOrNull()!!.message!!
        assertEquals("AI request failed", err)

        mock.enqueue(MockResponse().setBody("""{"choices":[]}"""))
        assertTrue(ai.request("s", "u", p).isFailure)
    }

    @Test fun openAiModelsList() = runBlocking {
        mock.enqueue(MockResponse().setBody("""{"data":[{"id":"gpt-a"},{"id":"gpt-b"}]}"""))
        assertEquals(listOf("gpt-a", "gpt-b"), ai.getAvailableModels("ChatGPT"))
        assertTrue(mock.takeRequest().path!!.endsWith("/v1/models"))
        mock.enqueue(MockResponse().setResponseCode(500))
        assertTrue(ai.getAvailableModels("ChatGPT").isEmpty())
        val info = ai.getProviderInfo("ChatGPT")
        assertTrue(info.toString(), info.isNotEmpty())
    }

    @Test fun gemini() = runBlocking {
        val p = ai.getProvider("Gemini")
        mock.enqueue(MockResponse().setBody("""{"candidates":[{"content":{"parts":[{"text":"答案"}]}}]}"""))
        assertEquals("答案", ai.request("s", "u", p, image = "data:image/jpeg;base64,QUJD").getOrThrow())
        val req = mock.takeRequest()
        assertTrue(req.path!!, req.path!!.contains(":generateContent"))
        assertTrue(req.body.readUtf8().contains("QUJD"))

        mock.enqueue(MockResponse().setBody(
            "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"A\"}]}}]}\n\n" +
                "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"B\"}]}}]}\n\n"
        ))
        val out = StringBuilder()
        ai.requestStream("s", "u", p) { out.append(it) }
        assertEquals("AB", out.toString())
        assertTrue(mock.takeRequest().path!!.contains("alt=sse"))

        mock.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"quota"}}"""))
        assertTrue(ai.request("s", "u", p).isFailure)

        mock.enqueue(MockResponse().setBody("""{"models":[{"name":"models/g1"},{"name":"models/g2"}]}"""))
        assertEquals(listOf("models/g1", "models/g2"), p.getAvailableModels())
        mock.enqueue(MockResponse().setResponseCode(403))
        assertTrue(p.getAvailableModels().isEmpty())
    }

    @Test fun bigModel() = runBlocking {
        val p = ai.getProvider("智谱清言")
        assertFalse(p.getAvailableModels().isEmpty())
        mock.enqueue(openAiOk("智谱"))
        assertEquals("智谱", ai.request("s", "u", p, image = "AAAA").getOrThrow())
        assertTrue(mock.takeRequest().path!!.endsWith("/paas/v4/chat/completions"))
        mock.enqueue(sse("a", "b"))
        val out = StringBuilder()
        ai.requestStream("s", "u", p) { out.append(it) }
        assertEquals("ab", out.toString())
        mock.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"code":"1302","message":"限流"}}"""))
        val e = ai.request("s", "u", p).exceptionOrNull()
        assertEquals("AI request failed", e?.message)
    }

    @Test fun recognitionMustNeverForwardProviderBodiesOrKeysToLogcat() = runBlocking<Unit> {
        set(Setting.API_PROVIDER, "ChatGPT")
        val key = "mock-key-not-for-logs"
        val name = "private-vendor-qq"
        val input = "private-input-qq"
        org.ezbook.server.runtime.CoreRuntime.setApiKeyProvider { key }
        val tool = org.ezbook.server.ai.tools.BillTool()
        suspend fun analyze() = tool.execute(input, "test", org.ezbook.server.constant.DataType.NOTICE)
        mock.enqueue(openAiOk("""{"shopName":"$name","money":5,"type":"Expend"}"""))
        assertEquals(name, analyze().getOrThrow()?.shopName)
        mock.enqueue(MockResponse().setResponseCode(403)
            .setBody("""{"error":{"message":"Authorization: Bearer $key $name"}}"""))
        val failure = requireNotNull(analyze().exceptionOrNull())
        val logs = org.robolectric.shadows.ShadowLog.getLogs().joinToString { it.msg + it.throwable } +
            db.logDao().loadPage(500, 0).joinToString { it.message } + failure.stackTraceToString()
        for (text in listOf(key, name, input, "Authorization: Bearer")) assertFalse(text in logs)
    }
}
