package com.hyperhalo.core

import android.content.Context
import android.os.Looper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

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
    private const val MAX_RESPONSE_BYTES = 256L * 1024L

    private data class RatesSnapshot(
        val rates: Map<String, Double>,
        val updatedAtMs: Long,
        val initialized: Boolean
    )

    private val refreshMutex = Mutex()
    private val warmupScheduled = AtomicBoolean(false)

    @Volatile
    private var snapshot = RatesSnapshot(
        rates = QuickConversionEngine.BASELINE_RATES_PER_USD,
        updatedAtMs = 0L,
        initialized = false
    )

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    @Synchronized
    fun init(context: Context) {
        if (snapshot.initialized) return
        val appCtx = context.applicationContext ?: context
        val prefs = runCatching {
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull() ?: return
        val ts = prefs.getLong(KEY_UPDATED_AT, 0L)
        val raw = prefs.getString(KEY_RATES_JSON, null)
        val parsed = if (!raw.isNullOrBlank()) parseRatesJson(raw) else emptyMap()
        val rates = if (parsed.isNotEmpty()) {
            QuickConversionEngine.BASELINE_RATES_PER_USD + parsed
        } else {
            QuickConversionEngine.BASELINE_RATES_PER_USD
        }
        snapshot = RatesSnapshot(rates = rates, updatedAtMs = ts, initialized = true)
    }

    private fun triggerAsyncWarmup(context: Context) {
        if (!warmupScheduled.compareAndSet(false, true)) return
        val appCtx = context.applicationContext ?: context
        Thread({
            try {
                init(appCtx)
            } finally {
                if (!snapshot.initialized) {
                    warmupScheduled.set(false)
                }
            }
        }, "HyperHalo-FxWarmup").apply {
            isDaemon = true
            start()
        }
    }

    fun getRatesSnapshot(context: Context): Pair<Map<String, Double>, Long> {
        val current = snapshot
        if (!current.initialized) {
            val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
            val onMainThread = mainLooper != null &&
                runCatching { Looper.myLooper() === mainLooper }.getOrDefault(false)
            if (onMainThread) {
                triggerAsyncWarmup(context)
                return current.rates to current.updatedAtMs
            }
            init(context)
            val loaded = snapshot
            return loaded.rates to loaded.updatedAtMs
        }
        return current.rates to current.updatedAtMs
    }

    fun isStale(nowMillis: Long = System.currentTimeMillis()): Boolean {
        val ts = snapshot.updatedAtMs
        return ts <= 0L || nowMillis < ts || (nowMillis - ts) > QuickConversionEngine.STALE_THRESHOLD_MS
    }

    /**
     * Refreshes FX rates silently in the background (call only from Settings or app idle startup).
     */
    suspend fun refreshIfNeeded(context: Context, force: Boolean = false): Result<Long> =
        withContext(Dispatchers.IO) {
            refreshMutex.withLock {
                init(context)
                val now = System.currentTimeMillis()
                val currentUpdatedAt = snapshot.updatedAtMs
                val ageMs = now - currentUpdatedAt
                if (!force && currentUpdatedAt > 0L && ageMs in 0L until REFRESH_MIN_INTERVAL_MS) {
                    return@withLock Result.success(currentUpdatedAt)
                }
                try {
                    val request = Request.Builder()
                        .url(FX_ENDPOINT)
                        .header("User-Agent", "HyperHalo")
                        .build()
                    val body = executeCancellable(request)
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
                    snapshot = RatesSnapshot(rates = merged, updatedAtMs = now, initialized = true)
                    Result.success(now)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Result.failure(t)
                }
            }
        }

    private suspend fun executeCancellable(request: Request): String =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use { resp ->
                            if (!resp.isSuccessful) error("HTTP ${resp.code}")
                            val source = resp.body?.source() ?: error("empty response")
                            source.request(MAX_RESPONSE_BYTES)
                            val readLen = minOf(source.buffer.size, MAX_RESPONSE_BYTES)
                            source.buffer.readUtf8(readLen)
                        }
                    }
                    if (cont.isActive) cont.resumeWith(result)
                }
            })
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
