package com.hyperhalo.core

import android.content.Context
import android.content.SharedPreferences
import io.github.libxposed.service.XposedService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class PortalSettings(
    val moduleEnabled: Boolean = true,
    val enableLeftEdge: Boolean = true,
    val enableRightEdge: Boolean = true,
    val defaultDockSide: String = "SMART",
    val hoverToPin: Boolean = true,
    val openInFreeform: Boolean = true,
    val bypassAppLongPressBlock: Boolean = true,
    val hookMiuiContentExtension: Boolean = true,
    val takeoverTaplusPopup: Boolean = true,
    val autoDismissNativePopup: Boolean = true,
    val gestureBarScreenCapture: Boolean = true,
    val barometerPressScreenCapture: Boolean = false,
    val barometerPressThresholdHpa: Float = PortalPrefs.DEFAULT_BAROMETER_THRESHOLD_HPA,
    val barometerPressActionMode: String = PortalPrefs.BAROMETER_MODE_REGION_CAPTURE,
    val bypassTaplusCloudBlacklist: Boolean = true,
    val autoCopyOnLaunch: Boolean = true,
    val useHyperLightSfg: Boolean = true,
    val targetCurrencies: List<String> = listOf("CNY"),
    val longPressDelayMs: Int = 680,
    val disabledRuleIds: Set<String> = emptySet(),
    val blacklistedPackages: Set<String> = PortalContentFilter.DEFAULT_BLACKLIST,
    val ruleOrderIds: List<String> = emptyList()
)

@kotlinx.serialization.Serializable
data class RulesExportBundle(
    val rules: List<RouteRule> = emptyList(),
    val urlCleanRules: List<UrlCleanRule> = emptyList()
)

object PortalPrefs {
    const val PREFS_NAME = "hyper_halo_prefs"
    const val DEFAULT_BAROMETER_THRESHOLD_HPA = 0.45f
    const val BAROMETER_MODE_REGION_CAPTURE = "REGION_CAPTURE"
    const val BAROMETER_MODE_DIRECT_CAPTURE = "DIRECT_CAPTURE"

    internal fun normalizeBarometerThresholdHpa(value: Float): Float =
        if (value.isFinite()) value.coerceIn(0.20f, 1.50f) else DEFAULT_BAROMETER_THRESHOLD_HPA

    internal fun normalizeBarometerActionMode(raw: String?): String =
        if (raw?.trim()?.equals(BAROMETER_MODE_DIRECT_CAPTURE, ignoreCase = true) == true) {
            BAROMETER_MODE_DIRECT_CAPTURE
        } else {
            BAROMETER_MODE_REGION_CAPTURE
        }

    private const val KEY_MODULE_ENABLED = "module_enabled"
    private const val KEY_LEFT_EDGE = "enable_left_edge"
    private const val KEY_RIGHT_EDGE = "enable_right_edge"
    private const val KEY_DEFAULT_DOCK_SIDE = "default_dock_side"
    private const val KEY_HOVER_PIN = "hover_to_pin"
    private const val KEY_FREEFORM = "open_in_freeform"
    private const val KEY_BYPASS_LONG_PRESS = "bypass_long_press"
    private const val KEY_HOOK_CONTENT_EXT = "hook_content_extension"
    private const val KEY_TAKEOVER_TAPLUS = "takeover_taplus_popup"
    private const val KEY_AUTO_DISMISS_NATIVE_POPUP = "auto_dismiss_native_popup"
    private const val KEY_GESTURE_BAR_CAPTURE = "gesture_bar_screen_capture"
    private const val KEY_BAROMETER_PRESS_CAPTURE = "barometer_press_screen_capture"
    private const val KEY_BAROMETER_THRESHOLD_HPA = "barometer_press_threshold_hpa"
    private const val KEY_BAROMETER_ACTION_MODE = "barometer_press_action_mode"
    private const val KEY_BYPASS_TAPLUS_CLOUD_BLACKLIST = "bypass_taplus_cloud_blacklist"
    private const val KEY_AUTO_COPY_LAUNCH = "auto_copy_on_launch"
    private const val KEY_USE_HYPERLIGHT_SFG = "use_hyperlight_sfg"
    private const val KEY_TARGET_CURRENCIES_JSON = "target_currencies_json"
    private const val KEY_LONG_PRESS_DELAY = "long_press_delay_ms"
    private const val KEY_DISABLED_RULES = "disabled_rule_ids"
    private const val KEY_BLACKLIST = "blacklisted_packages"
    private const val KEY_CUSTOM_RULES_JSON = "custom_rules_json"
    private const val KEY_URL_CLEAN_RULES_JSON = "url_clean_rules_json"
    private const val KEY_RULE_ORDER_IDS_JSON = "rule_order_ids_json"

    private const val MAX_IMPORT_JSON_CHARS = 512 * 1024
    private const val MAX_IMPORT_RULES = 200

    private val prefsLock = Any()

    @Volatile
    private lateinit var prefs: SharedPreferences

    @Volatile
    private var remotePrefs: SharedPreferences? = null

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }

    private val exportJson = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    private val _settings = MutableStateFlow(PortalSettings())
    val settings: StateFlow<PortalSettings> = _settings.asStateFlow()

    private val _customRules = MutableStateFlow<List<RouteRule>>(emptyList())
    val customRules: StateFlow<List<RouteRule>> = _customRules.asStateFlow()

    private val _urlCleanRules = MutableStateFlow<List<UrlCleanRule>>(emptyList())
    val urlCleanRules: StateFlow<List<UrlCleanRule>> = _urlCleanRules.asStateFlow()

    @Volatile
    private var usingDeviceProtectedPrefs: Boolean = false

    // Tracks local writes made while remotePrefs == null so attaching XposedService later
    // pushes unsynced local changes to remote instead of clobbering them with stale remote data.
    private var localSettingsDirty: Boolean = false
    private var localCustomRulesDirty: Boolean = false
    private var localUrlCleanRulesDirty: Boolean = false

    // In-memory caches for the hot read paths; always guarded by prefsLock for writes and
    // invalidated on every write / reload / remote attach+detach.
    @Volatile
    private var customRulesCache: List<RouteRule>? = null

    @Volatile
    private var urlCleanRulesCache: List<UrlCleanRule>? = null

    private val remoteChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == KEY_CUSTOM_RULES_JSON || key == KEY_URL_CLEAN_RULES_JSON) {
            synchronized(prefsLock) {
                invalidateRuleCaches()
            }
        }
    }

    private fun invalidateRuleCaches() {
        customRulesCache = null
        urlCleanRulesCache = null
    }

    // Everything below uses the single prefsLock (JVM monitors are reentrant, so nested calls are safe).
    fun init(context: Context) = synchronized(prefsLock) {
        if (::prefs.isInitialized && !usingDeviceProtectedPrefs) return@synchronized
        val appCtx = context.applicationContext ?: context
        val cePrefs = runCatching {
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull()
        if (cePrefs != null) {
            prefs = cePrefs
            usingDeviceProtectedPrefs = false
            reload()
            return@synchronized
        }
        // Direct Boot (before user unlocks device): avoid IllegalStateException crash on startup.
        if (!::prefs.isInitialized) {
            prefs = appCtx.createDeviceProtectedStorageContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            usingDeviceProtectedPrefs = true
            reload()
        }
    }

    fun attachXposedService(service: XposedService) {
        if ((service.frameworkProperties and XposedService.PROP_CAP_REMOTE) == 0L) return
        val remote = runCatching { service.getRemotePreferences(PREFS_NAME) }.getOrNull() ?: return
        synchronized(prefsLock) { attachRemoteLocked(remote) }
    }

    private fun attachRemoteLocked(remote: SharedPreferences) {
        remotePrefs?.let { old -> runCatching { old.unregisterOnSharedPreferenceChangeListener(remoteChangeListener) } }
        remotePrefs = remote
        invalidateRuleCaches()
        runCatching { remote.registerOnSharedPreferenceChangeListener(remoteChangeListener) }
        val remoteEmpty = runCatching { remote.all.isEmpty() }.getOrDefault(true)
        if (remoteEmpty) {
            writeSettingsTo(remote, _settings.value)
            runCatching {
                remote.edit()
                    .putString(KEY_CUSTOM_RULES_JSON, json.encodeToString(_customRules.value))
                    .putString(KEY_URL_CLEAN_RULES_JSON, json.encodeToString(_urlCleanRules.value))
                    .apply()
            }
            localSettingsDirty = false
            localCustomRulesDirty = false
            localUrlCleanRulesDirty = false
        } else {
            val effectiveSettings = if (localSettingsDirty) {
                writeSettingsTo(remote, _settings.value)
                localSettingsDirty = false
                _settings.value
            } else {
                val loaded = runCatching { readSettingsFrom(remote) }.getOrDefault(_settings.value)
                val hasOrder = runCatching { remote.contains(KEY_RULE_ORDER_IDS_JSON) }.getOrDefault(true)
                if (
                    loaded.ruleOrderIds.isEmpty() &&
                    !hasOrder &&
                    _settings.value.ruleOrderIds.isNotEmpty()
                ) {
                    loaded.copy(ruleOrderIds = _settings.value.ruleOrderIds).also {
                        writeSettingsTo(remote, it)
                    }
                } else {
                    loaded
                }
            }
            val effectiveRules = if (localCustomRulesDirty) {
                runCatching {
                    remote.edit()
                        .putString(KEY_CUSTOM_RULES_JSON, json.encodeToString(_customRules.value))
                        .apply()
                }
                localCustomRulesDirty = false
                _customRules.value
            } else {
                runCatching { readCustomRulesFrom(remote) }.getOrDefault(_customRules.value)
            }
            val effectiveCleanRules = if (localUrlCleanRulesDirty) {
                runCatching {
                    remote.edit()
                        .putString(KEY_URL_CLEAN_RULES_JSON, json.encodeToString(_urlCleanRules.value))
                        .apply()
                }
                localUrlCleanRulesDirty = false
                _urlCleanRules.value
            } else {
                runCatching { readUrlCleanRulesFrom(remote) }.getOrDefault(_urlCleanRules.value)
            }
            _settings.value = effectiveSettings
            _customRules.value = effectiveRules
            _urlCleanRules.value = effectiveCleanRules
            if (::prefs.isInitialized) {
                writeSettingsTo(prefs, effectiveSettings)
                runCatching {
                    prefs.edit()
                        .putString(KEY_CUSTOM_RULES_JSON, json.encodeToString(effectiveRules))
                        .putString(KEY_URL_CLEAN_RULES_JSON, json.encodeToString(effectiveCleanRules))
                        .apply()
                }
            }
        }
    }

    fun detachXposedService() {
        synchronized(prefsLock) {
            remotePrefs?.let { old -> runCatching { old.unregisterOnSharedPreferenceChangeListener(remoteChangeListener) } }
            remotePrefs = null
            invalidateRuleCaches()
        }
    }

    fun reload() {
        synchronized(prefsLock) {
            invalidateRuleCaches()
            val source = remotePrefs ?: if (::prefs.isInitialized) prefs else return
            _settings.value = runCatching { readSettingsFrom(source) }.getOrDefault(_settings.value)
            _customRules.value = runCatching { readCustomRulesFrom(source) }.getOrDefault(_customRules.value)
            _urlCleanRules.value = runCatching { readUrlCleanRulesFrom(source) }.getOrDefault(_urlCleanRules.value)
        }
    }

    private fun readSettingsFrom(source: SharedPreferences): PortalSettings {
        val rawDockSide = source.getString(KEY_DEFAULT_DOCK_SIDE, "SMART").orEmpty().ifBlank { "SMART" }
        return PortalSettings(
            moduleEnabled = source.getBoolean(KEY_MODULE_ENABLED, true),
            enableLeftEdge = source.getBoolean(KEY_LEFT_EDGE, true),
            enableRightEdge = source.getBoolean(KEY_RIGHT_EDGE, true),
            defaultDockSide = if (rawDockSide == "AUTO") "SMART" else rawDockSide,
            hoverToPin = source.getBoolean(KEY_HOVER_PIN, true),
            openInFreeform = source.getBoolean(KEY_FREEFORM, true),
            // Core capture hooks are always enabled so turning off an obscure toggle never breaks base UX.
            bypassAppLongPressBlock = true,
            hookMiuiContentExtension = true,
            takeoverTaplusPopup = source.getBoolean(KEY_TAKEOVER_TAPLUS, true),
            autoDismissNativePopup = true,
            gestureBarScreenCapture = source.getBoolean(KEY_GESTURE_BAR_CAPTURE, true),
            barometerPressScreenCapture = source.getBoolean(KEY_BAROMETER_PRESS_CAPTURE, false),
            barometerPressThresholdHpa = normalizeBarometerThresholdHpa(
                source.getFloat(KEY_BAROMETER_THRESHOLD_HPA, DEFAULT_BAROMETER_THRESHOLD_HPA)
            ),
            barometerPressActionMode = normalizeBarometerActionMode(
                source.getString(KEY_BAROMETER_ACTION_MODE, BAROMETER_MODE_REGION_CAPTURE)
            ),
            bypassTaplusCloudBlacklist = true,
            autoCopyOnLaunch = source.getBoolean(KEY_AUTO_COPY_LAUNCH, true),
            useHyperLightSfg = source.getBoolean(KEY_USE_HYPERLIGHT_SFG, true),
            targetCurrencies = readTargetCurrenciesFrom(source),
            longPressDelayMs = source.getInt(KEY_LONG_PRESS_DELAY, 680),
            disabledRuleIds = source.getStringSet(KEY_DISABLED_RULES, emptySet())?.toSet() ?: emptySet(),
            blacklistedPackages = source.getStringSet(
                KEY_BLACKLIST,
                PortalContentFilter.DEFAULT_BLACKLIST
            )?.toSet() ?: PortalContentFilter.DEFAULT_BLACKLIST,
            ruleOrderIds = readRuleOrderFrom(source)
        )
    }

    private fun readRuleOrderFrom(source: SharedPreferences): List<String> {
        val raw = source.getString(KEY_RULE_ORDER_IDS_JSON, null) ?: return emptyList()
        return runCatching {
            json.decodeFromString<List<String>>(raw)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
        }.getOrDefault(emptyList())
    }

    private fun readTargetCurrenciesFrom(source: SharedPreferences): List<String> {
        val raw = source.getString(KEY_TARGET_CURRENCIES_JSON, null) ?: return listOf("CNY")
        return runCatching {
            json.decodeFromString<List<String>>(raw)
                .map { it.trim().uppercase() }
                .filter { it in QuickConversionEngine.BASELINE_RATES_PER_USD }
                .distinct()
                .take(2)
                .ifEmpty { listOf("CNY") }
        }.getOrDefault(listOf("CNY"))
    }

    private fun writeSettingsTo(
        target: SharedPreferences,
        next: PortalSettings,
        targetCurrenciesJson: String = json.encodeToString(next.targetCurrencies.take(2)),
        ruleOrderJson: String = json.encodeToString(next.ruleOrderIds)
    ) {
        runCatching {
            target.edit()
                .putBoolean(KEY_MODULE_ENABLED, next.moduleEnabled)
                .putBoolean(KEY_LEFT_EDGE, next.enableLeftEdge)
                .putBoolean(KEY_RIGHT_EDGE, next.enableRightEdge)
                .putString(KEY_DEFAULT_DOCK_SIDE, next.defaultDockSide)
                .putBoolean(KEY_HOVER_PIN, next.hoverToPin)
                .putBoolean(KEY_FREEFORM, next.openInFreeform)
                .putBoolean(KEY_BYPASS_LONG_PRESS, true)
                .putBoolean(KEY_HOOK_CONTENT_EXT, true)
                .putBoolean(KEY_TAKEOVER_TAPLUS, next.takeoverTaplusPopup)
                .putBoolean(KEY_AUTO_DISMISS_NATIVE_POPUP, true)
                .putBoolean(KEY_GESTURE_BAR_CAPTURE, next.gestureBarScreenCapture)
                .putBoolean(KEY_BAROMETER_PRESS_CAPTURE, next.barometerPressScreenCapture)
                .putFloat(
                    KEY_BAROMETER_THRESHOLD_HPA,
                    normalizeBarometerThresholdHpa(next.barometerPressThresholdHpa)
                )
                .putString(
                    KEY_BAROMETER_ACTION_MODE,
                    normalizeBarometerActionMode(next.barometerPressActionMode)
                )
                .putBoolean(KEY_BYPASS_TAPLUS_CLOUD_BLACKLIST, true)
                .putBoolean(KEY_AUTO_COPY_LAUNCH, next.autoCopyOnLaunch)
                .putBoolean(KEY_USE_HYPERLIGHT_SFG, next.useHyperLightSfg)
                .putString(KEY_TARGET_CURRENCIES_JSON, targetCurrenciesJson)
                .putInt(KEY_LONG_PRESS_DELAY, next.longPressDelayMs)
                .putStringSet(KEY_DISABLED_RULES, HashSet(next.disabledRuleIds))
                .putStringSet(KEY_BLACKLIST, HashSet(next.blacklistedPackages))
                .putString(KEY_RULE_ORDER_IDS_JSON, ruleOrderJson)
                .apply()
        }.onFailure { err ->
            DiagnosticLogger.w("PortalPrefs", "writeSettingsTo failed: ${err.message}")
        }
    }

    fun update(transform: (PortalSettings) -> PortalSettings) {
        synchronized(prefsLock) {
            val next = transform(_settings.value)
            _settings.value = next
            val currenciesJson = json.encodeToString(next.targetCurrencies.take(2))
            val orderJson = json.encodeToString(next.ruleOrderIds)
            if (::prefs.isInitialized) {
                writeSettingsTo(prefs, next, currenciesJson, orderJson)
            }
            val rp = remotePrefs
            if (rp != null) {
                writeSettingsTo(rp, next, currenciesJson, orderJson)
                localSettingsDirty = false
            } else {
                localSettingsDirty = true
            }
        }
    }

    fun toggleRule(ruleId: String, enabled: Boolean) {
        update { cur ->
            val updated = cur.disabledRuleIds.toMutableSet()
            if (enabled) updated.remove(ruleId) else updated.add(ruleId)
            cur.copy(disabledRuleIds = updated)
        }
    }

    fun updateRuleOrder(orderedVisibleIds: List<String>, allKnownIds: List<String> = emptyList()) {
        update { cur ->
            val merged = LinkedHashSet<String>()
            orderedVisibleIds.forEach { id ->
                val clean = id.trim()
                if (clean.isNotEmpty()) merged.add(clean)
            }
            cur.ruleOrderIds.forEach { id ->
                val clean = id.trim()
                if (clean.isNotEmpty()) merged.add(clean)
            }
            allKnownIds.forEach { id ->
                val clean = id.trim()
                if (clean.isNotEmpty()) merged.add(clean)
            }
            cur.copy(ruleOrderIds = merged.toList())
        }
    }

    fun resetRuleOrder() {
        update { cur -> cur.copy(ruleOrderIds = emptyList()) }
    }

    fun setPackageBlacklisted(pkg: String, blacklisted: Boolean) {
        val trimmed = pkg.trim()
        if (trimmed.isBlank()) return
        update { cur ->
            val updated = cur.blacklistedPackages.toMutableSet()
            if (blacklisted) updated.add(trimmed) else updated.remove(trimmed)
            cur.copy(blacklistedPackages = updated)
        }
    }

    fun getCustomRules(): List<RouteRule> {
        customRulesCache?.let { return it }
        return synchronized(prefsLock) {
            customRulesCache ?: run {
                val source = remotePrefs ?: if (::prefs.isInitialized) prefs else return@synchronized _customRules.value
                val loaded = runCatching { readCustomRulesFrom(source) }.getOrNull()
                    ?: return@synchronized _customRules.value
                customRulesCache = loaded
                loaded
            }
        }
    }

    private fun readCustomRulesFrom(source: SharedPreferences): List<RouteRule> {
        val raw = runCatching { source.getString(KEY_CUSTOM_RULES_JSON, null) }.getOrNull() ?: return emptyList()
        return runCatching { json.decodeFromString<List<RouteRule>>(raw) }.getOrDefault(emptyList())
    }

    fun saveCustomRules(rules: List<RouteRule>) {
        synchronized(prefsLock) {
            customRulesCache = null
            _customRules.value = rules
            val encoded = json.encodeToString(rules)
            if (::prefs.isInitialized) {
                runCatching { prefs.edit().putString(KEY_CUSTOM_RULES_JSON, encoded).apply() }
            }
            val rp = remotePrefs
            if (rp != null) {
                runCatching { rp.edit().putString(KEY_CUSTOM_RULES_JSON, encoded).apply() }
                localCustomRulesDirty = false
            } else {
                localCustomRulesDirty = true
            }
        }
    }

    fun getUrlCleanRules(): List<UrlCleanRule> {
        urlCleanRulesCache?.let { return it }
        return synchronized(prefsLock) {
            urlCleanRulesCache ?: run {
                val source = remotePrefs ?: if (::prefs.isInitialized) prefs else return@synchronized _urlCleanRules.value
                val loaded = runCatching { readUrlCleanRulesFrom(source) }.getOrNull()
                    ?: return@synchronized _urlCleanRules.value
                urlCleanRulesCache = loaded
                loaded
            }
        }
    }

    private fun readUrlCleanRulesFrom(source: SharedPreferences): List<UrlCleanRule> {
        val raw = runCatching { source.getString(KEY_URL_CLEAN_RULES_JSON, null) }.getOrNull() ?: return emptyList()
        return runCatching { json.decodeFromString<List<UrlCleanRule>>(raw) }.getOrDefault(emptyList())
    }

    fun saveUrlCleanRules(rules: List<UrlCleanRule>) {
        synchronized(prefsLock) {
            urlCleanRulesCache = null
            _urlCleanRules.value = rules
            val encoded = json.encodeToString(rules)
            if (::prefs.isInitialized) {
                runCatching { prefs.edit().putString(KEY_URL_CLEAN_RULES_JSON, encoded).apply() }
            }
            val rp = remotePrefs
            if (rp != null) {
                runCatching { rp.edit().putString(KEY_URL_CLEAN_RULES_JSON, encoded).apply() }
                localUrlCleanRulesDirty = false
            } else {
                localUrlCleanRulesDirty = true
            }
        }
    }

    fun addCustomRule(rule: RouteRule) {
        val cleanId = rule.id.trim()
        if (cleanId.isBlank() || rule.name.isBlank() || rule.schemeTemplate.isBlank()) return
        val normalized = rule.copy(
            id = cleanId,
            name = rule.name.trim(),
            packageName = rule.packageName.trim(),
            schemeTemplate = rule.schemeTemplate.trim(),
            matchRegex = rule.matchRegex?.trim()?.takeIf { it.isNotEmpty() },
            activityName = rule.activityName?.trim()?.takeIf { it.isNotEmpty() }
        )
        synchronized(prefsLock) {
            val merged = _customRules.value.filterNot { it.id == cleanId } + normalized
            saveCustomRules(merged)
        }
    }

    fun removeCustomRule(ruleId: String) {
        synchronized(prefsLock) {
            saveCustomRules(_customRules.value.filterNot { it.id == ruleId })
        }
    }

    fun exportCustomRulesJson(): String {
        val cleanRules = _urlCleanRules.value
        return if (cleanRules.isEmpty()) {
            exportJson.encodeToString(_customRules.value)
        } else {
            exportJson.encodeToString(RulesExportBundle(rules = _customRules.value, urlCleanRules = cleanRules))
        }
    }

    fun parseCustomRulesJson(rawJson: String): Result<RulesExportBundle> = runCatching {
        require(rawJson.length <= MAX_IMPORT_JSON_CHARS) { "导入内容过大（上限 512 KB）" }
        val trimmed = stripMarkdownJsonFence(rawJson.trim())
        require(trimmed.isNotEmpty()) { "导入内容为空" }
        val (parsedRules, parsedCleanRules) = if (trimmed.startsWith("{")) {
            val bundle = json.decodeFromString<RulesExportBundle>(trimmed)
            bundle.rules to bundle.urlCleanRules
        } else {
            json.decodeFromString<List<RouteRule>>(trimmed) to emptyList()
        }

        val valid = parsedRules.take(MAX_IMPORT_RULES).filter {
            it.id.isNotBlank() && it.name.isNotBlank() && it.schemeTemplate.isNotBlank()
        }.mapNotNull {
            val cleanScheme = it.schemeTemplate.trim()
            if (!isSafeImportedSchemeTemplate(cleanScheme)) {
                return@mapNotNull null
            }
            val pat = it.matchRegex?.trim()?.takeIf { r -> r.isNotEmpty() }
            if (pat != null && runCatching { Regex(pat) }.isFailure) {
                return@mapNotNull null
            }
            it.copy(
                id = it.id.trim(),
                name = it.name.trim(),
                packageName = it.packageName.trim(),
                schemeTemplate = cleanScheme,
                matchRegex = pat,
                activityName = it.activityName?.trim()?.takeIf { a -> a.isNotEmpty() }
            )
        }
        val validClean = parsedCleanRules.take(MAX_IMPORT_RULES).filter {
            it.id.isNotBlank() && it.pattern.isNotBlank() && runCatching { Regex(it.pattern) }.isSuccess
        }
        require(valid.isNotEmpty() || validClean.isNotEmpty()) {
            "未解析到有效的自定义规则（需包含 id、name、schemeTemplate）"
        }
        RulesExportBundle(rules = valid, urlCleanRules = validClean)
    }

    fun applyImportedBundle(bundle: RulesExportBundle): Int {
        synchronized(prefsLock) {
            if (bundle.rules.isNotEmpty()) {
                val byId = _customRules.value.associateBy { it.id }.toMutableMap()
                bundle.rules.forEach { byId[it.id] = it }
                saveCustomRules(byId.values.toList())
            }
            if (bundle.urlCleanRules.isNotEmpty()) {
                val cleanById = _urlCleanRules.value.associateBy { it.id }.toMutableMap()
                bundle.urlCleanRules.forEach { cleanById[it.id] = it }
                saveUrlCleanRules(cleanById.values.toList())
            }
        }
        return bundle.rules.size + bundle.urlCleanRules.size
    }

    fun importCustomRulesJson(rawJson: String): Result<Int> =
        parseCustomRulesJson(rawJson).map { applyImportedBundle(it) }

    internal fun isSafeImportedSchemeTemplate(template: String): Boolean {
        val trimmed = template.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.equals("action://process_text", ignoreCase = true) ||
            trimmed.equals("action://share_text", ignoreCase = true) ||
            trimmed.equals("action://share", ignoreCase = true)
        ) {
            return true
        }
        val colonIdx = trimmed.indexOf(':')
        if (colonIdx <= 0) return false
        val scheme = trimmed.substring(0, colonIdx).lowercase()
        if (scheme == "action") return false
        return HyperFreeformLauncher.isSafeCustomRuleUri(trimmed, allowTelScheme = false)
    }

    private fun stripMarkdownJsonFence(input: String): String {
        if (!input.startsWith("```")) return input
        val firstNewline = input.indexOf('\n')
        if (firstNewline < 0) return input
        val withoutOpen = input.substring(firstNewline + 1)
        val closeIdx = withoutOpen.lastIndexOf("```")
        return if (closeIdx >= 0) withoutOpen.substring(0, closeIdx).trim() else withoutOpen.trim()
    }
}
