package com.hyperhalo.core

import android.content.Context
import android.content.SharedPreferences
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.Executors
import kotlin.math.pow

/**
 * Lightweight, zero-config local habit memory that gently promotes the top 1-2 apps
 * a user repeatedly sends content to from a specific source app + payload kind
 * (text vs. image), with exponential time decay and bounded storage.
 */
object PortalUsageMemory {
    const val PREFS_NAME = "hyperhalo_usage_memory"
    private const val KEY_STATE_JSON = "usage_memory_v1"

    const val HALF_LIFE_MS = 14L * 24L * 3600L * 1000L
    const val BOOST_THRESHOLD = 1.8
    const val DEFAULT_MAX_BOOST = 2
    const val MAX_RULES_PER_BUCKET = 12
    const val MAX_BUCKETS = 40

    val IGNORED_RULE_IDS: Set<String> = setOf("bigbang", "copy", "stash")

    private val lock = Any()
    private val tracker = UsageMemoryTracker()
    @Volatile
    private var loaded = false

    private val persistExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HyperHalo-UsageMemory").apply { isDaemon = true }
    }

    private fun prefs(context: Context): SharedPreferences? {
        val appCtx = context.applicationContext ?: context
        return runCatching { appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }.getOrNull()
    }

    private fun ensureLoadedLocked(context: Context) {
        if (loaded) return
        loaded = true
        val raw = runCatching { prefs(context)?.getString(KEY_STATE_JSON, null) }.getOrNull()
        tracker.loadFromJson(raw)
    }

    fun recordUsage(
        context: Context,
        sourcePackage: String,
        isImage: Boolean,
        ruleId: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (ruleId.isBlank() || ruleId in IGNORED_RULE_IDS) return
        val snapshot: String?
        synchronized(lock) {
            ensureLoadedLocked(context)
            val changed = tracker.record(sourcePackage, isImage, ruleId, nowMs)
            snapshot = if (changed) tracker.toJson() else null
        }
        if (snapshot != null) {
            val sp = prefs(context) ?: return
            persistExecutor.execute {
                runCatching { sp.edit().putString(KEY_STATE_JSON, snapshot).apply() }
            }
        }
    }

    fun topBoostedRuleIds(
        context: Context,
        sourcePackage: String,
        isImage: Boolean,
        maxBoost: Int = DEFAULT_MAX_BOOST,
        nowMs: Long = System.currentTimeMillis()
    ): List<String> {
        if (maxBoost <= 0) return emptyList()
        synchronized(lock) {
            ensureLoadedLocked(context)
            return tracker.topBoosted(sourcePackage, isImage, maxBoost, nowMs)
        }
    }

    /**
     * Pure JVM-testable habit tracker with exponential time decay and bounded bucket/rule eviction.
     */
    internal class UsageMemoryTracker(
        private val halfLifeMs: Long = HALF_LIFE_MS,
        private val boostThreshold: Double = BOOST_THRESHOLD,
        private val maxRulesPerBucket: Int = MAX_RULES_PER_BUCKET,
        private val maxBuckets: Int = MAX_BUCKETS
    ) {
        @Serializable
        data class Entry(
            val score: Double,
            val updatedAtMs: Long
        )

        @Serializable
        private data class PersistedState(
            val buckets: Map<String, Map<String, Entry>> = emptyMap()
        )

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        private val buckets = LinkedHashMap<String, MutableMap<String, Entry>>()

        fun bucketKey(sourcePackage: String, isImage: Boolean): String {
            val pkg = sourcePackage.trim()
            return "$pkg|${if (isImage) "IMG" else "TXT"}"
        }

        fun record(
            sourcePackage: String,
            isImage: Boolean,
            ruleId: String,
            nowMs: Long
        ): Boolean {
            val cleanRule = ruleId.trim()
            if (cleanRule.isEmpty() || cleanRule in IGNORED_RULE_IDS) return false

            val key = bucketKey(sourcePackage, isImage)
            val bucket = buckets.getOrPut(key) { LinkedHashMap() }
            val existing = bucket[cleanRule]
            val decayed = if (existing != null) decayedScore(existing, nowMs) else 0.0
            bucket[cleanRule] = Entry(score = decayed + 1.0, updatedAtMs = nowMs)

            // Evict lowest-value rules inside this bucket if over limit
            if (bucket.size > maxRulesPerBucket) {
                val keep = bucket.entries
                    .sortedWith(
                        compareByDescending<Map.Entry<String, Entry>> { decayedScore(it.value, nowMs) }
                            .thenByDescending { it.value.updatedAtMs }
                            .thenBy { it.key }
                    )
                    .take(maxRulesPerBucket)
                    .map { it.key to it.value }
                bucket.clear()
                for ((k, v) in keep) {
                    bucket[k] = v
                }
            }

            // Evict oldest buckets if over limit
            while (buckets.size > maxBuckets) {
                val oldestKey = buckets.entries.minByOrNull { (_, map) ->
                    map.values.maxOfOrNull { it.updatedAtMs } ?: Long.MIN_VALUE
                }?.key ?: break
                buckets.remove(oldestKey)
            }
            return true
        }

        fun topBoosted(
            sourcePackage: String,
            isImage: Boolean,
            maxBoost: Int = DEFAULT_MAX_BOOST,
            nowMs: Long
        ): List<String> {
            if (maxBoost <= 0) return emptyList()
            val bucket = buckets[bucketKey(sourcePackage, isImage)] ?: return emptyList()
            return bucket.entries
                .asSequence()
                .filter { it.key !in IGNORED_RULE_IDS }
                .map { (id, entry) -> Triple(id, decayedScore(entry, nowMs), entry.updatedAtMs) }
                .filter { it.second >= boostThreshold }
                .sortedWith(
                    compareByDescending<Triple<String, Double, Long>> { it.second }
                        .thenByDescending { it.third }
                        .thenBy { it.first }
                )
                .take(maxBoost)
                .map { it.first }
                .toList()
        }

        fun bucketCount(): Int = buckets.size

        fun ruleCount(sourcePackage: String, isImage: Boolean): Int =
            buckets[bucketKey(sourcePackage, isImage)]?.size ?: 0

        fun toJson(): String = json.encodeToString(PersistedState(buckets = buckets))

        fun loadFromJson(raw: String?) {
            buckets.clear()
            if (raw.isNullOrBlank()) return
            val parsed = runCatching { json.decodeFromString<PersistedState>(raw) }.getOrNull() ?: return
            for ((bucketKey, rules) in parsed.buckets) {
                if (buckets.size >= maxBuckets) break
                val filtered = LinkedHashMap<String, Entry>()
                for ((ruleId, entry) in rules) {
                    if (ruleId.isNotBlank() && ruleId !in IGNORED_RULE_IDS && entry.score.isFinite() && entry.score > 0.0) {
                        filtered[ruleId] = entry
                    }
                    if (filtered.size >= maxRulesPerBucket) break
                }
                if (filtered.isNotEmpty()) {
                    buckets[bucketKey] = filtered
                }
            }
        }

        private fun decayedScore(entry: Entry, nowMs: Long): Double {
            if (halfLifeMs <= 0L) return entry.score
            val elapsed = (nowMs - entry.updatedAtMs).coerceAtLeast(0L)
            return entry.score * 0.5.pow(elapsed.toDouble() / halfLifeMs.toDouble())
        }
    }
}
