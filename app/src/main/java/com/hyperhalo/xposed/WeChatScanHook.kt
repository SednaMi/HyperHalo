package com.hyperhalo.xposed

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import com.hyperhalo.core.HyperFreeformLauncher
import io.github.libxposed.api.XposedInterface
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hooks WeChat's Activity lifecycle to automatically feed a staged QR image into
 * `BaseScanUI.onActivityResult(4660, RESULT_OK, Intent)` when launched via HyperHalo's
 * "微信扫码" secondary capsule action.
 */
object WeChatScanHook {

    private const val TAG = "HyperHalo.WeChatScan"
    private const val PKG_WECHAT = "com.tencent.mm"
    private const val SHORTCUT_ACTIVITY = "com.tencent.mm.ui.ShortCutDispatchActivity"
    private const val LAUNCHER_ACTIVITY = "com.tencent.mm.ui.LauncherUI"
    private const val BASE_SCAN_UI = "com.tencent.mm.plugin.scanner.ui.BaseScanUI"
    private const val SHARE_IMG_UI = "com.tencent.mm.ui.tools.ShareImgUI"
    private const val REQ_CODE_SCAN_GALLERY = 4660
    private const val PENDING_TTL_MS = 15_000L
    private const val CAPTION_TTL_MS = 25_000L
    private const val DISPATCH_DELAY_MS = 350L
    private const val BREADCRUMB_FILE = "hyperhalo_pending_qr.txt"
    private const val QR_DIR_NAME = "hyperhalo_qr"
    private const val QR_FILE_PREFIX = "hyperhalo_qr_"
    private const val MAX_QR_BYTES = 16 * 1024 * 1024

    private val installed = AtomicBoolean(false)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hyperhalo-wechat-qr").apply { isDaemon = true }
    }

    @Volatile
    private var pendingScanPath: String? = null

    @Volatile
    private var pendingScanUptimeMs: Long = 0L

    @Volatile
    private var pendingShareCaption: String? = null

    @Volatile
    private var pendingShareCaptionUptimeMs: Long = 0L

    fun install(xposed: XposedInterface, pkgName: String) {
        if (pkgName != PKG_WECHAT) return
        if (!installed.compareAndSet(false, true)) return

        runCatching {
            val activityClass = Activity::class.java
            XposedReflect.hookMethod(
                xposed,
                activityClass,
                "onCreate",
                Bundle::class.java
            ) { chain ->
                val activity = chain.thisObject as? Activity
                if (activity != null && isTargetActivity(activity.javaClass.name)) {
                    runCatching { stageImageFromIntent(xposed, activity, activity.intent) }
                }
                chain.proceed()
            }

            XposedReflect.hookMethod(
                xposed,
                activityClass,
                "onNewIntent",
                Intent::class.java
            ) { chain ->
                val activity = chain.thisObject as? Activity
                val intent = chain.getArg(0) as? Intent
                if (activity != null && isTargetActivity(activity.javaClass.name)) {
                    runCatching { stageImageFromIntent(xposed, activity, intent) }
                }
                chain.proceed()
            }

            XposedReflect.hookMethod(
                xposed,
                activityClass,
                "onResume"
            ) { chain ->
                val res = chain.proceed()
                val activity = chain.thisObject as? Activity
                if (activity != null && activity.javaClass.name == BASE_SCAN_UI) {
                    runCatching { maybeDispatchPendingScan(xposed, activity) }
                }
                res
            }

            XposedReflect.hookMethod(
                xposed,
                Dialog::class.java,
                "show"
            ) { chain ->
                if (pendingShareCaption == null) {
                    return@hookMethod chain.proceed()
                }
                val res = chain.proceed()
                val dialog = chain.thisObject as? Dialog
                if (dialog != null) {
                    runCatching { maybeFillPendingShareCaption(xposed, dialog) }
                }
                res
            }

            XposedReflect.logInfo(xposed, TAG, "installed in $pkgName")
        }.onFailure { err ->
            installed.set(false)
            XposedReflect.logWarn(xposed, TAG, "install failed in $pkgName: ${err.message}")
        }
    }

    private fun isTargetActivity(className: String): Boolean =
        className == SHORTCUT_ACTIVITY ||
            className == LAUNCHER_ACTIVITY ||
            className == BASE_SCAN_UI ||
            className == SHARE_IMG_UI

    private fun stageImageFromIntent(xposed: XposedInterface, activity: Activity, intent: Intent?) {
        val caption = intent?.getStringExtra(HyperFreeformLauncher.EXTRA_WECHAT_SHARE_CAPTION)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (caption != null) {
            runCatching { intent.removeExtra(HyperFreeformLauncher.EXTRA_WECHAT_SHARE_CAPTION) }
            pendingShareCaption = caption
            pendingShareCaptionUptimeMs = SystemClock.uptimeMillis()
            XposedReflect.logInfo(xposed, TAG, "captured pending share caption (${caption.length} chars)")
        }

        val uriStr = intent?.getStringExtra(HyperFreeformLauncher.EXTRA_WECHAT_SCAN_IMAGE_URI)
            ?.takeIf { it.isNotBlank() } ?: return
        runCatching { intent.removeExtra(HyperFreeformLauncher.EXTRA_WECHAT_SCAN_IMAGE_URI) }

        val uri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return
        val cacheDir = activity.cacheDir ?: return
        val appCtx = activity.applicationContext ?: activity
        ioExecutor.execute {
            runCatching {
                val rawBytes = appCtx.contentResolver.openInputStream(uri)?.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_QR_BYTES) return@use null
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
                if (rawBytes == null || rawBytes.isEmpty()) {
                    XposedReflect.logWarn(xposed, TAG, "failed to read QR image from $uriStr")
                    return@runCatching
                }

                val (finalBytes, ext) = normalizeForWeChatDecoder(rawBytes) ?: run {
                    XposedReflect.logWarn(xposed, TAG, "failed to decode QR image bytes (${rawBytes.size}B)")
                    return@runCatching
                }

                val qrDir = File(cacheDir, QR_DIR_NAME).apply { mkdirs() }
                pruneOldQrFiles(qrDir)
                val outFile = File(qrDir, "$QR_FILE_PREFIX${System.currentTimeMillis()}.$ext")
                outFile.writeBytes(finalBytes)

                val nowUptime = SystemClock.uptimeMillis()
                pendingScanPath = outFile.absolutePath
                pendingScanUptimeMs = nowUptime
                runCatching {
                    File(cacheDir, BREADCRUMB_FILE).writeText("${System.currentTimeMillis()}\n${outFile.absolutePath}")
                }
                XposedReflect.logInfo(xposed, TAG, "staged QR scan image -> ${outFile.absolutePath} (${finalBytes.size}B)")
            }.onFailure { err ->
                XposedReflect.logWarn(xposed, TAG, "stageImageFromIntent async failed: ${err.message}")
            }
        }
    }

    private fun maybeFillPendingShareCaption(xposed: XposedInterface, dialog: Dialog) {
        val caption = pendingShareCaption ?: return
        val ageMs = SystemClock.uptimeMillis() - pendingShareCaptionUptimeMs
        if (ageMs > CAPTION_TTL_MS) {
            pendingShareCaption = null
            pendingShareCaptionUptimeMs = 0L
            return
        }
        mainHandler.postDelayed({
            runCatching {
                val activeCaption = pendingShareCaption ?: return@runCatching
                if (SystemClock.uptimeMillis() - pendingShareCaptionUptimeMs > CAPTION_TTL_MS) {
                    pendingShareCaption = null
                    pendingShareCaptionUptimeMs = 0L
                    return@runCatching
                }
                if (!dialog.isShowing) return@runCatching
                val decor = dialog.window?.decorView ?: return@runCatching
                var targetEdit: EditText? = null
                var hasSendButton = false
                fun visit(v: View) {
                    if (v.visibility != View.VISIBLE) return
                    if (v is EditText && v.isEnabled && v.text.isNullOrEmpty()) {
                        val hint = v.hint?.toString()?.lowercase().orEmpty()
                        if (hint.contains("留言") || hint.contains("message") || hint.contains("说点什么")) {
                            targetEdit = v
                        } else if (targetEdit == null) {
                            targetEdit = v
                        }
                    } else if (v is TextView && !hasSendButton) {
                        val label = v.text?.toString()?.trim().orEmpty()
                        if (label == "发送" || label.equals("Send", ignoreCase = true)) {
                            hasSendButton = true
                        }
                    }
                    if (v is ViewGroup) {
                        for (i in 0 until v.childCount) {
                            val child = v.getChildAt(i) ?: continue
                            visit(child)
                        }
                    }
                }
                visit(decor)
                val edit = targetEdit ?: return@runCatching
                val hint = edit.hint?.toString()?.lowercase().orEmpty()
                val hintMatches = hint.contains("留言") || hint.contains("message") || hint.contains("说点什么")
                if (!hintMatches && !hasSendButton) return@runCatching
                try {
                    edit.setText(activeCaption)
                    edit.setSelection(edit.text?.length ?: 0)
                    XposedReflect.logInfo(xposed, TAG, "auto-filled WeChat share dialog caption (${activeCaption.length} chars)")
                } finally {
                    pendingShareCaption = null
                    pendingShareCaptionUptimeMs = 0L
                }
            }
        }, 60L)
    }

    private fun maybeDispatchPendingScan(xposed: XposedInterface, activity: Activity) {
        if (pendingScanPath == null) {
            val breadcrumb = activity.cacheDir?.let { File(it, BREADCRUMB_FILE) }
            if (breadcrumb == null || !breadcrumb.exists()) {
                // Async stageImageFromIntent may still be running on ioExecutor; check again after delay.
            }
        }
        mainHandler.postDelayed({
            if (activity.isFinishing || activity.isDestroyed) return@postDelayed
            val file = consumePendingScanFile(activity) ?: return@postDelayed
            runCatching {
                val resultIntent = Intent().apply {
                    data = Uri.fromFile(file)
                }
                val method = findOnActivityResultMethod(activity.javaClass)
                    ?: error("onActivityResult not found on ${activity.javaClass.name}")
                method.isAccessible = true
                method.invoke(activity, REQ_CODE_SCAN_GALLERY, Activity.RESULT_OK, resultIntent)
                XposedReflect.logInfo(
                    xposed,
                    TAG,
                    "dispatched QR image to BaseScanUI.onActivityResult($REQ_CODE_SCAN_GALLERY): ${file.name}"
                )
            }.onFailure { err ->
                XposedReflect.logWarn(
                    xposed,
                    TAG,
                    "dispatch to BaseScanUI.onActivityResult failed: ${err.cause?.message ?: err.message}"
                )
            }
        }, DISPATCH_DELAY_MS)
    }

    @Synchronized
    private fun consumePendingScanFile(activity: Activity): File? {
        val nowUptime = SystemClock.uptimeMillis()
        val memPath = pendingScanPath
        val memUptime = pendingScanUptimeMs
        pendingScanPath = null
        pendingScanUptimeMs = 0L

        val cacheDir = activity.cacheDir
        val breadcrumb = cacheDir?.let { File(it, BREADCRUMB_FILE) }

        if (!memPath.isNullOrBlank() && nowUptime - memUptime <= PENDING_TTL_MS) {
            runCatching { breadcrumb?.delete() }
            val f = File(memPath)
            if (f.exists() && f.length() > 0L) return f
        }

        if (breadcrumb != null && breadcrumb.exists()) {
            val lines = runCatching { breadcrumb.readLines() }.getOrNull()
            runCatching { breadcrumb.delete() }
            if (lines != null && lines.size >= 2) {
                val ts = lines[0].trim().toLongOrNull() ?: 0L
                val path = lines[1].trim()
                if (System.currentTimeMillis() - ts <= PENDING_TTL_MS && path.isNotEmpty()) {
                    val f = File(path)
                    if (f.exists() && f.length() > 0L) return f
                }
            }
        }
        return null
    }

    private fun findOnActivityResultMethod(startClass: Class<*>): java.lang.reflect.Method? {
        var cur: Class<*>? = startClass
        while (cur != null) {
            val m = runCatching {
                cur.getDeclaredMethod(
                    "onActivityResult",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Intent::class.java
                )
            }.getOrNull()
            if (m != null) return m
            cur = cur.superclass
        }
        return null
    }

    private fun normalizeForWeChatDecoder(bytes: ByteArray): Pair<ByteArray, String>? {
        detectDirectExtension(bytes)?.let { ext ->
            return bytes to ext
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        return try {
            val baos = ByteArrayOutputStream()
            if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)) return null
            baos.toByteArray() to "png"
        } finally {
            bmp.recycle()
        }
    }

    private fun detectDirectExtension(bytes: ByteArray): String? {
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte()
        ) {
            return "png"
        }
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
        ) {
            return "jpg"
        }
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() &&
            bytes[11] == 'P'.code.toByte()
        ) {
            return "webp"
        }
        return null
    }

    private fun pruneOldQrFiles(qrDir: File) {
        val cutoff = System.currentTimeMillis() - 60_000L
        runCatching {
            qrDir.listFiles { f -> f.name.startsWith(QR_FILE_PREFIX) && f.lastModified() < cutoff }
                ?.forEach { it.delete() }
        }
    }
}
