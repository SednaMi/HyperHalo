package com.hyperhalo.core

import android.content.SharedPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class PortalPrefsTest {

    private class FakePrefs : SharedPreferences {
        val data = HashMap<String, Any?>()

        @Volatile
        var ruleReads = 0

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? {
            if (key == "custom_rules_json" || key == "url_clean_rules_json") ruleReads++
            return data[key] as? String ?: defValue
        }

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = FakeEditor()
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        inner class FakeEditor : SharedPreferences.Editor {
            private val pending = HashMap<String, Any?>()
            override fun putString(key: String?, value: String?) = apply { pending[key!!] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { pending[key!!] = values?.toSet() }
            override fun putInt(key: String?, value: Int) = apply { pending[key!!] = value }
            override fun putLong(key: String?, value: Long) = apply { pending[key!!] = value }
            override fun putFloat(key: String?, value: Float) = apply { pending[key!!] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { pending[key!!] = value }
            override fun remove(key: String?) = apply { pending[key!!] = null }
            override fun clear() = apply { data.clear() }
            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                synchronized(data) { data.putAll(pending) }
            }
        }
    }

    private lateinit var fake: FakePrefs

    private fun setPrefsField(value: Any?) {
        val f = PortalPrefs::class.java.getDeclaredField("prefs")
        f.isAccessible = true
        f.set(PortalPrefs, value)
    }

    private fun rule(id: String) = RouteRule(
        id = id, name = id, packageName = "", category = IntentCategory.SEARCH, schemeTemplate = "https://x/{q}"
    )

    @Before
    fun setUp() {
        fake = FakePrefs()
        setPrefsField(fake)
        PortalPrefs.reload()
    }

    @After
    fun tearDown() {
        PortalPrefs.saveCustomRules(emptyList())
        PortalPrefs.saveUrlCleanRules(emptyList())
        PortalPrefs.update { PortalSettings() }
        setPrefsField(null)
    }

    @Test
    fun getCustomRules_isCachedAndInvalidatedByWriteAndReload() {
        PortalPrefs.saveCustomRules(listOf(rule("a")))
        val readsBefore = fake.ruleReads
        assertEquals(listOf("a"), PortalPrefs.getCustomRules().map { it.id })
        val afterFirst = fake.ruleReads
        assertTrue(afterFirst > readsBefore)
        // Hot path: no further storage reads or deserialization.
        repeat(5) { PortalPrefs.getCustomRules() }
        assertEquals(afterFirst, fake.ruleReads)

        // Write invalidates.
        PortalPrefs.addCustomRule(rule("b"))
        assertEquals(setOf("a", "b"), PortalPrefs.getCustomRules().map { it.id }.toSet())

        // External change followed by reload() invalidates.
        fake.data["custom_rules_json"] = "[]"
        PortalPrefs.reload()
        assertTrue(PortalPrefs.getCustomRules().isEmpty())
    }

    @Test
    fun getUrlCleanRules_isCachedAndInvalidated() {
        PortalPrefs.saveUrlCleanRules(listOf(UrlCleanRule(id = "u1", name = "u1", pattern = "abc")))
        assertEquals(listOf("u1"), PortalPrefs.getUrlCleanRules().map { it.id })
        val reads = fake.ruleReads
        repeat(5) { PortalPrefs.getUrlCleanRules() }
        assertEquals(reads, fake.ruleReads)
        PortalPrefs.saveUrlCleanRules(emptyList())
        assertTrue(PortalPrefs.getUrlCleanRules().isEmpty())
    }

    @Test
    fun corruptedStoredJson_doesNotThrowAndYieldsEmpty() {
        fake.data["custom_rules_json"] = "{not json"
        fake.data["url_clean_rules_json"] = "[[["
        PortalPrefs.reload()
        assertTrue(PortalPrefs.getCustomRules().isEmpty())
        assertTrue(PortalPrefs.getUrlCleanRules().isEmpty())
    }

    @Test
    fun concurrentReadsWritesAndReloads_doNotDeadlock() {
        val error = AtomicReference<Throwable?>(null)
        val done = CountDownLatch(4)
        val bodies = listOf<() -> Unit>(
            { repeat(300) { PortalPrefs.saveCustomRules(listOf(rule("w$it"))) } },
            { repeat(300) { PortalPrefs.getCustomRules() } },
            { repeat(300) { PortalPrefs.reload() } },
            { repeat(300) { n -> PortalPrefs.update { s -> s.copy(longPressDelayMs = 300 + n) } } }
        )
        bodies.forEach { body ->
            thread(isDaemon = true) {
                try {
                    body()
                } catch (t: Throwable) {
                    error.set(t)
                } finally {
                    done.countDown()
                }
            }
        }
        assertTrue("PortalPrefs deadlocked", done.await(20, TimeUnit.SECONDS))
        assertEquals(null, error.get())
    }
}
