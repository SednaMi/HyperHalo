package com.hyperhalo.core

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.Message
import android.os.Messenger
import com.hyperhalo.xposed.SystemServerHook
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

/**
 * Captures a lightweight screen luminance grid for adaptive text card contrast:
 * 1. Fast path via system_server [SystemServerHook.ACTION_SYSTEM_LUMA_MAP] (~5-15ms, no root needed).
 * 2. Fallback via `su -c screencap` streaming raw RGBA directly into [BackdropContrastResolver.parseRawScreencapToLumaGrid].
 */
object ScreenBackdropSampler {

    private const val SYSTEM_BRIDGE_TIMEOUT_MS = 140L
    private const val SCREENCAP_TIMEOUT_SEC = 2500L

    @Volatile
    private var systemBridgeSupported: Boolean? = null

    private val replyThread: HandlerThread by lazy {
        HandlerThread("HyperHalo-LumaReply").apply {
            isDaemon = true
            start()
        }
    }

    suspend fun captureLumaGrid(context: Context): BackdropContrastResolver.LumaGrid? {
        if (systemBridgeSupported != false) {
            val fromSystem = captureViaSystemBridge(context)
            if (fromSystem != null) {
                systemBridgeSupported = true
                return fromSystem
            }
            if (systemBridgeSupported == null) {
                systemBridgeSupported = false
            }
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
            try {
                process = ProcessBuilder("su", "-c", "screencap")
                    .redirectErrorStream(false)
                    .start()
                val errStream = process.errorStream
                Thread({
                    runCatching { errStream.use { it.readBytes() } }
                }, "HyperHalo-ScreencapErr").apply {
                    isDaemon = true
                    start()
                }
                val grid = process.inputStream.use { input ->
                    BackdropContrastResolver.parseRawScreencapToLumaGrid(input, step = 16)
                }
                val finished = process.waitFor(SCREENCAP_TIMEOUT_SEC, TimeUnit.MILLISECONDS)
                if (!finished) {
                    process.destroyForcibly()
                }
                grid
            } catch (_: Throwable) {
                process?.destroyForcibly()
                null
            }
        }
}
