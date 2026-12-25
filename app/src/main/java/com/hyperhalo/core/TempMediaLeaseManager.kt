package com.hyperhalo.core

import java.util.concurrent.atomic.AtomicLong

/**
 * Single-lock, reference-counted lifecycle manager for temporary MediaStore URIs.
 *
 * Eliminates:
 * - Premature deletion during active drags (indefinite drag lease, extended 15s after DRAG_ENDED)
 * - Premature deletion while picking recipients in WeChat/QQ (60s share lease)
 * - Premature deletion of clipboard images (120s clipboard lease) or canceled-drag deleting a
 *   URI still held by clipboard/share
 * - Cache-hit vs. prune-thread TOCTOU races via unified `mediaLifecycleLock`
 */
class TempMediaLeaseManager(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val maxCacheEntries: Int = DEFAULT_CACHE_MAX
) {

    enum class LeasePurpose {
        DRAG_ACTIVE,
        SHARE,
        CLIPBOARD
    }

    data class LeaseToken(
        val id: String,
        val uriString: String,
        val purpose: LeasePurpose
    )

    data class ReleaseDecision(
        val shouldDeleteNow: Boolean,
        val nextCleanupDelayMs: Long?
    )

    private data class LeaseEntry(
        val purpose: LeasePurpose,
        val expiresAtMs: Long,
        val indefinite: Boolean
    )

    private val mediaLifecycleLock = Any()
    private val tokenSeq = AtomicLong(0L)
    private val uriCache = object : LinkedHashMap<String, String>(maxCacheEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > maxCacheEntries
    }
    private val activeLeases = HashMap<String, MutableMap<String, LeaseEntry>>()
    private val deletingUris = HashSet<String>()
    private val recentDeletedUris = HashMap<String, Long>()

    fun defaultTtlFor(purpose: LeasePurpose): Long = when (purpose) {
        LeasePurpose.DRAG_ACTIVE -> DRAG_POST_DROP_TTL_MS
        LeasePurpose.SHARE -> SHARE_TTL_MS
        LeasePurpose.CLIPBOARD -> CLIPBOARD_TTL_MS
    }

    /**
     * Atomically checks cache, verifies readability under `mediaLifecycleLock`, and acquires a
     * lease before releasing the lock so no concurrent cleanup can delete the URI in between.
     */
    fun lookupCachedAndAcquire(
        cacheKey: String,
        purpose: LeasePurpose,
        ttlMs: Long = defaultTtlFor(purpose),
        isReadable: (String) -> Boolean
    ): Pair<String, LeaseToken>? = synchronized(mediaLifecycleLock) {
        val now = clockMs()
        pruneRecentDeletedLocked(now)
        val cachedUri = uriCache[cacheKey] ?: return@synchronized null
        if (cachedUri in deletingUris || cachedUri in recentDeletedUris) {
            uriCache.remove(cacheKey)
            return@synchronized null
        }
        val readable = runCatching { isReadable(cachedUri) }.getOrDefault(false)
        if (!readable) {
            uriCache.remove(cacheKey)
            return@synchronized null
        }
        val token = acquireLeaseLocked(cachedUri, purpose, ttlMs, now)
        cachedUri to token
    }

    /**
     * Registers a newly published MediaStore URI in cache and immediately acquires its initial lease.
     */
    fun registerPublishedAndAcquire(
        cacheKey: String,
        uriString: String,
        purpose: LeasePurpose,
        ttlMs: Long = defaultTtlFor(purpose)
    ): LeaseToken = synchronized(mediaLifecycleLock) {
        val now = clockMs()
        recentDeletedUris.remove(uriString)
        deletingUris.remove(uriString)
        uriCache[cacheKey] = uriString
        acquireLeaseLocked(uriString, purpose, ttlMs, now)
    }

    fun acquireLease(
        uriString: String,
        purpose: LeasePurpose,
        ttlMs: Long = defaultTtlFor(purpose)
    ): LeaseToken = synchronized(mediaLifecycleLock) {
        acquireLeaseLocked(uriString, purpose, ttlMs, clockMs())
    }

    /**
     * Releases [token]. If [extendTtlMs] > 0, replaces it with a bounded post-action lease
     * (e.g. 15s after DRAG_ENDED) so receiver apps can finish async import.
     *
     * Never authorizes immediate deletion if any other active lease (e.g. clipboard or share)
     * still holds [token.uriString].
     */
    fun releaseLease(token: LeaseToken, extendTtlMs: Long = 0L): ReleaseDecision =
        synchronized(mediaLifecycleLock) {
            val now = clockMs()
            pruneRecentDeletedLocked(now)
            val map = activeLeases[token.uriString]
            if (extendTtlMs > 0L) {
                if (token.uriString in deletingUris || token.uriString in recentDeletedUris) {
                    return@synchronized ReleaseDecision(shouldDeleteNow = false, nextCleanupDelayMs = null)
                }
                if (map == null || !map.containsKey(token.id)) {
                    pruneExpiredLeasesLocked(token.uriString, now)
                    return@synchronized ReleaseDecision(
                        shouldDeleteNow = false,
                        nextCleanupDelayMs = effectiveRemainingMsLocked(token.uriString, now)
                    )
                }
                map[token.id] = LeaseEntry(
                    purpose = token.purpose,
                    expiresAtMs = now + extendTtlMs,
                    indefinite = false
                )
                pruneExpiredLeasesLocked(token.uriString, now)
                return@synchronized ReleaseDecision(
                    shouldDeleteNow = false,
                    nextCleanupDelayMs = effectiveRemainingMsLocked(token.uriString, now)
                )
            }
            map?.remove(token.id)
            pruneExpiredLeasesLocked(token.uriString, now)
            val remaining = effectiveRemainingMsLocked(token.uriString, now)
            if (remaining == null) {
                ReleaseDecision(shouldDeleteNow = true, nextCleanupDelayMs = null)
            } else {
                ReleaseDecision(shouldDeleteNow = false, nextCleanupDelayMs = remaining)
            }
        }

    fun hasActiveLease(uriString: String): Boolean = synchronized(mediaLifecycleLock) {
        val now = clockMs()
        pruneExpiredLeasesLocked(uriString, now)
        !activeLeases[uriString].isNullOrEmpty()
    }

    /**
     * Returns remaining milliseconds until all active leases for [uriString] expire,
     * [Long.MAX_VALUE] if an indefinite (active drag) lease is held, or `null` if no active leases.
     */
    fun effectiveRemainingMs(uriString: String): Long? = synchronized(mediaLifecycleLock) {
        val now = clockMs()
        pruneExpiredLeasesLocked(uriString, now)
        effectiveRemainingMsLocked(uriString, now)
    }

    /**
     * Atomically checks whether [uriString] is eligible for deletion and claims it in `deletingUris`.
     * Returns `false` if any unexpired or indefinite lease is active (unless [force] is true),
     * or if another thread is already deleting / recently deleted it.
     */
    fun tryBeginDelete(uriString: String, force: Boolean = false): Boolean =
        synchronized(mediaLifecycleLock) {
            val now = clockMs()
            pruneRecentDeletedLocked(now)
            pruneExpiredLeasesLocked(uriString, now)
            if (uriString in recentDeletedUris || uriString in deletingUris) {
                return@synchronized false
            }
            val leases = activeLeases[uriString]
            if (!force && !leases.isNullOrEmpty()) {
                return@synchronized false
            }
            deletingUris.add(uriString)
            true
        }

    fun finishDelete(uriString: String, deletedOrGone: Boolean) = synchronized(mediaLifecycleLock) {
        deletingUris.remove(uriString)
        if (deletedOrGone) {
            recentDeletedUris[uriString] = clockMs()
            uriCache.entries.removeAll { it.value == uriString }
            activeLeases.remove(uriString)
        }
    }

    fun cachedUriForKey(cacheKey: String): String? = synchronized(mediaLifecycleLock) {
        uriCache[cacheKey]
    }

    fun resetForTesting() = synchronized(mediaLifecycleLock) {
        uriCache.clear()
        activeLeases.clear()
        deletingUris.clear()
        recentDeletedUris.clear()
        tokenSeq.set(0L)
    }

    private fun acquireLeaseLocked(
        uriString: String,
        purpose: LeasePurpose,
        ttlMs: Long,
        now: Long
    ): LeaseToken {
        pruneExpiredLeasesLocked(uriString, now)
        val id = "lease_${tokenSeq.incrementAndGet()}"
        val indefinite = purpose == LeasePurpose.DRAG_ACTIVE
        val expiresAt = if (indefinite) Long.MAX_VALUE else now + ttlMs.coerceAtLeast(200L)
        val map = activeLeases.getOrPut(uriString) { LinkedHashMap() }
        map[id] = LeaseEntry(purpose = purpose, expiresAtMs = expiresAt, indefinite = indefinite)
        return LeaseToken(id = id, uriString = uriString, purpose = purpose)
    }

    private fun pruneExpiredLeasesLocked(uriString: String, now: Long) {
        val map = activeLeases[uriString] ?: return
        val it = map.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next().value
            if (!entry.indefinite && now >= entry.expiresAtMs) {
                it.remove()
            }
        }
        if (map.isEmpty()) {
            activeLeases.remove(uriString)
        }
    }

    private fun effectiveRemainingMsLocked(uriString: String, now: Long): Long? {
        val map = activeLeases[uriString] ?: return null
        if (map.isEmpty()) return null
        var maxRemaining = 0L
        for (entry in map.values) {
            if (entry.indefinite) return Long.MAX_VALUE
            val rem = (entry.expiresAtMs - now).coerceAtLeast(0L)
            if (rem > maxRemaining) maxRemaining = rem
        }
        return maxRemaining.coerceAtLeast(200L)
    }

    private fun pruneRecentDeletedLocked(now: Long) {
        if (recentDeletedUris.size <= 64) return
        val cutoff = now - 60_000L
        recentDeletedUris.entries.removeAll { it.value < cutoff }
    }

    companion object {
        const val DRAG_POST_DROP_TTL_MS = 15_000L
        const val SHARE_TTL_MS = 60_000L
        const val CLIPBOARD_TTL_MS = 120_000L
        const val CANCELED_DROP_TTL_MS = 0L
        private const val DEFAULT_CACHE_MAX = 24

        val default = TempMediaLeaseManager()
    }
}
