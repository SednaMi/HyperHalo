package com.hyperportal.core

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class PortalSettings(
    val moduleEnabled: Boolean = true,
    val enableLeftEdge: Boolean = true,
    val enableRightEdge: Boolean = true,
    val hoverToPin: Boolean = true,
    val openInFreeform: Boolean = true,
    val bypassAppLongPressBlock: Boolean = true,
    val hookMiuiContentExtension: Boolean = true,
    val aiEnabled: Boolean = true,
    val aiBaseUrl: String = "https://api.openai.com/v1",
    val aiApiKey: String = "",
    val aiModel: String = "gpt-4o-mini",
    val disabledRuleIds: Set<String> = emptySet(),
    val blacklistedPackages: Set<String> = setOf(
        "com.tencent.tmgp.sgame",
        "com.miHoYo.Yuanshen"
    )
)

object PortalPrefs {
    const val PREFS_NAME = "hyper_portal_prefs"

    private const val KEY_MODULE_ENABLED = "module_enabled"
    private const val KEY_LEFT_EDGE = "enable_left_edge"
    private const val KEY_RIGHT_EDGE = "enable_right_edge"
    private const val KEY_HOVER_PIN = "hover_to_pin"
    private const val KEY_FREEFORM = "open_in_freeform"
    private const val KEY_BYPASS_LONG_PRESS = "bypass_long_press"
    private const val KEY_HOOK_CONTENT_EXT = "hook_content_extension"
    private const val KEY_AI_ENABLED = "ai_enabled"
    private const val KEY_AI_BASE_URL = "ai_base_url"
    private const val KEY_AI_API_KEY = "ai_api_key"
    private const val KEY_AI_MODEL = "ai_model"
    private const val KEY_DISABLED_RULES = "disabled_rule_ids"
    private const val KEY_BLACKLIST = "blacklisted_packages"
    private const val KEY_CUSTOM_RULES_JSON = "custom_rules_json"

    private lateinit var prefs: SharedPreferences
    private val json = Json { ignoreUnknownKeys = true }

    private val _settings = MutableStateFlow(PortalSettings())
    val settings: StateFlow<PortalSettings> = _settings.asStateFlow()

    @SuppressLint("WorldReadableFiles")
    fun init(context: Context) {
        prefs = try {
            // Required by LSPosed New XSharedPreferences (API 93+)
            @Suppress("DEPRECATION")
            context.getSharedPreferences(PREFS_NAME, Context.MODE_WORLD_READABLE)
        } catch (_: SecurityException) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
        reload()
    }

    fun reload() {
        if (!::prefs.isInitialized) return
        _settings.value = PortalSettings(
            moduleEnabled = prefs.getBoolean(KEY_MODULE_ENABLED, true),
            enableLeftEdge = prefs.getBoolean(KEY_LEFT_EDGE, true),
            enableRightEdge = prefs.getBoolean(KEY_RIGHT_EDGE, true),
            hoverToPin = prefs.getBoolean(KEY_HOVER_PIN, true),
            openInFreeform = prefs.getBoolean(KEY_FREEFORM, true),
            bypassAppLongPressBlock = prefs.getBoolean(KEY_BYPASS_LONG_PRESS, true),
            hookMiuiContentExtension = prefs.getBoolean(KEY_HOOK_CONTENT_EXT, true),
            aiEnabled = prefs.getBoolean(KEY_AI_ENABLED, true),
            aiBaseUrl = prefs.getString(KEY_AI_BASE_URL, "https://api.openai.com/v1").orEmpty(),
            aiApiKey = prefs.getString(KEY_AI_API_KEY, "").orEmpty(),
            aiModel = prefs.getString(KEY_AI_MODEL, "gpt-4o-mini").orEmpty(),
            disabledRuleIds = prefs.getStringSet(KEY_DISABLED_RULES, emptySet())?.toSet() ?: emptySet(),
            blacklistedPackages = prefs.getStringSet(
                KEY_BLACKLIST,
                setOf("com.tencent.tmgp.sgame", "com.miHoYo.Yuanshen")
            )?.toSet() ?: emptySet()
        )
    }

    fun update(transform: (PortalSettings) -> PortalSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        if (!::prefs.isInitialized) return
        prefs.edit()
            .putBoolean(KEY_MODULE_ENABLED, next.moduleEnabled)
            .putBoolean(KEY_LEFT_EDGE, next.enableLeftEdge)
            .putBoolean(KEY_RIGHT_EDGE, next.enableRightEdge)
            .putBoolean(KEY_HOVER_PIN, next.hoverToPin)
            .putBoolean(KEY_FREEFORM, next.openInFreeform)
            .putBoolean(KEY_BYPASS_LONG_PRESS, next.bypassAppLongPressBlock)
            .putBoolean(KEY_HOOK_CONTENT_EXT, next.hookMiuiContentExtension)
            .putBoolean(KEY_AI_ENABLED, next.aiEnabled)
            .putString(KEY_AI_BASE_URL, next.aiBaseUrl)
            .putString(KEY_AI_API_KEY, next.aiApiKey)
            .putString(KEY_AI_MODEL, next.aiModel)
            .putStringSet(KEY_DISABLED_RULES, next.disabledRuleIds)
            .putStringSet(KEY_BLACKLIST, next.blacklistedPackages)
            .apply()
    }

    fun toggleRule(ruleId: String, enabled: Boolean) {
        update { cur ->
            val updated = cur.disabledRuleIds.toMutableSet()
            if (enabled) updated.remove(ruleId) else updated.add(ruleId)
            cur.copy(disabledRuleIds = updated)
        }
    }

    fun getCustomRules(): List<RouteRule> {
        if (!::prefs.isInitialized) return emptyList()
        val raw = prefs.getString(KEY_CUSTOM_RULES_JSON, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<RouteRule>>(raw) }.getOrDefault(emptyList())
    }

    fun saveCustomRules(rules: List<RouteRule>) {
        if (!::prefs.isInitialized) return
        prefs.edit().putString(KEY_CUSTOM_RULES_JSON, json.encodeToString(rules)).apply()
    }
}
