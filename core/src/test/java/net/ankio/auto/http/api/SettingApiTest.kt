package net.ankio.auto.http.api

import kotlinx.coroutines.runBlocking
import org.ezbook.server.testing.CoreTestBase
import org.ezbook.server.constant.*
import org.ezbook.server.db.model.*
import org.junit.Assert.*
import org.junit.Test

class SettingApiTest : CoreTestBase() {
    @Test fun batchUpsertsAndPreservesOtherKeys() = runBlocking<Unit> {
        SettingAPI.set("keep", "retained")
        SettingAPI.set("replace", "old")
        SettingAPI.set("empty", "")
        assertTrue(SettingAPI.setBatch(mapOf("replace" to "new", "prompt" to "中文\n&=")))
        assertTrue(SettingAPI.setBatch(emptyMap()))
        val saved = SettingAPI.list().associate { it.key to it.value }
        assertEquals("retained", saved["keep"])
        assertEquals("new", saved["replace"])
        assertEquals("", saved["empty"])
        assertEquals("中文\n&=", saved["prompt"])
        assertEquals("default", SettingAPI.get("missing", "default"))
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun invalidBatchDoesNotApplyPartialChanges() = runBlocking<Unit> {
        for ((key, value) in listOf("" to "", "  " to "v", "bad" to null, "bad" to 1, null to "v")) {
            val invalid = linkedMapOf("first" to "x", key to value)
            assertFalse(SettingAPI.setBatch(invalid as Map<String, String>))
            assertNull(db.settingDao().query("first"))
        }
    }

    @Test fun failureDuringWriteRollsBackEntireBatch() = runBlocking<Unit> {
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER reject BEFORE INSERT ON SettingModel WHEN NEW.key='bad' BEGIN SELECT RAISE(ABORT,'bad'); END"
        )
        assertFalse(SettingAPI.setBatch(linkedMapOf("first" to "x", "bad" to "y")))
        assertNull(db.settingDao().query("first"))
    }
}
