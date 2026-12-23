package com.hyperhalo.core

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import com.hyperhalo.xposed.SystemServerHook
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Captures a lightweight screen luminance grid for adaptive text card contrast:
 * 1. Fast path via system_server [SystemServerHook.ACTION_SYSTEM_LUMA_MAP] (~5-15ms, no root needed).
 * 2. Fallback via `su -c screencap` streaming raw RGBA directly into [BackdropContrastResolver.parseRawScreencapToLumaGrid].
 */
object ScreenBackdropSampler {

    private const val SYSTEM_BRIDGE_TIMEOUT_MS = 140L
    private const val SYSTEM_BRIDGE_COOLDOWN_MS = 30_000L
    private const val SCREENCAP_TIMEOUT_MS = 2500L

    @Volatile
    private var systemBridgeCooldownUntilMs: Long = 0L

    private val errDrainExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HyperHalo-ScreencapErr").apply { isDaemon = true }
    }
    private val watchdogExecutor = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "HyperHalo-ScreencapWatchdog").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    private val replyThread: HandlerThread by lazy {
        HandlerThread("HyperHalo-LumaReply").apply {
            isDaemon = true
            start()
        }
    }

    suspend fun captureLumaGrid(context: Context): BackdropContrastResolver.LumaGrid? {
        val now = SystemClock.uptimeMillis()
        if (now >= systemBridgeCooldownUntilMs) {
            val fromSystem = captureViaSystemBridge(context)
            if (fromSystem != null) {
                systemBridgeCooldownUntilMs = 0L
                return fromSystem
            }
            systemBridgeCooldownUntilMs = now + SYSTEM_BRIDGE_COOLDOWN_MS
        }
        return captureViaRootScreencap()
    }

    private suspend fun captureViaSystemBridge(context: Context): BackdropContrastResolver.LumaGrid? {
        val deferred = CompletableDeferred<BackdropContrastResolver.LumaGrid?>()
        val handler = Handler(replyThread.looper) { msg: Message ->
            val bundle = msg.data
            val ok = msg.what == 1 && bundle.getBoolean("ok", false)
            if (!ok) {
                deferred.complete(null)
                return@Handler true
            }
            val w = bundle.getInt("width", 0)
            val h = bundle.getInt("height", 0)
            val sw = bundle.getInt("screen_w", 0)
            val sh = bundle.getInt("screen_h", 0)
            val luma = bundle.getByteArray("luma")
            if (w > 0 && h > 0 && sw > 0 && sh > 0 && luma != null && luma.size >= w * h) {
                deferred.complete(BackdropContrastResolver.LumaGrid(w, h, sw, sh, luma))
            } else {
                deferred.complete(null)
            }
            true
        }
        val replyMessenger = Messenger(handler)
        val appCtx = context.applicationContext ?: context
        val sent = runCatching {
            val intent = Intent(SystemServerHook.ACTION_SYSTEM_LUMA_MAP).apply {
                setPackage(appCtx.packageName)
                putExtra("messenger", replyMessenger)
            }
            appCtx.sendBroadcast(intent)
            true
        }.getOrDefault(false)
        if (!sent) return null

        return withTimeoutOrNull(SYSTEM_BRIDGE_TIMEOUT_MS) {
            deferred.await()
        }
    }

    private suspend fun captureViaRootScreencap(): BackdropContrastResolver.LumaGrid? =
        withContext(Dispatchers.IO) {
            var process: Process? = null
            var killTask: java.util.concurrent.ScheduledFuture<*>? = null
            try {
                val proc = ProcessBuilder("su", "-c", "screencap")
                    .redirectErrorStream(false)
                    .start()
                process = proc
                killTask = watchdogExecutor.schedule({
                    runCatching { proc.destroyForcibly() }
                }, SCREENCAP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                val errStream = proc.errorStream
                errDrainExecutor.execute {
                    runCatching {
                        errStream.use { input ->
                            val buf = ByteArray(1024)
                            while (input.read(buf) > 0) {
                                // discard
                            }
                        }
                    }
                }
                val grid = proc.inputStream.use { input ->
                    BackdropContrastResolver.parseRawScreencapToLumaGrid(input, step = 16)
                }
                val finished = proc.waitFor(400L, TimeUnit.MILLISECONDS)
                if (!finished) {
                    proc.destroyForcibly()
                }
                grid
            } catch (_: Throwable) {
                null
            } finally {
                killTask?.cancel(false)
                runCatching { process?.destroyForcibly() }
            }
        }
}
