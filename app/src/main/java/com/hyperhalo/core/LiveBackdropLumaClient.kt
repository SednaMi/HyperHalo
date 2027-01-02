package com.hyperhalo.core

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import com.hyperhalo.HyperHaloApp
import com.hyperhalo.xposed.SystemServerHook
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * App-side client for real-time SurfaceFlinger region luminance updates driven by system_server
 * [SystemServerHook.ACTION_LUMA_WATCH] (using [android.view.CompositionSamplingListener]).
 */
object LiveBackdropLumaClient {

    const val WATCH_DRAG_CARD = 1
    const val WATCH_TOP_HINT = 2
    const val WATCH_DOCK_BIGBANG = 3
    const val WATCH_DOCK_COPY = 4
    const val WATCH_STASH_TRIGGER = 5
    const val WATCH_STASH_DRAG_CARD = 6
    const val WATCH_DOCK_STASH = 7
    const val WATCH_BIGBANG_TOP = 8

    private const val MOVE_THRESHOLD_PX = 20
    private const val MAX_UNACKED_PROBES = 3
    private const val NO_HOOK_PROBE_WINDOW_MS = 1_200L
    private const val NO_HOOK_BACKOFF_MS = 60_000L

    private data class PendingUpsert(
        val rect: Rect,
        val stopWindowTitle: String,
        val runnable: Runnable
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val callbacks = mutableMapOf<Int, (Float) -> Unit>()
    private val lastSentRects = mutableMapOf<Int, Rect>()
    private val lastSentStopTitles = mutableMapOf<Int, String>()
    private val lastSentMs = mutableMapOf<Int, Long>()
    private val pendingUpserts = mutableMapOf<Int, PendingUpsert>()
    private val watchGen = ConcurrentHashMap<Int, AtomicLong>()
    private val globalClearGen = AtomicLong(0L)
    private val hookConfirmed = AtomicBoolean(false)
    private var unackedProbeCount = 0
    private var firstUnackedProbeMs = 0L
    private var noHookBackoffUntilMs = 0L

    private val replyMessenger = Messenger(
        Handler(Looper.getMainLooper()) { msg: Message ->
            if (msg.what == SystemServerHook.MSG_LUMA_SAMPLE) {
                hookConfirmed.set(true)
                unackedProbeCount = 0
                firstUnackedProbeMs = 0L
                noHookBackoffUntilMs = 0L
                val watchId = msg.arg1
                val luma = (msg.arg2 / 10000f).coerceIn(0f, 1f)
                callbacks[watchId]?.invoke(luma)
                true
            } else {
                false
            }
        }
    )

    private fun nextWatchGen(watchId: Int): Long =
        watchGen.computeIfAbsent(watchId) { AtomicLong(0L) }.incrementAndGet()

    private fun shouldShortCircuitNoHook(nowMs: Long): Boolean {
        if (hookConfirmed.get() || HyperHaloApp.isModuleActivated()) {
            noHookBackoffUntilMs = 0L
            return false
        }
        if (noHookBackoffUntilMs > 0L) {
            if (nowMs < noHookBackoffUntilMs) return true
            // Cooldown expired: allow one fresh probe window.
            noHookBackoffUntilMs = 0L
            unackedProbeCount = 0
            firstUnackedProbeMs = 0L
        }
        return false
    }

    fun watch(
        context: Context,
        watchId: Int,
        rect: Rect,
        stopWindowTitle: String,
        minIntervalMs: Long = 90L,
        onLuma: (Float) -> Unit
    ) {
        if (rect.width() <= 0 || rect.height() <= 0) return
        val appCtx = context.applicationContext ?: context
        val snapshot = Rect(rect)
        val expectedClearGen = globalClearGen.get()
        val expectedWatchGen = nextWatchGen(watchId)
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post {
                if (globalClearGen.get() != expectedClearGen) return@post
                if (watchGen[watchId]?.get() != expectedWatchGen) return@post
                watchOnMain(appCtx, watchId, snapshot, stopWindowTitle, minIntervalMs, onLuma, expectedClearGen, expectedWatchGen)
            }
            return
        }
        watchOnMain(appCtx, watchId, snapshot, stopWindowTitle, minIntervalMs, onLuma, expectedClearGen, expectedWatchGen)
    }

    private fun watchOnMain(
        appCtx: Context,
        watchId: Int,
        snapshot: Rect,
        stopWindowTitle: String,
        minIntervalMs: Long,
        onLuma: (Float) -> Unit,
        expectedClearGen: Long,
        expectedWatchGen: Long
    ) {
        if (globalClearGen.get() != expectedClearGen) return
        if (watchGen[watchId]?.get() != expectedWatchGen) return
        val now = SystemClock.uptimeMillis()
        if (shouldShortCircuitNoHook(now)) return
        callbacks[watchId] = onLuma

        val prevRect = lastSentRects[watchId]
        val prevTitle = lastSentStopTitles[watchId]
        if (prevRect != null && prevTitle == stopWindowTitle && isNearSame(prevRect, snapshot)) {
            pendingUpserts.remove(watchId)?.let { mainHandler.removeCallbacks(it.runnable) }
            return
        }

        val pending = pendingUpserts[watchId]
        val lastMs = lastSentMs[watchId] ?: 0L
        val elapsed = now - lastMs

        if (elapsed >= minIntervalMs && pending == null) {
            sendUpsertNow(appCtx, watchId, snapshot, stopWindowTitle, now)
            return
        }

        if (pending != null) {
            mainHandler.removeCallbacks(pending.runnable)
        }
        val delayMs = (minIntervalMs - elapsed).coerceIn(1L, minIntervalMs)
        lateinit var run: Runnable
        run = Runnable {
            val current = pendingUpserts.remove(watchId) ?: return@Runnable
            if (globalClearGen.get() != expectedClearGen) return@Runnable
            if (watchGen[watchId]?.get() != expectedWatchGen) return@Runnable
            if (callbacks[watchId] == null) return@Runnable
            val fireNow = SystemClock.uptimeMillis()
            if (shouldShortCircuitNoHook(fireNow)) return@Runnable
            sendUpsertNow(appCtx, watchId, current.rect, current.stopWindowTitle, fireNow)
        }
        pendingUpserts[watchId] = PendingUpsert(snapshot, stopWindowTitle, run)
        mainHandler.postDelayed(run, delayMs)
    }

    fun unwatch(context: Context, watchId: Int) {
        val appCtx = context.applicationContext ?: context
        val expectedClearGen = globalClearGen.get()
        val expectedWatchGen = nextWatchGen(watchId)
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post {
                if (globalClearGen.get() != expectedClearGen) return@post
                if (watchGen[watchId]?.get() != expectedWatchGen) return@post
                unwatchOnMain(appCtx, watchId)
            }
            return
        }
        unwatchOnMain(appCtx, watchId)
    }

    private fun unwatchOnMain(appCtx: Context, watchId: Int) {
        pendingUpserts.remove(watchId)?.let { mainHandler.removeCallbacks(it.runnable) }
        callbacks.remove(watchId)
        val hadRemote = lastSentRects.remove(watchId) != null
        lastSentStopTitles.remove(watchId)
        lastSentMs.remove(watchId)
        if (!hadRemote) return
        if (shouldShortCircuitNoHook(SystemClock.uptimeMillis())) return
        runCatching {
            val intent = Intent(SystemServerHook.ACTION_LUMA_WATCH).apply {
                setPackage(appCtx.packageName)
                putExtra("op", "remove")
                putExtra("watch_id", watchId)
            }
            appCtx.sendBroadcast(intent)
        }
    }

    fun clearAll(context: Context) {
        val appCtx = context.applicationContext ?: context
        val expectedClearGen = globalClearGen.incrementAndGet()
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post {
                if (globalClearGen.get() != expectedClearGen) return@post
                clearAllOnMain(appCtx)
            }
            return
        }
        clearAllOnMain(appCtx)
    }

    private fun clearAllOnMain(appCtx: Context) {
        pendingUpserts.values.forEach { mainHandler.removeCallbacks(it.runnable) }
        pendingUpserts.clear()
        callbacks.clear()
        val hadAnyRemote = lastSentRects.isNotEmpty()
        lastSentRects.clear()
        lastSentStopTitles.clear()
        lastSentMs.clear()
        if (!hadAnyRemote) return
        if (shouldShortCircuitNoHook(SystemClock.uptimeMillis())) return
        runCatching {
            val intent = Intent(SystemServerHook.ACTION_LUMA_WATCH).apply {
                setPackage(appCtx.packageName)
                putExtra("op", "clear_all")
            }
            appCtx.sendBroadcast(intent)
        }
    }

    private fun sendUpsertNow(
        appCtx: Context,
        watchId: Int,
        rect: Rect,
        stopWindowTitle: String,
        nowMs: Long
    ) {
        if (!hookConfirmed.get() && !HyperHaloApp.isModuleActivated()) {
            if (firstUnackedProbeMs == 0L) {
                firstUnackedProbeMs = nowMs
            }
            unackedProbeCount++
            if (unackedProbeCount > MAX_UNACKED_PROBES &&
                nowMs - firstUnackedProbeMs >= NO_HOOK_PROBE_WINDOW_MS
            ) {
                noHookBackoffUntilMs = nowMs + NO_HOOK_BACKOFF_MS
                return
            }
        }
        lastSentRects[watchId] = Rect(rect)
        lastSentStopTitles[watchId] = stopWindowTitle
        lastSentMs[watchId] = nowMs
        runCatching {
            val intent = Intent(SystemServerHook.ACTION_LUMA_WATCH).apply {
                setPackage(appCtx.packageName)
                putExtra("op", "upsert")
                putExtra("watch_id", watchId)
                putExtra("left", rect.left)
                putExtra("top", rect.top)
                putExtra("right", rect.right)
                putExtra("bottom", rect.bottom)
                putExtra("stop_title", stopWindowTitle)
                putExtra("messenger", replyMessenger)
            }
            appCtx.sendBroadcast(intent)
        }
    }

    private fun isNearSame(a: Rect, b: Rect): Boolean {
        return abs(a.left - b.left) < MOVE_THRESHOLD_PX &&
            abs(a.top - b.top) < MOVE_THRESHOLD_PX &&
            abs(a.right - b.right) < MOVE_THRESHOLD_PX &&
            abs(a.bottom - b.bottom) < MOVE_THRESHOLD_PX
    }
}
