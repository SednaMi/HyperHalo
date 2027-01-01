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
        PortalPrefs.detachXposedService()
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

    @Test
    fun attachRemoteLocked_preservesUnsyncedLocalEditsInsteadOfClobbering() {
        // Local changes while remotePrefs == null
        PortalPrefs.update { it.copy(longPressDelayMs = 888, moduleEnabled = false) }
        PortalPrefs.saveCustomRules(listOf(rule("local_only")))
        PortalPrefs.saveUrlCleanRules(listOf(UrlCleanRule(id = "local_clean", name = "lc", pattern = "xyz")))

        // Stale non-empty remote prefs bind later
        val staleRemote = FakePrefs()
        staleRemote.data["long_press_delay_ms"] = 500
        staleRemote.data["module_enabled"] = true
        staleRemote.data["custom_rules_json"] = "[]"
        staleRemote.data["url_clean_rules_json"] = "[]"

        val attachMethod = PortalPrefs::class.java.getDeclaredMethod("attachRemoteLocked", SharedPreferences::class.java)
        attachMethod.isAccessible = true
        attachMethod.invoke(PortalPrefs, staleRemote)

        assertEquals(888, PortalPrefs.settings.value.longPressDelayMs)
        assertEquals(false, PortalPrefs.settings.value.moduleEnabled)
        assertEquals(listOf("local_only"), PortalPrefs.getCustomRules().map { it.id })
        assertEquals(listOf("local_clean"), PortalPrefs.getUrlCleanRules().map { it.id })
        // Remote was also updated with unsynced local changes
        assertEquals(888, staleRemote.data["long_press_delay_ms"])
    }

    @Test
    fun importCustomRulesJson_rejectsUnsafeSchemesAndAllowsSafeTemplates() {
        val raw = """
            [
              {"id":"bad_js","name":"JS","packageName":"","category":"SEARCH","schemeTemplate":"javascript:alert(1)"},
              {"id":"bad_file","name":"File","packageName":"","category":"SEARCH","schemeTemplate":"file:///etc/hosts"},
              {"id":"bad_content","name":"Content","packageName":"","category":"SEARCH","schemeTemplate":"content://com.hyperhalo.bridge/file/cap_1.jpg"},
              {"id":"bad_intent","name":"Intent","packageName":"","category":"SEARCH","schemeTemplate":"intent:#Intent;end"},
              {"id":"bad_tel","name":"Tel","packageName":"","category":"SEARCH","schemeTemplate":"tel:10086"},
              {"id":"bad_action","name":"BadAction","packageName":"","category":"SEARCH","schemeTemplate":"action://save_gallery"},
              {"id":"ok_https","name":"Web","packageName":"","category":"SEARCH","schemeTemplate":"https://example.com/?q={q}"},
              {"id":"ok_action","name":"Share","packageName":"com.example","category":"SEARCH","schemeTemplate":"action://process_text"}
            ]
        """.trimIndent()
        val res = PortalPrefs.importCustomRulesJson(raw)
        assertTrue(res.isSuccess)
        assertEquals(2, res.getOrNull())
        assertEquals(setOf("ok_https", "ok_action"), PortalPrefs.getCustomRules().map { it.id }.toSet())
    }

    @Test
    fun barometerPressPrefs_defaultOffAndClampThreshold() {
        assertEquals(false, PortalPrefs.settings.value.barometerPressScreenCapture)
        assertEquals(PortalPrefs.DEFAULT_BAROMETER_THRESHOLD_HPA, PortalPrefs.settings.value.barometerPressThresholdHpa, 0.0001f)
        assertEquals(PortalPrefs.BAROMETER_MODE_REGION_CAPTURE, PortalPrefs.settings.value.barometerPressActionMode)
        assertEquals(0.20f, PortalPrefs.normalizeBarometerThresholdHpa(0.05f), 0.0001f)
        assertEquals(1.50f, PortalPrefs.normalizeBarometerThresholdHpa(5.0f), 0.0001f)
        assertEquals(PortalPrefs.DEFAULT_BAROMETER_THRESHOLD_HPA, PortalPrefs.normalizeBarometerThresholdHpa(Float.NaN), 0.0001f)
        assertEquals(PortalPrefs.BAROMETER_MODE_DIRECT_CAPTURE, PortalPrefs.normalizeBarometerActionMode("direct_capture"))
        assertEquals(PortalPrefs.BAROMETER_MODE_REGION_CAPTURE, PortalPrefs.normalizeBarometerActionMode("invalid"))

        PortalPrefs.update {
            it.copy(
                barometerPressScreenCapture = true,
                barometerPressThresholdHpa = 0.70f,
                barometerPressActionMode = PortalPrefs.BAROMETER_MODE_DIRECT_CAPTURE
            )
        }
        assertEquals(true, PortalPrefs.settings.value.barometerPressScreenCapture)
        assertEquals(0.70f, PortalPrefs.settings.value.barometerPressThresholdHpa, 0.0001f)
        assertEquals(PortalPrefs.BAROMETER_MODE_DIRECT_CAPTURE, PortalPrefs.settings.value.barometerPressActionMode)
        assertEquals(true, fake.data["barometer_press_screen_capture"])
        assertEquals(0.70f, fake.data["barometer_press_threshold_hpa"])
        assertEquals(PortalPrefs.BAROMETER_MODE_DIRECT_CAPTURE, fake.data["barometer_press_action_mode"])
    }

    @Test
    fun parseCustomRulesJson_previewsWithoutMutatingAndAllowsActionShare() {
        val raw = """
            ```json
            {
              "rules": [
                {"id":"app_share","name":"测试分享","packageName":"com.example.app","category":"SOCIAL","schemeTemplate":"action://share","supportsText":true,"supportsImage":true},
                {"id":"web_douban","name":"豆瓣搜索","packageName":"","category":"MEDIA","schemeTemplate":"https://www.douban.com/search?q={q}"}
              ],
              "urlCleanRules": [
                {"id":"clean_demo","name":"去除参数","pattern":"\\?utm=\\w+","replacement":""}
              ]
            }
            ```
        """.trimIndent()
        val parsed = PortalPrefs.parseCustomRulesJson(raw)
        assertTrue(parsed.isSuccess)
        val bundle = parsed.getOrThrow()
        assertEquals(listOf("app_share", "web_douban"), bundle.rules.map { it.id })
        assertEquals(listOf("clean_demo"), bundle.urlCleanRules.map { it.id })
        // Preview must not mutate stored rules until explicitly applied.
        assertEquals(emptyList<RouteRule>(), PortalPrefs.getCustomRules())
        assertEquals(emptyList<UrlCleanRule>(), PortalPrefs.getUrlCleanRules())

        val applied = PortalPrefs.applyImportedBundle(bundle)
        assertEquals(3, applied)
        assertEquals(setOf("app_share", "web_douban"), PortalPrefs.getCustomRules().map { it.id }.toSet())
        assertEquals(listOf("clean_demo"), PortalPrefs.getUrlCleanRules().map { it.id })
    }

    @Test
    fun coreCaptureHooks_stayEnabledEvenIfLegacyPrefsStoredFalse() {
        fake.data["hook_content_extension"] = false
        fake.data["bypass_taplus_cloud_blacklist"] = false
        fake.data["auto_dismiss_native_popup"] = false
        fake.data["bypass_long_press"] = false
        PortalPrefs.reload()
        val s = PortalPrefs.settings.value
        assertTrue(s.hookMiuiContentExtension)
        assertTrue(s.bypassTaplusCloudBlacklist)
        assertTrue(s.autoDismissNativePopup)
        assertTrue(s.bypassAppLongPressBlock)
    }
}
