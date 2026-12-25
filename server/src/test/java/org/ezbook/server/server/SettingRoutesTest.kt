package org.ezbook.server.server

import com.google.gson.JsonParser
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.handleRequest
import io.ktor.server.testing.withTestApplication
import org.ezbook.server.Server
import org.ezbook.server.constant.Setting
import org.junit.Assert.assertEquals
import org.junit.Test

class SettingRoutesTest : RouteTestBase() {
    @Test fun baseReturnsVersion() {
        assertEquals(200, get("/").get("code").asInt)
    }

    @Test fun tokenIsRequiredEvenWhenDebugging() {
        post("/setting/set?key=${Setting.DEBUG_MODE}", "true").ok()
        val previous = Server.authToken
        try {
            Server.authToken = "test-token"
            withTestApplication({ module(app) }) {
                for (header in listOf(null, "wrong")) {
                    val response = handleRequest(HttpMethod.Post, "/setting/set?key=blocked") {
                        if (header != null) addHeader("Authorize", header)
                    }.response
                    assertEquals(HttpStatusCode.Unauthorized, response.status())
                    val body = JsonParser.parseString(response.content).asJsonObject
                    assertEquals(401, body["code"].asInt)
                    assertEquals("Unauthorized", body["msg"].asString)
                }
                val ok = handleRequest(HttpMethod.Get, "/") {
                    addHeader("Authorize", "test-token")
                }.response
                assertEquals(HttpStatusCode.OK, ok.status())
            }
        } finally {
            Server.authToken = previous
        }
        assertEquals(null, post("/setting/get?key=blocked").ok()["data"])
    }

    @Test fun batchUpsertsAndPreservesOtherKeys() {
        post("/setting/set?key=keep", "retained").ok()
        post("/setting/set?key=replace", "old").ok()
        post("/setting/setBatch", """{"replace":"new","empty":"","prompt":"中文\n&="}""").ok()
        post("/setting/setBatch", "{}").ok()
        val saved = post("/setting/list").ok().getAsJsonArray("data").associate {
            it.asJsonObject["key"].asString to it.asJsonObject["value"].asString
        }
        assertEquals("retained", saved["keep"])
        assertEquals("new", saved["replace"])
        assertEquals("", saved["empty"])
        assertEquals("中文\n&=", saved["prompt"])
    }

    @Test fun invalidBatchDoesNotApplyPartialChanges() {
        for (body in listOf("""{"first":"x","":""}""", """{"first":"x","bad":null}""", "[]", "{")) {
            assertEquals(400, post("/setting/setBatch", body)["code"].asInt)
        }
        assertEquals(null, post("/setting/get?key=first").ok()["data"])
    }

    @Test fun setThenGetAndList() {
        post("/setting/set?key=setting_auto_group", "false").ok()
        assertEquals("false", post("/setting/get?key=setting_auto_group").ok().get("data").asString)
        // 未设置的键不返回 data（客户端回退到默认值），显式保存的空串原样返回
        assertEquals(true, post("/setting/get?key=missing").ok().get("data")?.isJsonNull ?: true)
        post("/setting/set?key=empty", "").ok()
        assertEquals("", post("/setting/get?key=empty").ok().get("data").asString)
        val list = post("/setting/list").ok().getAsJsonArray("data")
        assertEquals(true, list.any { it.asJsonObject.get("key").asString == "setting_auto_group" })
    }
}
