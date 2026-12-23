package com.hyperhalo.core

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import com.hyperhalo.xposed.SystemServerHook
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

    private const val MOVE_THRESHOLD_PX = 8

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

    private val replyMessenger = Messenger(
        Handler(Looper.getMainLooper()) { msg: Message ->
            if (msg.what == SystemServerHook.MSG_LUMA_SAMPLE) {
                val watchId = msg.arg1
                val luma = (msg.arg2 / 10000f).coerceIn(0f, 1f)
                callbacks[watchId]?.invoke(luma)
                true
            } else {
                false
            }
        }
    )

    fun watch(
        context: Context,
        watchId: Int,
        rect: Rect,
        stopWindowTitle: String,
        minIntervalMs: Long = 35L,
        onLuma: (Float) -> Unit
    ) {
        if (rect.width() <= 0 || rect.height() <= 0) return
        val appCtx = context.applicationContext ?: context
        val snapshot = Rect(rect)
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { watch(appCtx, watchId, snapshot, stopWindowTitle, minIntervalMs, onLuma) }
            return
        }
        callbacks[watchId] = onLuma

        val prevRect = lastSentRects[watchId]
        val prevTitle = lastSentStopTitles[watchId]
        if (prevRect != null && prevTitle == stopWindowTitle && isNearSame(prevRect, snapshot)) {
            pendingUpserts.remove(watchId)?.let { mainHandler.removeCallbacks(it.runnable) }
            return
        }

        val pending = pendingUpserts[watchId]
        val now = SystemClock.uptimeMillis()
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
            if (callbacks[watchId] == null) return@Runnable
            sendUpsertNow(appCtx, watchId, current.rect, current.stopWindowTitle, SystemClock.uptimeMillis())
        }
        pendingUpserts[watchId] = PendingUpsert(snapshot, stopWindowTitle, run)
        mainHandler.postDelayed(run, delayMs)
    }

    fun unwatch(context: Context, watchId: Int) {
        val appCtx = context.applicationContext ?: context
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { unwatch(appCtx, watchId) }
            return
        }
        pendingUpserts.remove(watchId)?.let { mainHandler.removeCallbacks(it.runnable) }
        callbacks.remove(watchId)
        lastSentRects.remove(watchId)
        lastSentStopTitles.remove(watchId)
        lastSentMs.remove(watchId)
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
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { clearAll(appCtx) }
            return
        }
        pendingUpserts.values.forEach { mainHandler.removeCallbacks(it.runnable) }
        pendingUpserts.clear()
        callbacks.clear()
        lastSentRects.clear()
        lastSentStopTitles.clear()
        lastSentMs.clear()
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
