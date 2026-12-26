package com.hyperhalo.xposed

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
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
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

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
    private const val CHECK_WXA_SHORT_LINK_UI = "com.tencent.mm.plugin.appbrand.ui.AppBrandCheckWxaShortLinkUI"
    private const val REQ_CODE_SCAN_GALLERY = 4660
    private const val PENDING_TTL_MS = 8_000L
    private const val CAPTION_TTL_MS = 25_000L
    private const val DISPATCH_DELAY_MS = 180L
    private const val SHORTLINK_DISPATCH_DELAY_MS = 140L
    private const val BREADCRUMB_FILE = "hyperhalo_pending_qr.txt"
    private const val QR_DIR_NAME = "hyperhalo_qr"
    private const val QR_FILE_PREFIX = "hyperhalo_qr_"
    private const val MAX_QR_BYTES = 16 * 1024 * 1024
    internal const val MAX_QR_DECODE_SIDE = 1600

    private val ALLOWED_SHARE_CAPTION_ACTIVITIES = setOf(
        SHARE_IMG_UI,
        "com.tencent.mm.ui.transmit.SelectConversationUI",
        "com.tencent.mm.ui.transmit.SendAppMessageWrapperUI",
        "com.tencent.mm.ui.tools.AddFavoriteUI",
        "com.tencent.mm.ui.tools.ShareToTimeLineUI"
    )

    private val installed = AtomicBoolean(false)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hyperhalo-wechat-qr").apply { isDaemon = true }
    }

    private val pendingScanLock = Any()
    private val pendingScanSeq = AtomicLong(0L)
    private var pendingScanPath: String? = null
    private var pendingScanUptimeMs: Long = 0L
    private var pendingScanInFlightSeq: Long = 0L
    private var activeBaseScanActivityRef: WeakReference<Activity>? = null

    private val pendingShortLinkLock = Any()
    private var pendingShortLink: String? = null
    private var pendingShortLinkUptimeMs: Long = 0L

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
                    synchronized(pendingScanLock) {
                        activeBaseScanActivityRef = WeakReference(activity)
                    }
                    runCatching { maybeDispatchPendingScan(xposed, activity) }
                } else if (activity != null && activity.javaClass.name == LAUNCHER_ACTIVITY) {
                    runCatching { maybeDispatchPendingShortLink(xposed, activity) }
                }
                res
            }

            XposedReflect.hookMethod(
                xposed,
                activityClass,
                "onPause"
            ) { chain ->
                val activity = chain.thisObject as? Activity
                if (activity != null && activity.javaClass.name == BASE_SCAN_UI) {
                    synchronized(pendingScanLock) {
                        if (activeBaseScanActivityRef?.get() === activity) {
                            activeBaseScanActivityRef = null
                        }
                    }
                }
                chain.proceed()
            }

            XposedReflect.hookMethod(
                xposed,
                activityClass,
                "onDestroy"
            ) { chain ->
                val activity = chain.thisObject as? Activity
                if (activity != null && activity.javaClass.name == BASE_SCAN_UI) {
                    synchronized(pendingScanLock) {
                        if (activeBaseScanActivityRef?.get() === activity) {
                            activeBaseScanActivityRef = null
                        }
                    }
                }
                chain.proceed()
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

        val shortLink = intent?.getStringExtra(HyperFreeformLauncher.EXTRA_WECHAT_MINIPROGRAM_SHORTLINK)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (shortLink != null) {
            runCatching { intent.removeExtra(HyperFreeformLauncher.EXTRA_WECHAT_MINIPROGRAM_SHORTLINK) }
            synchronized(pendingShortLinkLock) {
                pendingShortLink = shortLink
                pendingShortLinkUptimeMs = SystemClock.uptimeMillis()
            }
            XposedReflect.logInfo(xposed, TAG, "captured pending mini program short link (${shortLink.length} chars)")
            if (activity.javaClass.name == LAUNCHER_ACTIVITY) {
                maybeDispatchPendingShortLink(xposed, activity)
            }
        }

        val uriStr = intent?.getStringExtra(HyperFreeformLauncher.EXTRA_WECHAT_SCAN_IMAGE_URI)
            ?.takeIf { it.isNotBlank() } ?: return
        runCatching { intent.removeExtra(HyperFreeformLauncher.EXTRA_WECHAT_SCAN_IMAGE_URI) }

        val uri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return
        val cacheDir = activity.cacheDir ?: return
        val appCtx = activity.applicationContext ?: activity
        val seq = pendingScanSeq.incrementAndGet()
        val requestedAtUptime = SystemClock.uptimeMillis()
        synchronized(pendingScanLock) {
            pendingScanPath = null
            pendingScanUptimeMs = 0L
            pendingScanInFlightSeq = seq
        }
        val breadcrumbFile = File(cacheDir, BREADCRUMB_FILE)
        ioExecutor.execute {
            runCatching { if (breadcrumbFile.exists()) breadcrumbFile.delete() }
            var staged = false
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
                if (nowUptime - requestedAtUptime > PENDING_TTL_MS || pendingScanSeq.get() != seq) {
                    runCatching { outFile.delete() }
                    return@runCatching
                }

                // Write breadcrumb BEFORE publishing pendingScanPath so BaseScanUI cannot consume
                // pendingScanPath and delete the breadcrumb prior to this write creating a zombie file.
                runCatching {
                    breadcrumbFile.writeText("${System.currentTimeMillis()}\n${outFile.absolutePath}")
                }

                val activeScanUi: Activity?
                synchronized(pendingScanLock) {
                    if (pendingScanSeq.get() != seq) {
                        activeScanUi = null
                    } else {
                        pendingScanPath = outFile.absolutePath
                        pendingScanUptimeMs = nowUptime
                        pendingScanInFlightSeq = 0L
                        staged = true
                        activeScanUi = activeBaseScanActivityRef?.get()
                    }
                }
                if (!staged) {
                    runCatching { outFile.delete() }
                    runCatching { if (breadcrumbFile.exists()) breadcrumbFile.delete() }
                    return@runCatching
                }
                XposedReflect.logInfo(xposed, TAG, "staged QR scan image -> ${outFile.absolutePath} (${finalBytes.size}B)")
                if (activeScanUi != null && !activeScanUi.isFinishing && !activeScanUi.isDestroyed) {
                    mainHandler.post {
                        if (!activeScanUi.isFinishing && !activeScanUi.isDestroyed) {
                            dispatchPendingScanNow(xposed, activeScanUi)
                        }
                    }
                }
            }.onFailure { err ->
                XposedReflect.logWarn(xposed, TAG, "stageImageFromIntent async failed: ${err.message}")
            }
            if (!staged) {
                synchronized(pendingScanLock) {
                    if (pendingScanInFlightSeq == seq) {
                        pendingScanInFlightSeq = 0L
                    }
                }
            }
        }
    }

    internal fun isAllowedShareCaptionActivity(className: String?): Boolean =
        !className.isNullOrBlank() && className in ALLOWED_SHARE_CAPTION_ACTIVITIES

    private fun unwrapActivity(context: Context?): Activity? {
        var cur = context
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is Activity) return cur
            cur = (cur as? ContextWrapper)?.baseContext
            depth++
        }
        return null
    }

    private fun maybeFillPendingShareCaption(xposed: XposedInterface, dialog: Dialog) {
        val caption = pendingShareCaption ?: return
        val ageMs = SystemClock.uptimeMillis() - pendingShareCaptionUptimeMs
        if (ageMs > CAPTION_TTL_MS) {
            pendingShareCaption = null
            pendingShareCaptionUptimeMs = 0L
            return
        }
        val hostActivity = dialog.ownerActivity ?: unwrapActivity(dialog.context)
        if (!isAllowedShareCaptionActivity(hostActivity?.javaClass?.name)) {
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
                val currentHost = dialog.ownerActivity ?: unwrapActivity(dialog.context)
                if (!isAllowedShareCaptionActivity(currentHost?.javaClass?.name)) {
                    return@runCatching
                }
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

    private fun maybeDispatchPendingShortLink(xposed: XposedInterface, activity: Activity) {
        val hasPending = synchronized(pendingShortLinkLock) {
            !pendingShortLink.isNullOrBlank()
        }
        if (!hasPending) return
        mainHandler.postDelayed({
            if (activity.isFinishing || activity.isDestroyed) return@postDelayed
            dispatchPendingShortLinkNow(xposed, activity)
        }, SHORTLINK_DISPATCH_DELAY_MS)
    }

    private fun dispatchPendingShortLinkNow(xposed: XposedInterface, activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val link: String?
        val capturedAt: Long
        synchronized(pendingShortLinkLock) {
            link = pendingShortLink
            capturedAt = pendingShortLinkUptimeMs
            pendingShortLink = null
            pendingShortLinkUptimeMs = 0L
        }
        if (link.isNullOrBlank()) return
        if (SystemClock.uptimeMillis() - capturedAt > PENDING_TTL_MS) return

        runCatching {
            val cl = activity.classLoader ?: WeChatScanHook::class.java.classLoader
            val targetCls = XposedReflect.findClass(CHECK_WXA_SHORT_LINK_UI, cl)
            val sceneName = resolveShortLinkSceneName(targetCls)
            val launchIntent = Intent(activity, targetCls).apply {
                putExtra("url", link)
                putExtra("scene", sceneName)
                putExtra("need_check", true)
                putExtra("chatType", 1)
                putExtra("senderUsername", "")
                putExtra("show_launchwxatipdialog", false)
            }
            activity.startActivity(launchIntent)
            XposedReflect.logInfo(xposed, TAG, "dispatched mini program short link via $CHECK_WXA_SHORT_LINK_UI (scene=$sceneName)")
        }.onFailure { err ->
            XposedReflect.logWarn(xposed, TAG, "failed to launch mini program short link: ${err.message}")
        }
    }

    internal fun selectPreferredShortLinkSceneName(enumNames: List<String>): String {
        val preferred = listOf(
            "SINGLE_CHATTING",
            "FAVORITE",
            "GROUP_CHATTING",
            "TIME_LINE",
            "SINGLE_CHAT"
        )
        for (candidate in preferred) {
            if (candidate in enumNames) return candidate
        }
        return enumNames.firstOrNull() ?: "SINGLE_CHATTING"
    }

    private fun resolveShortLinkSceneName(checkActivityClass: Class<*>): String {
        val enumNames = ArrayList<String>()
        runCatching {
            for (method in checkActivityClass.declaredMethods) {
                for (p in method.parameterTypes) {
                    if (p.isEnum && p.name.startsWith("com.tencent.mm.pluginsdk.ui.span.")) {
                        p.enumConstants?.forEach { c ->
                            (c as? Enum<*>)?.name?.let { enumNames += it }
                        }
                        if (enumNames.isNotEmpty()) {
                            return@runCatching
                        }
                    }
                }
            }
            val fallbackEnum = XposedReflect.findClass(
                "com.tencent.mm.pluginsdk.ui.span.WxaShortLinkScene\$SCENE",
                checkActivityClass.classLoader
            )
            if (fallbackEnum.isEnum) {
                fallbackEnum.enumConstants?.forEach { c ->
                    (c as? Enum<*>)?.name?.let { enumNames += it }
                }
            }
        }
        return selectPreferredShortLinkSceneName(enumNames)
    }

    private fun maybeDispatchPendingScan(xposed: XposedInterface, activity: Activity) {
        val (hasMemPending, hasInFlight) = synchronized(pendingScanLock) {
            (!pendingScanPath.isNullOrBlank()) to (pendingScanInFlightSeq != 0L)
        }
        if (!hasMemPending) {
            if (hasInFlight) {
                // Async transcoding is in progress; stageImageFromIntent will trigger dispatchPendingScanNow on completion.
                return
            }
            val breadcrumb = activity.cacheDir?.let { File(it, BREADCRUMB_FILE) }
            if (breadcrumb == null || !breadcrumb.exists()) {
                return
            }
        }
        mainHandler.postDelayed({
            if (activity.isFinishing || activity.isDestroyed) return@postDelayed
            dispatchPendingScanNow(xposed, activity)
        }, DISPATCH_DELAY_MS)
    }

    private fun dispatchPendingScanNow(xposed: XposedInterface, activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val file = consumePendingScanFile(activity) ?: return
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
    }

    private fun consumePendingScanFile(activity: Activity): File? {
        val nowUptime = SystemClock.uptimeMillis()
        val memPath: String?
        val memUptime: Long
        synchronized(pendingScanLock) {
            memPath = pendingScanPath
            memUptime = pendingScanUptimeMs
            pendingScanPath = null
            pendingScanUptimeMs = 0L
        }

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

    internal fun computeQrDecodeSampleSize(
        outWidth: Int,
        outHeight: Int,
        maxSide: Int = MAX_QR_DECODE_SIDE
    ): Int {
        if (outWidth <= 0 || outHeight <= 0 || maxSide <= 0) return 1
        var sample = 1
        var longest = max(outWidth, outHeight)
        while (longest / 2 >= maxSide) {
            sample *= 2
            longest /= 2
        }
        return sample
    }

    private fun normalizeForWeChatDecoder(bytes: ByteArray): Pair<ByteArray, String>? {
        detectDirectExtension(bytes)?.let { ext ->
            return bytes to ext
        }
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = computeQrDecodeSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, MAX_QR_DECODE_SIDE)
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return null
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
