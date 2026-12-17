package com.hyperhalo.core

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Silent, idle/settings-triggered FX rate cache.
 * Capture/overlay paths ONLY read the in-memory/SharedPreferences snapshot and NEVER perform network I/O.
 */
object FxRateCache {

    private const val PREFS_NAME = "hyper_halo_fx_cache"
    private const val KEY_RATES_JSON = "rates_per_usd_json"
    private const val KEY_UPDATED_AT = "updated_at_ms"
    private const val REFRESH_MIN_INTERVAL_MS = 12L * 60L * 60L * 1000L
    private const val FX_ENDPOINT = "https://open.er-api.com/v6/latest/USD"

    @Volatile
    private var cachedRates: Map<String, Double> = QuickConversionEngine.BASELINE_RATES_PER_USD

    @Volatile
    private var updatedAtMs: Long = 0L

    @Volatile
    private var initialized = false

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        val appCtx = context.applicationContext ?: context
        val prefs = runCatching {
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull() ?: return
        updatedAtMs = prefs.getLong(KEY_UPDATED_AT, 0L)
        val raw = prefs.getString(KEY_RATES_JSON, null)
        if (!raw.isNullOrBlank()) {
            val parsed = parseRatesJson(raw)
            if (parsed.isNotEmpty()) {
                cachedRates = QuickConversionEngine.BASELINE_RATES_PER_USD + parsed
            }
        }
        initialized = true
    }

    fun getRatesSnapshot(context: Context): Pair<Map<String, Double>, Long> {
        init(context)
        return cachedRates to updatedAtMs
    }

    fun isStale(nowMillis: Long = System.currentTimeMillis()): Boolean {
        return updatedAtMs <= 0L || (nowMillis - updatedAtMs) > QuickConversionEngine.STALE_THRESHOLD_MS
    }

    /**
     * Refreshes FX rates silently in the background (call only from Settings or app idle startup).
     */
    suspend fun refreshIfNeeded(context: Context, force: Boolean = false): Result<Long> =
        withContext(Dispatchers.IO) {
            init(context)
            val now = System.currentTimeMillis()
            if (!force && updatedAtMs > 0L && (now - updatedAtMs) < REFRESH_MIN_INTERVAL_MS) {
                return@withContext Result.success(updatedAtMs)
            }
            runCatching {
                val request = Request.Builder()
                    .url(FX_ENDPOINT)
                    .header("User-Agent", "HyperHalo")
                    .build()
                client.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}")
                    val body = resp.body?.string().orEmpty()
                    val root = JSONObject(body)
                    val ratesObj = root.optJSONObject("rates") ?: error("missing rates")
                    val nextMap = LinkedHashMap<String, Double>()
                    for (code in QuickConversionEngine.BASELINE_RATES_PER_USD.keys) {
                        val v = ratesObj.optDouble(code, Double.NaN)
                        if (!v.isNaN() && v > 0.0) {
                            nextMap[code] = v
                        }
                    }
                    if (nextMap.size < 4) error("insufficient rates")
                    val merged = QuickConversionEngine.BASELINE_RATES_PER_USD + nextMap
                    val appCtx = context.applicationContext ?: context
                    val outJson = JSONObject().apply {
                        nextMap.forEach { (k, v) -> put(k, v) }
                    }.toString()
                    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_RATES_JSON, outJson)
                        .putLong(KEY_UPDATED_AT, now)
                        .apply()
                    cachedRates = merged
                    updatedAtMs = now
                    now
                }
            }
        }

    internal fun parseRatesJson(raw: String): Map<String, Double> {
        return runCatching {
            val obj = JSONObject(raw)
            val out = LinkedHashMap<String, Double>()
            val iter = obj.keys()
            while (iter.hasNext()) {
                val key = iter.next()
                val v = obj.optDouble(key, Double.NaN)
                if (!v.isNaN() && v > 0.0) {
                    out[key] = v
                }
            }
            out
        }.getOrDefault(emptyMap())
    }
}
