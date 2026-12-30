package com.hyperhalo.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MiuiContentExtensionBypassTest {

    @Test
    fun cleanCloudTaplusBlacklistJson_stripsCloudEntriesAndKeepsUserLocal() {
        val raw = """{"taplus_blacklist":["com.miui.personalassistant","com.milink.service","com.example.userblock"]}"""
        val cleaned = MiuiContentExtensionHook.cleanCloudTaplusBlacklistJson(
            rawJson = raw,
            userLocalBlacklist = setOf("com.example.userblock")
        )
        assertEquals("""{"taplus_blacklist":["com.example.userblock"]}""", cleaned)

        val cleanedAll = MiuiContentExtensionHook.cleanCloudTaplusBlacklistJson(
            rawJson = """{"taplus_blacklist":["com.miui.personalassistant","com.milink.service"]}""",
            userLocalBlacklist = emptySet()
        )
        assertEquals("""{"taplus_blacklist":[]}""", cleanedAll)

        // Already clean -> returns null (no redundant Settings write)
        assertNull(
            MiuiContentExtensionHook.cleanCloudTaplusBlacklistJson(
                rawJson = """{"taplus_blacklist":["com.example.userblock"]}""",
                userLocalBlacklist = setOf("com.example.userblock")
            )
        )
    }

    @Test
    fun emptyResultForBlacklistReturnType_supportsAllCommonContainerTypes() {
        assertTrue(MiuiContentExtensionHook.emptyResultForBlacklistReturnType(ArrayList::class.java) is ArrayList<*>)
        assertTrue(MiuiContentExtensionHook.emptyResultForBlacklistReturnType(List::class.java) is ArrayList<*>)
        assertTrue(MiuiContentExtensionHook.emptyResultForBlacklistReturnType(Set::class.java) is HashSet<*>)
        assertTrue(MiuiContentExtensionHook.emptyResultForBlacklistReturnType(HashSet::class.java) is HashSet<*>)
        assertTrue(MiuiContentExtensionHook.emptyResultForBlacklistReturnType(Map::class.java) is HashMap<*, *>)
        assertEquals("", MiuiContentExtensionHook.emptyResultForBlacklistReturnType(String::class.java))
        assertEquals(false, MiuiContentExtensionHook.emptyResultForBlacklistReturnType(Boolean::class.javaPrimitiveType!!))
        val arr = MiuiContentExtensionHook.emptyResultForBlacklistReturnType(Array<String>::class.java) as Array<*>
        assertEquals(0, arr.size)
        assertNull(MiuiContentExtensionHook.emptyResultForBlacklistReturnType(Void.TYPE))
        assertFalse(MiuiContentExtensionHook.isBlacklistBoolQueryMethodName("getBlacklistIfNeed"))
    }
}
