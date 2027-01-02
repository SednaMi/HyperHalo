package com.hyperhalo.core

import android.app.ActivityOptions
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.PixelFormat
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.content.FileProvider
import com.hyperhalo.BuildConfig
import com.hyperhalo.HyperHaloApp
import com.hyperhalo.xposed.SystemServerHook
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

private val TEMP_MEDIA_URI_REGEX = Regex("""^content://media/external/images/media/\d+$""")

internal fun isTempMediaStoreUri(uriString: String?): Boolean =
    !uriString.isNullOrBlank() && TEMP_MEDIA_URI_REGEX.matches(uriString)

internal fun hasLeftShareTargetAfterResume(
    resumedPackagesInOrder: List<String>,
    targetPkg: String,
    ignoredPackages: Set<String>
): Boolean {
    if (targetPkg.isBlank()) return false
    var sawTarget = false
    for (pkg in resumedPackagesInOrder) {
        if (pkg.isBlank() || pkg in ignoredPackages) continue
        if (pkg == targetPkg) {
            sawTarget = true
        } else if (sawTarget) {
            return true
        }
    }
    return false
}

private const val FINGERPRINT_HEAD_BYTES = 8192
private const val FINGERPRINT_MID_BYTES = 4096
private const val FINGERPRINT_TAIL_BYTES = 8192

internal fun computeFileFingerprint(file: File, mimeType: String): String {
    val len = runCatching { file.length() }.getOrDefault(0L)
    val normMime = mimeType.trim().lowercase()
    return runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        RandomAccessFile(file, "r").use { raf ->
            val buf = ByteArray(FINGERPRINT_HEAD_BYTES)
            val headLen = min(len, FINGERPRINT_HEAD_BYTES.toLong()).toInt()
            if (headLen > 0) {
                raf.seek(0L)
                raf.readFully(buf, 0, headLen)
                digest.update(buf, 0, headLen)
            }
            if (len > 16384L) {
                val midPos = (len / 2L) - (FINGERPRINT_MID_BYTES / 2L)
                raf.seek(midPos)
                raf.readFully(buf, 0, FINGERPRINT_MID_BYTES)
                digest.update(buf, 0, FINGERPRINT_MID_BYTES)
            }
            if (len > FINGERPRINT_HEAD_BYTES.toLong()) {
                val tailPos = len - FINGERPRINT_TAIL_BYTES.toLong()
                raf.seek(tailPos)
                raf.readFully(buf, 0, FINGERPRINT_TAIL_BYTES)
                digest.update(buf, 0, FINGERPRINT_TAIL_BYTES)
            }
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        "$len|$hex|$normMime"
    }.getOrElse {
        "${file.absolutePath}|${file.lastModified()}|$len|$normMime"
    }
}

private val PREFERRED_PRIMARY_SHARE_ACTIVITIES = mapOf(
    "com.tencent.mobileqq" to "com.tencent.mobileqq.activity.JumpActivity",
    "com.tencent.tim" to "com.tencent.mobileqq.activity.JumpActivity",
    "com.tencent.mm" to "com.tencent.mm.ui.tools.ShareImgUI",
    "com.google.android.apps.bard" to "com.google.android.apps.bard.shellapp.BardEntryPointActivity"
)

private val SECONDARY_SHARE_ACTIVITY_KEYWORDS = listOf(
    "qzone",
    "qfav",
    "qlink",
    "flashtransfer",
    "favorite",
    "collect",
    "moment",
    "timeline",
    "story",
    "status",
    "circle",
    "addto"
)

internal fun pickPrimaryShareActivity(
    targetPkg: String,
    candidateActivities: List<String>
): String? {
    if (candidateActivities.isEmpty()) return null
    val preferred = PREFERRED_PRIMARY_SHARE_ACTIVITIES[targetPkg]
    if (preferred != null && preferred in candidateActivities) {
        return preferred
    }
    if (candidateActivities.size == 1) {
        return candidateActivities.first()
    }
    val primary = candidateActivities.firstOrNull { fullName ->
        val simpleName = fullName.substringAfterLast('.').lowercase()
        SECONDARY_SHARE_ACTIVITY_KEYWORDS.none { kw -> simpleName.contains(kw) }
    }
    return primary ?: candidateActivities.first()
}

/**
 * Launches target apps via DeepLink / ACTION_SEND inside HyperOS 4 Freeform (小窗).
 */
object HyperFreeformLauncher {
    private const val TAG = "HyperFreeformLauncher"
    const val EXTRA_HYPER_HALO_FREEFORM = "com.hyperhalo.EXTRA_FREEFORM"
    const val EXTRA_WECHAT_SCAN_IMAGE_URI = "com.hyperhalo.EXTRA_WECHAT_SCAN_IMAGE_URI"
    const val EXTRA_WECHAT_MINIPROGRAM_SHORTLINK = "com.hyperhalo.EXTRA_WECHAT_MINIPROGRAM_SHORTLINK"
    const val EXTRA_WECHAT_SHARE_CAPTION = "com.hyperhalo.EXTRA_WECHAT_SHARE_CAPTION"
    private const val WINDOWING_MODE_FREEFORM = 5
    private const val PKG_GEMINI = "com.google.android.apps.bard"
    private const val PKG_GOOGLE_APP = "com.google.android.googlequicksearchbox"
    private const val GEMINI_SHARE_ACTIVITY = "com.google.android.apps.bard.shellapp.BardEntryPointActivity"
    private const val GEMINI_PROCESS_TEXT_ACTIVITY =
        "com.google.android.apps.search.assistant.surfaces.voice.robin.launcher.ProcessTextGatewayActivity"
    private val DIRECT_TEXT_FALLBACK_PACKAGES = setOf(
        PKG_GEMINI,
        "com.deepseek.chat",
        "com.larus.nova",
        "me.rerere.rikkahub",
        "com.miui.notes",
        "com.google.android.keep",
        "md.obsidian"
    )
    private val shareStageSeq = AtomicLong(0L)
    private val lastSharedSweepMs = AtomicLong(0L)
    private val bgPopupGrantAttempted = AtomicBoolean(false)
    private const val SHARED_MEDIA_SUBDIR = "HyperHalo/Shared"
    private const val SHARED_MEDIA_MIN_AGE_SEC = 15L
    private const val SHARED_MEDIA_SWEEP_INTERVAL_MS = 3_000L
    const val DEFAULT_TEMP_MEDIA_TTL_MS = TempMediaLeaseManager.SHARE_TTL_MS
    const val ACCEPTED_DROP_TEMP_MEDIA_TTL_MS = TempMediaLeaseManager.DRAG_POST_DROP_TTL_MS
    const val CANCELED_DROP_TEMP_MEDIA_TTL_MS = TempMediaLeaseManager.CANCELED_DROP_TTL_MS
    const val CLIPBOARD_TEMP_MEDIA_TTL_MS = TempMediaLeaseManager.CLIPBOARD_TTL_MS
    internal val leaseManager = TempMediaLeaseManager.default
    private val tempMediaRunnables = ConcurrentHashMap<String, Runnable>()
    private data class ShareExitWatch(
        val targetPkg: String,
        val startWallMs: Long,
        val tokens: MutableList<TempMediaLeaseManager.LeaseToken>,
        val generation: Int
    )
    private val shareExitWatchLock = Any()
    private val activeShareExitWatches = HashMap<String, ShareExitWatch>()
    private var shareExitWatchSeq = 0
    private val SHARE_EXIT_POLL_DELAYS_MS = longArrayOf(3_500L, 6_500L, 10_000L, 14_000L)
    private const val SHARE_EXIT_COALESCE_WINDOW_MS = 2_500L
    private const val SHARE_EXIT_GRACE_MS = 1_200L
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val sharedPruneExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HyperHalo-SharedPrune").apply { isDaemon = true }
    }

    private val BLOCKED_CUSTOM_RULE_SCHEMES = setOf(
        "file", "content", "intent", "javascript", "data", "vbscript", "android-app",
        "sms", "smsto", "package", "about", "blob"
    )
    private val VALID_SCHEME_REGEX = Regex("^[a-z][a-z0-9+.-]{0,31}$")

    internal fun isSafeCustomRuleUri(uriString: String, allowTelScheme: Boolean = true): Boolean {
        val trimmed = uriString.trim()
        if (trimmed.isEmpty()) return false
        val colonIdx = trimmed.indexOf(':')
        if (colonIdx <= 0) return false
        val scheme = trimmed.substring(0, colonIdx).lowercase()
        if (!VALID_SCHEME_REGEX.matches(scheme)) return false
        if (!allowTelScheme && scheme == "tel") return false
        return scheme !in BLOCKED_CUSTOM_RULE_SCHEMES
    }

    private val SAFE_DIRECT_SCHEMES = setOf(
        "http", "https", "tel", "androidamap", "amapuri", "baidumap", "ctrip", "fliggy",
        "taobao", "fleamarket", "openapp.jdmobile", "pinduoduo", "imeituan", "eleme",
        "snssdk1128", "bilibili", "iqiyi", "youku", "qqmusic", "dragonread",
        "xhsdiscover", "zhihu", "sinaweibo", "orpheus", "coolmarket", "dianping", "taptap", "alipays"
    )

    fun launchMatch(
        context: Context,
        match: RouteMatch,
        payload: PortalPayload,
        skipAutoCopy: Boolean = false,
        onResult: ((Boolean) -> Unit)? = null
    ): Boolean {
        if (match.rule.schemeTemplate == "action://save_gallery" || match.rule.id == "gallery") {
            return GallerySaver.saveToGallery(context, payload.imagePath, onComplete = onResult)
        }
        if (match.rule.schemeTemplate == "action://copy_text" || match.rule.id == "copy") {
            val isImage = payload.hasImage && payload.type in setOf(
                PayloadType.IMAGE,
                PayloadType.SCREENSHOT,
                PayloadType.GIF,
                PayloadType.LIVE_PHOTO
            )
            val rawToCopy = match.queryText.ifBlank { payload.text }.trim()
            if (isImage && match.queryText.isBlank()) {
                val ok = copyImageReliably(context, payload.imagePath!!, payload.type)
                if (ok) {
                    SystemToastHelper.show(context, "图片已复制到剪贴板")
                }
                onResult?.invoke(ok)
                return ok
            }
            if (rawToCopy.isBlank()) {
                onResult?.invoke(false)
                return false
            }
            val cleanRules = PortalPrefs.getUrlCleanRules()
            val textToCopy = UrlExtractor.cleanTextUrls(rawToCopy, cleanRules)
            val urlCleaned = textToCopy != rawToCopy
            val isPureUrl = urlCleaned && UrlExtractor.resolveDirectUrl(textToCopy, cleanRules) != null
            copyTextReliably(context, textToCopy)
            SystemToastHelper.show(context, if (isPureUrl) "已复制净链" else "已复制到剪贴板")
            onResult?.invoke(true)
            return true
        }
        val settings = PortalPrefs.settings.value
        val freeform = match.rule.openInFreeform ?: settings.openInFreeform
        val textToCopy = match.queryText.ifBlank { payload.text }.trim()

        val resolvedPackage = if (match.rule.id == "browser") {
            UrlExtractor.resolveDefaultBrowserPackage(context).orEmpty()
        } else {
            match.rule.packageName
        }

        if (match.rule.id == "baidunetdisk" && payload.isTextLike) {
            val cleanRules = PortalPrefs.getUrlCleanRules()
            val cleanUrl = UrlExtractor.extractFirstUrl(match.queryText, cleanRules)
                ?: UrlExtractor.extractFirstUrl(payload.text, cleanRules)
            if (cleanUrl != null && cleanUrl.contains("pan.baidu.com", ignoreCase = true)) {
                val shareCode = UrlExtractor.extractShareCode(match.queryText)
                    ?: UrlExtractor.extractShareCode(payload.text)
                val fullUrl = UrlExtractor.appendBaiduPanPwdIfNeeded(cleanUrl, shareCode)
                if (!skipAutoCopy) {
                    copyTextReliably(context, fullUrl)
                }
                val pkg = resolvedPackage.ifBlank { "com.baidu.netdisk" }
                val launchIntent = context.packageManager.getLaunchIntentForPackage(pkg)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (freeform) {
                        putExtra(EXTRA_HYPER_HALO_FREEFORM, true)
                    }
                }
                if (launchIntent != null) {
                    val launched = startWithFreeform(context, launchIntent, pkg, fullUrl, freeform)
                    if (launched) {
                        val toastMsg = if (shareCode != null) {
                            "已复制完整网盘链接（含提取码），正在打开百度网盘"
                        } else {
                            "已复制完整网盘链接，正在打开百度网盘"
                        }
                        SystemToastHelper.show(context, toastMsg)
                    }
                    onResult?.invoke(launched)
                    return launched
                }
            }
        }

        val intent = buildIntent(context, match, payload, resolvedPackage) ?: run {
            onResult?.invoke(false)
            return false
        }
        val shareCode = maybeApplyShareCodeToLinkIntent(intent, match, payload)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (freeform) {
            intent.putExtra(EXTRA_HYPER_HALO_FREEFORM, true)
        }

        val isImageSend = payload.hasImage && payload.isMediaType && match.rule.supportsImage
        val fallbackImagePath = if (isImageSend) payload.imagePath else null
        val fallbackImageType = payload.type
        val fallbackCopyForAppLaunch = if (!skipAutoCopy && !isImageSend && textToCopy.isNotBlank()) {
            if (shareCode != null && !intent.dataString.isNullOrBlank()) {
                "${intent.dataString} 提取码：$shareCode"
            } else {
                intent.dataString?.takeIf { it.startsWith("http", ignoreCase = true) } ?: textToCopy
            }
        } else {
            null
        }

        val textToWrite = when {
            skipAutoCopy -> null
            shareCode != null -> shareCode
            (settings.autoCopyOnLaunch || match.rule.id in setOf("taobao", "jd", "gemini")) &&
                textToCopy.isNotBlank() -> textToCopy
            else -> null
        }

        if (textToWrite != null) {
            copyTextReliably(context, textToWrite) {
                val launched = startWithFreeform(
                    context = context,
                    intent = intent,
                    targetPackage = resolvedPackage,
                    fallbackQuery = match.queryText,
                    freeform = freeform,
                    fallbackImagePath = fallbackImagePath,
                    fallbackImageType = fallbackImageType,
                    fallbackCopyText = fallbackCopyForAppLaunch
                )
                if (launched && shareCode != null) {
                    SystemToastHelper.show(context, "已打开链接，自动复制提取码：$shareCode")
                }
                onResult?.invoke(launched)
            }
            return true
        }

        val launched = startWithFreeform(
            context = context,
            intent = intent,
            targetPackage = resolvedPackage,
            fallbackQuery = match.queryText,
            freeform = freeform,
            fallbackImagePath = fallbackImagePath,
            fallbackImageType = fallbackImageType,
            fallbackCopyText = fallbackCopyForAppLaunch
        )
        onResult?.invoke(launched)
        return launched
    }

    private fun maybeApplyShareCodeToLinkIntent(
        intent: Intent,
        match: RouteMatch,
        payload: PortalPayload
    ): String? {
        if (intent.action != Intent.ACTION_VIEW) return null
        val dataStr = intent.dataString?.trim().orEmpty()
        if (!dataStr.startsWith("http://", ignoreCase = true) &&
            !dataStr.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        // Skip generic web search fallbacks (e.g. Bing search for non-URL phrases).
        val template = match.rule.schemeTemplate.trim()
        if (match.rule.kind != TargetKind.REGEX && template.contains("{q}")) {
            val searchPrefix = template.substringBefore("{q}")
            if (searchPrefix.isNotBlank() && dataStr.startsWith(searchPrefix, ignoreCase = true)) {
                return null
            }
        }
        val code = UrlExtractor.extractShareCode(match.queryText)
            ?: UrlExtractor.extractShareCode(payload.text)
            ?: return null
        val upgradedUrl = UrlExtractor.appendBaiduPanPwdIfNeeded(dataStr, code)
        if (upgradedUrl != dataStr) {
            intent.data = Uri.parse(upgradedUrl)
        }
        return code
    }

    /**
     * Writes text to the system clipboard reliably even when HyperHalo only has
     * FLAG_NOT_FOCUSABLE overlay windows on Android 10–16 / HyperOS 4:
     * 1. Direct ClipboardManager.setPrimaryClip (instant when app has focus).
     * 2. system_server uid=1000 broadcast bridge (immune to foreground focus restrictions).
     * 3. 1x1 transparent focusable overlay window probe (works even before system_server reboot).
     */
    fun copyTextReliably(context: Context, text: String, onCommitted: (() -> Unit)? = null) {
        val clean = text.trim()
        if (clean.isEmpty()) {
            onCommitted?.invoke()
            return
        }
        val appCtx = context.applicationContext ?: context
        val clip = ClipData.newPlainText("HyperHalo", clean)

        runCatching {
            val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(clip)
        }

        // Always fire system_server uid=1000 clipboard bridge (harmless no-op if hook inactive;
        // do NOT gate on HyperHaloApp.isModuleActivated() which can be false in background processes).
        runCatching {
            val intent = Intent(SystemServerHook.ACTION_SYSTEM_CLIPBOARD).apply {
                setPackage(appCtx.packageName)
                putExtra("text", clean)
            }
            appCtx.sendBroadcast(intent)
        }

        val dispatched = AtomicBoolean(false)
        fun notifyCommitted() {
            if (onCommitted != null && dispatched.compareAndSet(false, true)) {
                onCommitted.invoke()
            }
        }

        if (Settings.canDrawOverlays(appCtx)) {
            val writeWithFocus = Runnable {
                val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: run {
                    notifyCommitted()
                    return@Runnable
                }
                var removed = false
                var probeView: View? = null
                val handler = Handler(Looper.getMainLooper())
                val removeProbe = Runnable {
                    if (!removed) {
                        removed = true
                        probeView?.let { v -> runCatching { wm.removeViewImmediate(v) } }
                    }
                }
                val commitAndScheduleRemoval = Runnable {
                    notifyCommitted()
                    if (onCommitted != null) {
                        handler.postDelayed(removeProbe, 180L)
                    } else {
                        removeProbe.run()
                    }
                }
                probeView = object : View(appCtx) {
                    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                        super.onWindowFocusChanged(hasWindowFocus)
                        if (hasWindowFocus && !removed) {
                            runCatching {
                                val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(clip)
                            }
                            handler.removeCallbacks(commitAndScheduleRemoval)
                            handler.post(commitAndScheduleRemoval)
                        }
                    }
                }
                val lp = WindowManager.LayoutParams(
                    1,
                    1,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    alpha = 0.01f
                }
                val added = runCatching {
                    wm.addView(probeView, lp)
                    true
                }.getOrDefault(false)
                if (added) {
                    handler.postDelayed(commitAndScheduleRemoval, if (onCommitted != null) 180L else 600L)
                } else {
                    notifyCommitted()
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                writeWithFocus.run()
            } else {
                Handler(Looper.getMainLooper()).post(writeWithFocus)
            }
        } else {
            notifyCommitted()
        }
    }

    fun copyImageReliably(
        context: Context,
        imagePath: String,
        payloadType: PayloadType = PayloadType.IMAGE
    ): Boolean {
        val file = File(imagePath)
        if (!file.exists() || file.length() <= 0L) return false
        val appCtx = context.applicationContext ?: context
        val format = GallerySaver.detectFileFormat(file)
        val uriPair = prepareShareableUriWithLease(
            context = appCtx,
            file = file,
            format = format,
            targetPkg = "",
            payloadType = payloadType,
            tempMediaTtlMs = CLIPBOARD_TEMP_MEDIA_TTL_MS,
            leasePurpose = TempMediaLeaseManager.LeasePurpose.CLIPBOARD
        ) ?: return false
        val uri = uriPair.first
        val mime = uriPair.second
        val clip = buildUriClipData("HyperHaloImage", listOf(uri), listOf(mime))

        runCatching {
            val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(clip)
        }

        runCatching {
            val intent = Intent(SystemServerHook.ACTION_SYSTEM_CLIPBOARD).apply {
                setPackage(appCtx.packageName)
                putExtra("image_uri", uri.toString())
            }
            appCtx.sendBroadcast(intent)
        }

        writeClipWithFocusFallback(appCtx, clip)
        return true
    }

    private fun writeClipWithFocusFallback(appCtx: Context, clip: ClipData) {
        if (!Settings.canDrawOverlays(appCtx)) return
        val writeWithFocus = Runnable {
            val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@Runnable
            var removed = false
            var probeView: View? = null
            val cleanup = Runnable {
                if (!removed) {
                    removed = true
                    probeView?.let { v -> runCatching { wm.removeViewImmediate(v) } }
                }
            }
            val handler = Handler(Looper.getMainLooper())
            probeView = object : View(appCtx) {
                override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                    super.onWindowFocusChanged(hasWindowFocus)
                    if (hasWindowFocus && !removed) {
                        runCatching {
                            val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(clip)
                        }
                        handler.removeCallbacks(cleanup)
                        handler.post(cleanup)
                    }
                }
            }
            val lp = WindowManager.LayoutParams(
                1,
                1,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                alpha = 0.01f
            }
            val added = runCatching {
                wm.addView(probeView, lp)
                true
            }.getOrDefault(false)
            if (added) {
                handler.postDelayed(cleanup, 600L)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            writeWithFocus.run()
        } else {
            Handler(Looper.getMainLooper()).post(writeWithFocus)
        }
    }

    fun prepareShareableUri(
        context: Context,
        file: File,
        format: GallerySaver.ImageFormat,
        targetPkg: String,
        payloadType: PayloadType,
        forceJpegForCompatibility: Boolean = false,
        tempMediaTtlMs: Long = DEFAULT_TEMP_MEDIA_TTL_MS
    ): Pair<Uri, String>? {
        val result = prepareShareableUriWithLease(
            context = context,
            file = file,
            format = format,
            targetPkg = targetPkg,
            payloadType = payloadType,
            forceJpegForCompatibility = forceJpegForCompatibility,
            tempMediaTtlMs = tempMediaTtlMs,
            leasePurpose = TempMediaLeaseManager.LeasePurpose.SHARE
        ) ?: return null
        return result.first to result.second
    }

    private val COMPAT_STRICT_IMAGE_PACKAGES = setOf(
        "com.tencent.mm",
        "com.tencent.mobileqq",
        "com.tencent.tim"
    )
    private val STATIC_INCOMPATIBLE_EXTS = setOf("webp", "heic", "heif", "avif")

    internal fun shouldForceStaticJpegForShare(
        targetPkg: String,
        format: GallerySaver.ImageFormat,
        payloadType: PayloadType,
        isMultiImage: Boolean
    ): Boolean {
        if (payloadType == PayloadType.LIVE_PHOTO || format.isLivePhoto) return false
        if (payloadType == PayloadType.GIF || format.isAnimated || format.ext.equals("gif", ignoreCase = true)) {
            return false
        }
        if (targetPkg !in COMPAT_STRICT_IMAGE_PACKAGES) return false
        val extLower = format.ext.lowercase()
        if (extLower in STATIC_INCOMPATIBLE_EXTS) return true
        return isMultiImage && extLower !in setOf("jpg", "jpeg", "png", "gif")
    }

    internal fun buildMediaStoreShareDisplayName(
        nowMs: Long,
        seq: Long,
        ext: String,
        isLivePhoto: Boolean
    ): String {
        return if (isLivePhoto) {
            "MVIMG_share_${nowMs}_${seq}.jpg"
        } else {
            val safeExt = ext.lowercase().ifBlank { "jpg" }
            "HyperHalo_share_${nowMs}_${seq}.$safeExt"
        }
    }

    fun prepareShareableUriWithLease(
        context: Context,
        file: File,
        format: GallerySaver.ImageFormat,
        targetPkg: String,
        payloadType: PayloadType,
        forceJpegForCompatibility: Boolean = false,
        tempMediaTtlMs: Long = DEFAULT_TEMP_MEDIA_TTL_MS,
        leasePurpose: TempMediaLeaseManager.LeasePurpose = TempMediaLeaseManager.LeasePurpose.SHARE,
        preferFileProviderOnly: Boolean = false,
        allowBlockingTranscode: Boolean = true
    ): Triple<Uri, String, TempMediaLeaseManager.LeaseToken?>? {
        val prepared = AnimatedMediaConverter.prepareForShare(
            context = context,
            sourceFile = file,
            format = format,
            targetPkg = targetPkg,
            payloadType = payloadType,
            allowBlockingTranscode = allowBlockingTranscode
        )
        var effectiveFile = prepared.file
        var effectiveMime = prepared.mimeType
        val extLower = effectiveFile.extension.lowercase()
        val isLiveFile = payloadType == PayloadType.LIVE_PHOTO ||
            format.isLivePhoto ||
            effectiveFile.name.startsWith("MVIMG_", ignoreCase = true)
        val isAnimatedResult = format.isAnimated ||
            payloadType == PayloadType.GIF ||
            effectiveMime.equals("image/gif", ignoreCase = true) ||
            extLower == "gif"
        val isStaticCompatExt = extLower in setOf("jpg", "jpeg", "png", "gif")

        if (forceJpegForCompatibility && !isStaticCompatExt && !isLiveFile && !isAnimatedResult && allowBlockingTranscode) {
            val jpegFile = transcodeToStaticJpeg(context, effectiveFile)
            if (jpegFile != null) {
                effectiveFile = jpegFile
                effectiveMime = "image/jpeg"
            }
        }

        // Confine paths before exposing via MediaStore / FileProvider or staging copy.
        if (!PortalBridgeProvider.isAllowedImagePath(context, effectiveFile.absolutePath)) {
            Log.w(TAG, "prepareShareableUri rejected disallowed path: ${effectiveFile.absolutePath}")
            return null
        }

        val normalizedMime = effectiveMime.takeIf { it.startsWith("image/", ignoreCase = true) }
            ?: format.mimeType.takeIf { it.startsWith("image/", ignoreCase = true) }
            ?: "image/jpeg"
        effectiveMime = normalizedMime
        val safeExt = effectiveFile.extension.lowercase().ifBlank { format.ext.ifBlank { "jpg" } }

        // Prefer MediaStore URI (content://media/...) for share intents so receivers like WhatsApp,
        // WeChat, QQ get a stock Gallery-style URI; for drag-and-drop on main thread, FileProvider
        // avoids main-thread MediaStore write stalls.
        var uri: Uri? = null
        var leaseToken: TempMediaLeaseManager.LeaseToken? = null
        if (!preferFileProviderOnly) {
            val published = publishToMediaStoreForShare(
                context = context,
                file = effectiveFile,
                mimeType = effectiveMime,
                ext = safeExt,
                ttlMs = tempMediaTtlMs,
                leasePurpose = leasePurpose,
                isLivePhoto = isLiveFile
            )
            if (published != null) {
                uri = published.first
                leaseToken = published.second
                if (leasePurpose == TempMediaLeaseManager.LeasePurpose.SHARE && targetPkg.isNotBlank()) {
                    trackShareLeaseForEarlyCleanup(context, targetPkg, published.second)
                }
            }
        }
        if (uri == null) {
            // CRITICAL: Never expose a FileProvider URI backed directly by cacheDir/transfer_stash/
            // because TransferStationStore.removeByIds deletes stash_* files immediately after send/drop.
            if (effectiveFile.absolutePath.contains(TransferStationStore.STASH_DIR_NAME)) {
                val staged = stageFileIntoPortalImages(context, effectiveFile, safeExt, isLivePhoto = isLiveFile)
                if (staged != null) {
                    effectiveFile = staged
                }
            }

            val authority = "${BuildConfig.APPLICATION_ID}.fileprovider"
            uri = runCatching {
                FileProvider.getUriForFile(context, authority, effectiveFile)
            }.getOrElse { err ->
                runCatching {
                    val staged = stageFileIntoPortalImages(context, effectiveFile, safeExt, isLivePhoto = isLiveFile)
                        ?: throw IllegalStateException("staging failed")
                    FileProvider.getUriForFile(context, authority, staged)
                }.onFailure { fallbackErr ->
                    Log.w(TAG, "FileProvider URI failed for ${effectiveFile.absolutePath}: ${err.message}; fallback failed: ${fallbackErr.message}")
                    DiagnosticLogger.w(TAG, "prepareShareableUri failed target=$targetPkg err=${err.message}")
                }.getOrNull()
            }
        }
        if (uri == null) return null

        DiagnosticLogger.i(TAG, "image share uri prepared target=$targetPkg mime=$effectiveMime uriAuthority=${uri.authority}")

        if (targetPkg.isNotBlank() && targetPkg != context.packageName) {
            runCatching {
                context.grantUriPermission(targetPkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (targetPkg == PKG_GEMINI) {
                runCatching {
                    context.grantUriPermission(
                        PKG_GOOGLE_APP,
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            } else if (targetPkg == PKG_GOOGLE_APP) {
                runCatching {
                    context.grantUriPermission(
                        PKG_GEMINI,
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            }
        }
        return Triple(uri, effectiveMime, leaseToken)
    }

    internal fun buildUriClipData(
        label: String,
        uris: List<Uri>,
        mimeTypes: List<String>
    ): ClipData {
        val normalizedMimes = mimeTypes
            .map { it.trim() }
            .filter { it.startsWith("image/", ignoreCase = true) }
            .distinct()
            .ifEmpty { listOf("image/jpeg") }
        val desc = ClipDescription(label, normalizedMimes.toTypedArray())
        val clip = ClipData(desc, ClipData.Item(uris.first()))
        for (i in 1 until uris.size) {
            clip.addItem(ClipData.Item(uris[i]))
        }
        return clip
    }

    private fun publishToMediaStoreForShare(
        context: Context,
        file: File,
        mimeType: String,
        ext: String,
        ttlMs: Long,
        leasePurpose: TempMediaLeaseManager.LeasePurpose = TempMediaLeaseManager.LeasePurpose.SHARE,
        isLivePhoto: Boolean = false
    ): Pair<Uri, TempMediaLeaseManager.LeaseToken>? {
        val appCtx = context.applicationContext ?: context
        val resolver = appCtx.contentResolver
        val baseKey = computeFileFingerprint(file, mimeType)
        val cacheKey = if (isLivePhoto) "$baseKey|mvimg" else baseKey
        val cachedHit = leaseManager.lookupCachedAndAcquire(
            cacheKey = cacheKey,
            purpose = leasePurpose,
            ttlMs = ttlMs
        ) { uriStr ->
            resolver.openAssetFileDescriptor(Uri.parse(uriStr), "r")?.use { true } == true
        }
        if (cachedHit != null) {
            val (cachedUriStr, token) = cachedHit
            val cachedUri = Uri.parse(cachedUriStr)
            scheduleCleanupFromLeaseState(appCtx, cachedUriStr)
            return cachedUri to token
        }
        val safeExt = ext.lowercase().ifBlank { "jpg" }
        val relPath = "${Environment.DIRECTORY_PICTURES}/$SHARED_MEDIA_SUBDIR"
        val displayName = buildMediaStoreShareDisplayName(
            nowMs = System.currentTimeMillis(),
            seq = shareStageSeq.incrementAndGet(),
            ext = safeExt,
            isLivePhoto = isLivePhoto
        )
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, mimeType)
            put(MediaStore.Images.Media.RELATIVE_PATH, relPath)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = runCatching {
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        }.onFailure { err ->
            Log.w(TAG, "MediaStore insert failed: ${err.message}")
            DiagnosticLogger.w(TAG, "MediaStore insert failed: ${err.message}")
        }.getOrNull() ?: return null

        return try {
            val wrote = resolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { input ->
                    input.copyTo(out)
                }
            } ?: error("MediaStore openOutputStream returned null")
            if (wrote <= 0L) error("MediaStore wrote 0 bytes")

            val done = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            resolver.update(uri, done, null, null)
            val uriStr = uri.toString()
            val token = leaseManager.registerPublishedAndAcquire(
                cacheKey = cacheKey,
                uriString = uriStr,
                purpose = leasePurpose,
                ttlMs = ttlMs
            )
            scheduleCleanupFromLeaseState(appCtx, uriStr)
            uri to token
        } catch (t: Throwable) {
            Log.w(TAG, "MediaStore write failed: ${t.message}")
            DiagnosticLogger.w(TAG, "MediaStore write failed: ${t.message}")
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    private fun scheduleCleanupFromLeaseState(context: Context, uriStr: String) {
        if (!isTempMediaStoreUri(uriStr)) return
        val appCtx = context.applicationContext ?: context
        val remaining = leaseManager.effectiveRemainingMs(uriStr)
        if (remaining == Long.MAX_VALUE) {
            // Active drag lease: cancel any pending cleanup timer so drag never loses its URI mid-flight.
            tempMediaRunnables.remove(uriStr)?.let { mainHandler.removeCallbacks(it) }
            runCatching {
                val intent = Intent(SystemServerHook.ACTION_SCHEDULE_TEMP_MEDIA_CLEANUP).apply {
                    setPackage(appCtx.packageName)
                    putExtra("uri", uriStr)
                    putExtra("cancel", true)
                }
                appCtx.sendBroadcast(intent)
            }
            return
        }
        if (remaining == null) {
            tempMediaRunnables.remove(uriStr)?.let { mainHandler.removeCallbacks(it) }
            runCatching {
                val intent = Intent(SystemServerHook.ACTION_SCHEDULE_TEMP_MEDIA_CLEANUP).apply {
                    setPackage(appCtx.packageName)
                    putExtra("uri", uriStr)
                    putExtra("cancel", true)
                }
                appCtx.sendBroadcast(intent)
            }
            cleanupTempMediaUri(appCtx, uriStr, force = false)
            return
        }
        val effectiveDelayMs = (remaining + 50L).coerceIn(200L, 300_000L)
        tempMediaRunnables.remove(uriStr)?.let { mainHandler.removeCallbacks(it) }
        lateinit var cleanupRun: Runnable
        cleanupRun = Runnable {
            tempMediaRunnables.remove(uriStr, cleanupRun)
            cleanupTempMediaUri(appCtx, uriStr, force = false)
        }
        tempMediaRunnables[uriStr] = cleanupRun
        mainHandler.postDelayed(cleanupRun, effectiveDelayMs)

        runCatching {
            val intent = Intent(SystemServerHook.ACTION_SCHEDULE_TEMP_MEDIA_CLEANUP).apply {
                setPackage(appCtx.packageName)
                putExtra("uri", uriStr)
                putExtra("delay_ms", effectiveDelayMs)
            }
            appCtx.sendBroadcast(intent)
        }
    }

    private fun trackShareLeaseForEarlyCleanup(
        context: Context,
        targetPkg: String,
        token: TempMediaLeaseManager.LeaseToken
    ) {
        val appCtx = context.applicationContext ?: context
        if (targetPkg.isBlank() || targetPkg == appCtx.packageName) return
        val nowWallMs = System.currentTimeMillis()
        val generationToSchedule: Int? = synchronized(shareExitWatchLock) {
            val existing = activeShareExitWatches[targetPkg]
            if (existing != null && (nowWallMs - existing.startWallMs) in 0L..SHARE_EXIT_COALESCE_WINDOW_MS) {
                existing.tokens += token
                null
            } else {
                val gen = ++shareExitWatchSeq
                activeShareExitWatches[targetPkg] = ShareExitWatch(
                    targetPkg = targetPkg,
                    startWallMs = nowWallMs,
                    tokens = mutableListOf(token),
                    generation = gen
                )
                gen
            }
        }
        if (generationToSchedule != null) {
            scheduleShareExitProbe(appCtx, targetPkg, generationToSchedule, stepIdx = 0)
        }
    }

    private fun scheduleShareExitProbe(
        appCtx: Context,
        targetPkg: String,
        generation: Int,
        stepIdx: Int
    ) {
        val delayMs = if (stepIdx == 0) {
            SHARE_EXIT_POLL_DELAYS_MS[0]
        } else {
            (SHARE_EXIT_POLL_DELAYS_MS[stepIdx] - SHARE_EXIT_POLL_DELAYS_MS[stepIdx - 1]).coerceAtLeast(500L)
        }
        mainHandler.postDelayed({
            sharedPruneExecutor.execute {
                val snapshot = synchronized(shareExitWatchLock) {
                    val watch = activeShareExitWatches[targetPkg] ?: return@execute
                    if (watch.generation != generation) return@execute
                    Triple(watch.startWallMs, watch.tokens.toList(), watch.generation)
                }
                val (startWallMs, tokensSnapshot, watchGen) = snapshot
                val hasActive = tokensSnapshot.any { leaseManager.hasActiveLease(it.uriString) }
                if (!hasActive) {
                    synchronized(shareExitWatchLock) {
                        if (activeShareExitWatches[targetPkg]?.generation == watchGen) {
                            activeShareExitWatches.remove(targetPkg)
                        }
                    }
                    return@execute
                }
                val leftTarget = runCatching {
                    val usm = appCtx.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                        ?: return@runCatching false
                    val events = usm.queryEvents(startWallMs - 1_000L, System.currentTimeMillis())
                        ?: return@runCatching false
                    val resumedPkgs = ArrayList<String>()
                    val event = UsageEvents.Event()
                    while (events.hasNextEvent()) {
                        events.getNextEvent(event)
                        if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                            val pkg = event.packageName
                            if (!pkg.isNullOrBlank()) resumedPkgs += pkg
                        }
                    }
                    val ignored = buildSet {
                        add(appCtx.packageName)
                        add("android")
                        add("com.android.systemui")
                        add("com.miui.contentextension")
                        add(NativeSidebarGeometry.SECURITY_CENTER_PKG)
                        if (targetPkg == PKG_GEMINI) add(PKG_GOOGLE_APP)
                        else if (targetPkg == PKG_GOOGLE_APP) add(PKG_GEMINI)
                    }
                    hasLeftShareTargetAfterResume(resumedPkgs, targetPkg, ignored)
                }.getOrDefault(false)

                if (leftTarget) {
                    val removed = synchronized(shareExitWatchLock) {
                        val cur = activeShareExitWatches[targetPkg]
                        if (cur != null && cur.generation == watchGen) {
                            activeShareExitWatches.remove(targetPkg)
                            cur.tokens.toList()
                        } else {
                            null
                        }
                    }
                    if (!removed.isNullOrEmpty()) {
                        DiagnosticLogger.i(TAG, "target exited early cleanup pkg=$targetPkg count=${removed.size}")
                        releaseTempMediaLeases(appCtx, removed, extendTtlMs = SHARE_EXIT_GRACE_MS)
                    }
                } else if (stepIdx + 1 < SHARE_EXIT_POLL_DELAYS_MS.size) {
                    scheduleShareExitProbe(appCtx, targetPkg, watchGen, stepIdx + 1)
                } else {
                    synchronized(shareExitWatchLock) {
                        if (activeShareExitWatches[targetPkg]?.generation == watchGen) {
                            activeShareExitWatches.remove(targetPkg)
                        }
                    }
                }
            }
        }, delayMs)
    }

    fun releaseTempMediaLeases(
        context: Context,
        tokens: List<TempMediaLeaseManager.LeaseToken>,
        extendTtlMs: Long = 0L
    ) {
        if (tokens.isEmpty()) return
        val appCtx = context.applicationContext ?: context
        for (token in tokens) {
            val decision = leaseManager.releaseLease(token, extendTtlMs = extendTtlMs)
            if (decision.shouldDeleteNow) {
                scheduleCleanupFromLeaseState(appCtx, token.uriString)
            } else if (decision.nextCleanupDelayMs != null) {
                scheduleCleanupFromLeaseState(appCtx, token.uriString)
            }
        }
    }

    fun rescheduleTempMediaCleanup(context: Context, uris: List<Uri>, delayMs: Long) {
        if (uris.isEmpty()) return
        val appCtx = context.applicationContext ?: context
        for (uri in uris) {
            val uriStr = uri.toString()
            if (!isTempMediaStoreUri(uriStr)) continue
            if (delayMs > 0L) {
                leaseManager.acquireLease(uriStr, TempMediaLeaseManager.LeasePurpose.SHARE, delayMs)
            }
            scheduleCleanupFromLeaseState(appCtx, uriStr)
        }
    }

    fun scheduleStartupTempMediaSweep(context: Context) {
        val appCtx = context.applicationContext ?: context
        sharedPruneExecutor.execute {
            sweepStaleSharedMediaStore(appCtx, force = true)
        }
    }

    fun cleanupTempMediaUri(context: Context, uriString: String? = null, force: Boolean = false) {
        val appCtx = context.applicationContext ?: context
        sharedPruneExecutor.execute {
            val resolver = appCtx.contentResolver
            if (isTempMediaStoreUri(uriString)) {
                val key = uriString!!
                if (leaseManager.tryBeginDelete(key, force = force)) {
                    var deletedOrGone = false
                    try {
                        val uri = Uri.parse(key)
                        runCatching {
                            val deleted = resolver.delete(uri, null, null)
                            deletedOrGone = true
                            if (deleted > 0) {
                                DiagnosticLogger.i(TAG, "temp MediaStore image deleted uri=$key")
                            }
                        }.onFailure { err ->
                            if (err is SecurityException) {
                                deletedOrGone = true
                            } else {
                                DiagnosticLogger.w(TAG, "temp MediaStore delete failed uri=$key err=${err.message}")
                            }
                        }
                    } finally {
                        leaseManager.finishDelete(key, deletedOrGone = deletedOrGone)
                    }
                    if (deletedOrGone) {
                        tempMediaRunnables.remove(key)?.let { mainHandler.removeCallbacks(it) }
                    }
                } else if (!force) {
                    // Guard against early timer wakeup: if bounded lease still has remaining time,
                    // reschedule cleanup so the temp MediaStore row is never leaked.
                    val remaining = leaseManager.effectiveRemainingMs(key)
                    if (remaining != null && remaining != Long.MAX_VALUE) {
                        mainHandler.post { scheduleCleanupFromLeaseState(appCtx, key) }
                    }
                }
            }
            sweepStaleSharedMediaStore(appCtx, force = false)
        }
    }

    private fun sweepStaleSharedMediaStore(context: Context, force: Boolean) {
        val nowMs = System.currentTimeMillis()
        if (!force) {
            val prev = lastSharedSweepMs.get()
            if (nowMs - prev < SHARED_MEDIA_SWEEP_INTERVAL_MS) return
            if (!lastSharedSweepMs.compareAndSet(prev, nowMs)) return
        } else {
            lastSharedSweepMs.set(nowMs)
        }
        runCatching {
            val resolver = context.contentResolver
            val relPrefix = "${Environment.DIRECTORY_PICTURES}/$SHARED_MEDIA_SUBDIR/"
            val projection = arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DATE_ADDED
            )
            val selection = "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
            val selectionArgs = arrayOf("$relPrefix%")
            val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} ASC"
            val nowSec = nowMs / 1000L
            val toDelete = ArrayList<Uri>()
            resolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    val uriStr = uri.toString()
                    if (leaseManager.hasActiveLease(uriStr)) {
                        continue
                    }
                    val addedSec = cursor.getLong(dateCol)
                    if (addedSec > 0L && (nowSec - addedSec) < SHARED_MEDIA_MIN_AGE_SEC) {
                        continue
                    }
                    toDelete += uri
                }
            }
            var deletedCount = 0
            for (delUri in toDelete) {
                val delStr = delUri.toString()
                if (!leaseManager.tryBeginDelete(delStr, force = false)) continue
                var deletedOrGone = false
                try {
                    val removed = runCatching { resolver.delete(delUri, null, null) }.getOrDefault(0)
                    deletedOrGone = true
                    if (removed > 0) deletedCount++
                } finally {
                    leaseManager.finishDelete(delStr, deletedOrGone = deletedOrGone)
                }
                if (deletedOrGone) {
                    tempMediaRunnables.remove(delStr)?.let { mainHandler.removeCallbacks(it) }
                }
            }
            if (deletedCount > 0) {
                DiagnosticLogger.i(TAG, "swept $deletedCount stale temp MediaStore images")
            }
        }
    }

    internal fun buildStagedPortalFileName(
        nowMs: Long,
        seq: Long,
        ext: String,
        isLivePhoto: Boolean
    ): String {
        return if (isLivePhoto) {
            "MVIMG_${nowMs}_${seq}.jpg"
        } else {
            val safeExt = ext.lowercase().ifBlank { "jpg" }
            "share_${nowMs}_${seq}.$safeExt"
        }
    }

    internal fun prestageStashFile(
        context: Context,
        src: File,
        fallbackExt: String,
        isLivePhoto: Boolean = false
    ): File? = stageFileIntoPortalImages(
        context = context,
        src = src,
        fallbackExt = fallbackExt,
        isLivePhoto = isLivePhoto || src.name.startsWith("MVIMG_", ignoreCase = true)
    )

    private fun stageFileIntoPortalImages(
        context: Context,
        src: File,
        fallbackExt: String,
        isLivePhoto: Boolean = false
    ): File? = runCatching {
        val dir = PortalBridgeProvider.captureDir(context)
        PortalBridgeProvider.pruneOldCapturesAsync(dir, 28)
        val ext = src.extension.ifBlank { fallbackExt.ifBlank { "jpg" } }
        val effectiveLive = isLivePhoto || src.name.startsWith("MVIMG_", ignoreCase = true)
        val filename = buildStagedPortalFileName(
            nowMs = System.currentTimeMillis(),
            seq = shareStageSeq.incrementAndGet(),
            ext = ext,
            isLivePhoto = effectiveLive
        )
        val staged = File(dir, filename)
        if (!TransferStationStore.linkOrCopyFile(src, staged)) {
            runCatching { staged.delete() }
            return@runCatching null
        }
        staged.takeIf { it.exists() && it.length() > 0L }
    }.onFailure { err ->
        Log.w(TAG, "stageFileIntoPortalImages failed for ${src.absolutePath}: ${err.message}")
    }.getOrNull()

    private fun computeJpegTargetSize(srcW: Int, srcH: Int): Pair<Int, Int> {
        if (srcW <= 0 || srcH <= 0) return srcW.coerceAtLeast(1) to srcH.coerceAtLeast(1)
        val longest = max(srcW, srcH)
        val shortest = min(srcW, srcH).coerceAtLeast(1)
        val aspect = longest.toFloat() / shortest.toFloat()
        val scale = if (aspect >= 2.5f) {
            val sideScale = 16384f / longest.toFloat()
            val pixels = srcW.toLong() * srcH.toLong()
            val pixelScale = if (pixels > 16_000_000L) {
                sqrt(16_000_000.0 / pixels.toDouble()).toFloat()
            } else {
                1f
            }
            min(1f, min(sideScale, pixelScale))
        } else if (longest > 2560) {
            2560f / longest.toFloat()
        } else {
            1f
        }
        return (srcW * scale).roundToInt().coerceAtLeast(1) to (srcH * scale).roundToInt().coerceAtLeast(1)
    }

    private fun transcodeToStaticJpeg(context: Context, src: File): File? = runCatching {
        // Prefer ImageDecoder on API 28+ so EXIF orientation is applied automatically.
        val decodedBmp: Bitmap? = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(src)) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val (tw, th) = computeJpegTargetSize(info.size.width, info.size.height)
                    if (tw != info.size.width || th != info.size.height) {
                        decoder.setTargetSize(tw, th)
                    }
                }
            }.getOrNull()
        } else {
            null
        }) ?: runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(src.absolutePath, bounds)
            val (targetW, targetH) = if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                computeJpegTargetSize(bounds.outWidth, bounds.outHeight)
            } else {
                2560 to 2560
            }
            val targetMax = max(targetW, targetH)
            var sample = 1
            val maxDim = max(bounds.outWidth, bounds.outHeight)
            while (maxDim > 0 && targetMax > 0 && maxDim / (sample * 2) >= targetMax) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(src.absolutePath, opts)?.let { decoded ->
                val (dw, dh) = computeJpegTargetSize(decoded.width, decoded.height)
                if (dw != decoded.width || dh != decoded.height) {
                    Bitmap.createScaledBitmap(decoded, dw, dh, true).also { scaled ->
                        if (scaled !== decoded && !decoded.isRecycled) decoded.recycle()
                    }
                } else {
                    decoded
                }
            }
        }.getOrNull()
        if (decodedBmp == null) return@runCatching null
        // Composite transparent images onto a white canvas before JPEG compression so alpha
        // regions never turn solid black.
        val bmp: Bitmap = if (decodedBmp.hasAlpha()) {
            val flattened = Bitmap.createBitmap(decodedBmp.width, decodedBmp.height, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(flattened)
            canvas.drawColor(android.graphics.Color.WHITE)
            canvas.drawBitmap(decodedBmp, 0f, 0f, null)
            if (!decodedBmp.isRecycled) decodedBmp.recycle()
            flattened
        } else {
            decodedBmp
        }
        try {
            val dir = PortalBridgeProvider.captureDir(context)
            PortalBridgeProvider.pruneOldCapturesAsync(dir, 28)
            val dst = File(dir, "share_${System.currentTimeMillis()}_${shareStageSeq.incrementAndGet()}.jpg")
            FileOutputStream(dst).use { fos ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 92, fos)
            }
            dst.takeIf { it.exists() && it.length() > 0L }
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }.onFailure { err ->
        Log.w(TAG, "transcodeToStaticJpeg failed for ${src.absolutePath}: ${err.message}")
    }.getOrNull()

    private data class MultiImageShareResult(
        val intent: Intent,
        val downgradedToSingle: Boolean,
        val includedImageIds: Set<Long>
    )

    fun launchStashItems(
        context: Context,
        match: RouteMatch,
        items: List<StashItem>,
        onComplete: ((Set<Long>) -> Unit)? = null
    ): Boolean {
        if (items.isEmpty()) {
            onComplete?.invoke(emptySet())
            return false
        }
        val allIds = items.map { it.id }.toSet()
        val textItems = items.filter { it.kind == StashItemKind.TEXT && it.text.isNotBlank() }
        val imageItems = items.filter { it.kind == StashItemKind.IMAGE && !it.imagePath.isNullOrBlank() }
        val mergedText = TransferStationStore.mergeTexts(items)

        if (match.rule.schemeTemplate == "action://save_gallery" || match.rule.id == "gallery") {
            if (imageItems.isEmpty()) {
                SystemToastHelper.show(context, "未找到可保存的图片")
                onComplete?.invoke(emptySet())
                return false
            }
            return GallerySaver.saveBatchToGallery(
                context = context,
                imagePaths = imageItems.map { it.imagePath }
            ) { savedIndices ->
                val savedIds = savedIndices.mapNotNull { idx -> imageItems.getOrNull(idx)?.id }.toSet()
                onComplete?.invoke(savedIds)
            }
        }

        if (match.rule.schemeTemplate == "action://copy_text" || match.rule.id == "copy") {
            val consumedCopyIds: Set<Long>
            val ok = when {
                mergedText.isNotBlank() && imageItems.isEmpty() -> {
                    val cleanRules = PortalPrefs.getUrlCleanRules()
                    val cleanedText = UrlExtractor.cleanTextUrls(mergedText, cleanRules)
                    val urlCleaned = cleanedText != mergedText
                    val isPureUrl = textItems.size == 1 && urlCleaned &&
                        UrlExtractor.resolveDirectUrl(cleanedText, cleanRules) != null
                    copyTextReliably(context, cleanedText)
                    val msg = when {
                        isPureUrl -> "已复制净链"
                        textItems.size > 1 -> "已合并复制 ${textItems.size} 条文字"
                        else -> "已复制到剪贴板"
                    }
                    SystemToastHelper.show(context, msg)
                    consumedCopyIds = allIds
                    true
                }
                imageItems.isNotEmpty() && mergedText.isBlank() -> {
                    SystemToastHelper.show(context, "图片不支持复制，请拖入目标应用或相册")
                    consumedCopyIds = emptySet()
                    false
                }
                else -> {
                    val cleanedText = UrlExtractor.cleanTextUrls(mergedText, PortalPrefs.getUrlCleanRules())
                    copyTextReliably(context, cleanedText)
                    SystemToastHelper.show(context, "已合并复制文字内容，图片已保留")
                    consumedCopyIds = textItems.map { it.id }.toSet()
                    true
                }
            }
            onComplete?.invoke(if (ok) consumedCopyIds else emptySet())
            return ok
        }

        if (imageItems.isEmpty()) {
            val payload = PortalPayload(
                type = PayloadType.TEXT,
                text = mergedText,
                sourcePackage = textItems.firstOrNull()?.sourcePackage.orEmpty()
            )
            return launchMatch(context, match.copy(queryText = mergedText), payload) { ok ->
                onComplete?.invoke(if (ok) allIds else emptySet())
            }
        }

        if (imageItems.size == 1 && mergedText.isBlank()) {
            val img = imageItems.first()
            val payload = PortalPayload(
                type = img.payloadType,
                text = "",
                imagePath = img.imagePath,
                sourcePackage = img.sourcePackage
            )
            return launchMatch(context, match.copy(queryText = ""), payload) { ok ->
                onComplete?.invoke(if (ok) allIds else emptySet())
            }
        }

        val settings = PortalPrefs.settings.value
        val freeform = match.rule.openInFreeform ?: settings.openInFreeform
        val resolvedPkg = if (match.rule.id == "browser") {
            UrlExtractor.resolveDefaultBrowserPackage(context).orEmpty()
        } else {
            match.rule.packageName
        }

        if (!match.rule.supportsImage && mergedText.isNotBlank()) {
            val firstImg = imageItems.first()
            val copiedImg = copyImageReliably(context, firstImg.imagePath!!, firstImg.payloadType)
            val textPayload = PortalPayload(
                type = PayloadType.TEXT,
                text = mergedText,
                sourcePackage = items.firstOrNull { it.sourcePackage.isNotBlank() }?.sourcePackage.orEmpty()
            )
            val consumed = textItems.map { it.id }.toSet() + if (copiedImg) setOf(firstImg.id) else emptySet()
            return launchMatch(
                context = context,
                match = match.copy(queryText = mergedText),
                payload = textPayload,
                skipAutoCopy = copiedImg
            ) { launchedText ->
                if (launchedText) {
                    val msg = when {
                        copiedImg && imageItems.size > 1 -> "已传入文字并复制首张图片，其余图片已保留"
                        copiedImg -> "已传入文字，图片已复制到剪贴板"
                        else -> "已传入文字，图片已保留"
                    }
                    SystemToastHelper.show(context, msg)
                }
                onComplete?.invoke(if (launchedText) consumed else emptySet())
            }
        }

        val shareResult = buildMultiImageShareIntent(
            context = context,
            imageItems = imageItems,
            targetPkg = resolvedPkg,
            extraText = mergedText,
            explicitActivityName = match.rule.activityName
        )
        if (shareResult == null) {
            Log.w(TAG, "buildMultiImageShareIntent returned null for pkg=$resolvedPkg (images=${imageItems.size}, textLen=${mergedText.length})")
            if (mergedText.isNotBlank()) {
                val textPayload = PortalPayload(
                    type = PayloadType.TEXT,
                    text = mergedText,
                    sourcePackage = items.firstOrNull { it.sourcePackage.isNotBlank() }?.sourcePackage.orEmpty()
                )
                val textOnlyIds = textItems.map { it.id }.toSet()
                return launchMatch(context, match.copy(queryText = mergedText), textPayload) { ok ->
                    onComplete?.invoke(if (ok) textOnlyIds else emptySet())
                }
            }
            if (resolvedPkg.isNotBlank()) {
                val launchIntent = context.packageManager.getLaunchIntentForPackage(resolvedPkg)
                    ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (launchIntent != null) {
                    if (freeform) launchIntent.putExtra(EXTRA_HYPER_HALO_FREEFORM, true)
                    val ok = startWithFreeform(context, launchIntent, resolvedPkg, "", freeform)
                    onComplete?.invoke(if (ok) allIds else emptySet())
                    return ok
                }
            }
            onComplete?.invoke(emptySet())
            return false
        }

        val shareIntent = shareResult.intent
        val consumedIds = if (shareResult.downgradedToSingle) {
            shareResult.includedImageIds + textItems.map { it.id }
        } else {
            allIds
        }

        val canResolveShare = resolvedPkg.isBlank() ||
            resolvedPkg == context.packageName ||
            context.packageManager.resolveActivity(shareIntent, 0) != null
        if (!canResolveShare && mergedText.isNotBlank()) {
            val firstImg = imageItems.first()
            val copiedImg = copyImageReliably(context, firstImg.imagePath!!, firstImg.payloadType)
            val textPayload = PortalPayload(
                type = PayloadType.TEXT,
                text = mergedText,
                sourcePackage = items.firstOrNull { it.sourcePackage.isNotBlank() }?.sourcePackage.orEmpty()
            )
            val consumed = textItems.map { it.id }.toSet() + if (copiedImg) setOf(firstImg.id) else emptySet()
            return launchMatch(
                context = context,
                match = match.copy(queryText = mergedText),
                payload = textPayload,
                skipAutoCopy = copiedImg
            ) { launchedText ->
                if (launchedText) {
                    val msg = when {
                        copiedImg && imageItems.size > 1 -> "该应用不支持直接发图，已传入文字并复制首张图片，其余图片已保留"
                        copiedImg -> "该应用不支持直接发图，已传入文字并复制图片"
                        else -> "该应用不支持直接发图，已传入文字，图片已保留"
                    }
                    SystemToastHelper.show(context, msg)
                }
                onComplete?.invoke(if (launchedText) consumed else emptySet())
            }
        }
        if (!canResolveShare && imageItems.isNotEmpty()) {
            val firstImg = imageItems.first()
            copyImageReliably(context, firstImg.imagePath!!, firstImg.payloadType)
            val fallbackLaunch = if (resolvedPkg.isNotBlank()) {
                context.packageManager.getLaunchIntentForPackage(resolvedPkg)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (freeform) putExtra(EXTRA_HYPER_HALO_FREEFORM, true)
                }
            } else {
                null
            }
            val launched = if (fallbackLaunch != null) {
                startWithFreeform(context, fallbackLaunch, resolvedPkg, "", freeform)
            } else {
                false
            }
            if (launched) {
                SystemToastHelper.show(context, "该应用不支持直接发图，已复制首张图片并打开应用")
            }
            onComplete?.invoke(if (launched) setOf(firstImg.id) else emptySet())
            return launched
        }

        shareIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (freeform) {
            shareIntent.putExtra(EXTRA_HYPER_HALO_FREEFORM, true)
        }
        if (mergedText.isNotBlank()) {
            copyTextReliably(context, mergedText) {
                val launched = startWithFreeform(context, shareIntent, resolvedPkg, mergedText, freeform)
                if (launched) {
                    val msg = if (shareResult.downgradedToSingle) {
                        "该应用仅支持单图，已发送首张并保留其余图片"
                    } else {
                        "已发图并同步复制文字"
                    }
                    SystemToastHelper.show(context, msg)
                }
                onComplete?.invoke(if (launched) consumedIds else emptySet())
            }
            return true
        }
        val launched = startWithFreeform(context, shareIntent, resolvedPkg, mergedText, freeform)
        if (launched && shareResult.downgradedToSingle) {
            SystemToastHelper.show(context, "该应用仅支持单图，已发送首张并保留其余图片")
        }
        onComplete?.invoke(if (launched) consumedIds else emptySet())
        return launched
    }

    internal fun normalizeForegroundSharePackage(
        rawPackage: String,
        isGeminiInstalled: Boolean
    ): String {
        val trimmed = rawPackage.trim()
        if (trimmed == PKG_GOOGLE_APP && isGeminiInstalled) return PKG_GEMINI
        return trimmed
    }

    private fun resolveForegroundTargetPackage(context: Context, rawPackage: String): String {
        val candidate = rawPackage.takeIf {
            it.isNotBlank() &&
                it != context.packageName &&
                it != NativeSidebarGeometry.SECURITY_CENTER_PKG &&
                it != "com.android.systemui"
        }.orEmpty()
        if (candidate.isEmpty()) return ""
        val isGeminiInstalled = if (candidate == PKG_GOOGLE_APP) {
            runCatching { context.packageManager.getPackageInfo(PKG_GEMINI, 0) }.isSuccess
        } else {
            false
        }
        return normalizeForegroundSharePackage(candidate, isGeminiInstalled)
    }

    private fun buildDirectTextIntentForPackage(
        context: Context,
        targetPkg: String,
        text: String
    ): Intent? {
        if (text.isBlank()) return null
        fun resolvable(intent: Intent): Intent? =
            intent.takeIf { context.packageManager.resolveActivity(it, 0) != null }

        if (targetPkg == PKG_GEMINI) {
            val ptIntent = Intent(Intent.ACTION_PROCESS_TEXT).apply {
                type = "text/plain"
                component = ComponentName(PKG_GOOGLE_APP, GEMINI_PROCESS_TEXT_ACTIVITY)
                putExtra(Intent.EXTRA_PROCESS_TEXT, text)
                putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            resolvable(ptIntent)?.let { return it }

            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
                clipData = ClipData.newPlainText("HyperHalo", text)
                component = ComponentName(PKG_GEMINI, GEMINI_SHARE_ACTIVITY)
                if (context.packageManager.resolveActivity(this, 0) == null) {
                    component = null
                    setPackage(PKG_GEMINI)
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return resolvable(sendIntent)
        }

        if (targetPkg == "com.deepseek.chat" || targetPkg == "me.rerere.rikkahub") {
            val ptIntent = Intent(Intent.ACTION_PROCESS_TEXT).apply {
                type = "text/plain"
                setPackage(targetPkg)
                putExtra(Intent.EXTRA_PROCESS_TEXT, text)
                putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            resolvable(ptIntent)?.let { return it }
        }

        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            setPackage(targetPkg)
            putExtra(Intent.EXTRA_TEXT, text)
            clipData = ClipData.newPlainText("HyperHalo", text)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            applyDirectShareComponent(context, this, targetPkg)
        }
        return resolvable(sendIntent)
    }

    private fun applyExplicitOrPrimaryShareComponent(
        context: Context,
        intent: Intent,
        targetPkg: String,
        explicitActivityName: String?
    ): Boolean {
        if (targetPkg.isBlank() || targetPkg == context.packageName) return false
        if (!explicitActivityName.isNullOrBlank()) {
            intent.component = ComponentName(targetPkg, explicitActivityName)
            if (context.packageManager.resolveActivity(intent, 0) != null) {
                return true
            }
            intent.component = null
        }
        intent.setPackage(targetPkg)
        applyDirectShareComponent(context, intent, targetPkg)
        return false
    }

    private fun applyDirectShareComponent(context: Context, intent: Intent, targetPkg: String) {
        if (intent.component != null || targetPkg.isBlank() || targetPkg == context.packageName) return
        val resolved = runCatching {
            context.packageManager.queryIntentActivities(intent, 0)
        }.getOrDefault(emptyList())
        val candidates = resolved.mapNotNull { ri ->
            val ai = ri.activityInfo ?: return@mapNotNull null
            if (ai.packageName == targetPkg && ai.exported && ai.enabled) ai.name else null
        }.distinct()
        val chosen = pickPrimaryShareActivity(targetPkg, candidates) ?: return
        intent.component = ComponentName(targetPkg, chosen)
    }

    fun deliverFallbackToForegroundApp(
        context: Context,
        items: List<StashItem>,
        foregroundPackage: String
    ): Boolean {
        if (items.isEmpty()) return false
        val textItems = items.filter { it.kind == StashItemKind.TEXT && it.text.isNotBlank() }
        val imageItems = items.filter { it.kind == StashItemKind.IMAGE && !it.imagePath.isNullOrBlank() }
        val mergedText = TransferStationStore.mergeTexts(items)
        val validTargetPkg = resolveForegroundTargetPackage(context, foregroundPackage)

        return when {
            imageItems.isEmpty() -> {
                if (mergedText.isBlank()) return false
                copyTextReliably(context, mergedText)
                if (validTargetPkg in DIRECT_TEXT_FALLBACK_PACKAGES) {
                    val directIntent = buildDirectTextIntentForPackage(context, validTargetPkg, mergedText)
                    if (directIntent != null) {
                        val launched = runCatching {
                            context.startActivity(directIntent)
                            true
                        }.getOrDefault(false)
                        if (launched) {
                            SystemToastHelper.show(context, "已填入当前应用")
                            return true
                        }
                    }
                }
                val msg = if (textItems.size > 1) "已合并复制 ${textItems.size} 条文字" else "已复制到剪贴板"
                SystemToastHelper.show(context, msg)
                true
            }
            else -> {
                val shareResult = if (validTargetPkg.isNotEmpty()) {
                    buildMultiImageShareIntent(
                        context = context,
                        imageItems = imageItems,
                        targetPkg = validTargetPkg,
                        extraText = mergedText
                    )
                } else {
                    null
                }
                val shareIntent = shareResult?.intent?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                val canShareToFg = shareIntent != null &&
                    context.packageManager.resolveActivity(shareIntent, 0) != null
                if (canShareToFg && shareIntent != null) {
                    if (mergedText.isNotBlank()) {
                        copyTextReliably(context, mergedText) {
                            val sent = runCatching {
                                context.startActivity(shareIntent)
                                true
                            }.getOrDefault(false)
                            if (sent) {
                                SystemToastHelper.show(context, "已发送图片，文字已复制到剪贴板")
                            }
                        }
                        return true
                    }
                    val sent = runCatching {
                        context.startActivity(shareIntent)
                        true
                    }.getOrDefault(false)
                    if (sent) {
                        SystemToastHelper.show(context, "已发送图片到当前应用")
                        return true
                    }
                }
                // Receiver does not accept direct image share: write a single composite ClipData
                // (text + first image URI) instead of two conflicting sequential clipboard writes.
                val firstImg = imageItems.first()
                if (mergedText.isNotBlank()) {
                    val file = File(firstImg.imagePath!!)
                    val uriPair = if (file.exists() && file.length() > 0L) {
                        val fmt = GallerySaver.detectFileFormat(file)
                        prepareShareableUriWithLease(
                            context = context,
                            file = file,
                            format = fmt,
                            targetPkg = "",
                            payloadType = firstImg.payloadType,
                            tempMediaTtlMs = CLIPBOARD_TEMP_MEDIA_TTL_MS,
                            leasePurpose = TempMediaLeaseManager.LeasePurpose.CLIPBOARD
                        )
                    } else {
                        null
                    }
                    if (uriPair != null) {
                        val appCtx = context.applicationContext ?: context
                        val desc = ClipDescription(
                            "HyperHaloMixed",
                            arrayOf(ClipDescription.MIMETYPE_TEXT_PLAIN, uriPair.second)
                        )
                        val clip = ClipData(desc, ClipData.Item(mergedText, null, uriPair.first))
                        runCatching {
                            val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(clip)
                        }
                        writeClipWithFocusFallback(appCtx, clip)
                        SystemToastHelper.show(context, "已将文字与首张图片复制到剪贴板")
                        return true
                    }
                    copyTextReliably(context, mergedText)
                    SystemToastHelper.show(context, "已复制文字到剪贴板")
                    return true
                }
                val copied = copyImageReliably(context, firstImg.imagePath!!, firstImg.payloadType)
                if (copied) {
                    SystemToastHelper.show(context, "已复制图片到剪贴板")
                }
                copied
            }
        }
    }

    fun deliverImagesToForegroundApp(
        context: Context,
        imageItems: List<StashItem>,
        foregroundPackage: String,
        toastMessage: String = "文字已填入，请发送图片"
    ): Boolean {
        if (imageItems.isEmpty()) return false
        val validTargetPkg = resolveForegroundTargetPackage(context, foregroundPackage)
        val shareIntent = if (validTargetPkg.isNotEmpty()) {
            buildMultiImageShareIntent(
                context = context,
                imageItems = imageItems,
                targetPkg = validTargetPkg,
                extraText = ""
            )?.intent?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        } else {
            null
        }
        val canShareToFg = shareIntent != null &&
            context.packageManager.resolveActivity(shareIntent, 0) != null
        if (canShareToFg && shareIntent != null) {
            val sent = runCatching {
                context.startActivity(shareIntent)
                true
            }.getOrDefault(false)
            if (sent) {
                SystemToastHelper.show(context, toastMessage)
                return true
            }
        }
        val firstImg = imageItems.firstOrNull { !it.imagePath.isNullOrBlank() } ?: return false
        val copied = copyImageReliably(context, firstImg.imagePath!!, firstImg.payloadType)
        if (copied) {
            SystemToastHelper.show(context, toastMessage)
        }
        return copied
    }

    private fun buildMultiImageShareIntent(
        context: Context,
        imageItems: List<StashItem>,
        targetPkg: String,
        extraText: String,
        explicitActivityName: String? = null
    ): MultiImageShareResult? {
        val isMultiImage = imageItems.size > 1
        val uris = ArrayList<Uri>(imageItems.size)
        val includedIds = ArrayList<Long>(imageItems.size)
        val mimeTypes = mutableSetOf<String>()
        for (item in imageItems) {
            val file = item.imagePath?.let { File(it) }?.takeIf { it.exists() && it.length() > 0L } ?: continue
            val format = GallerySaver.detectFileFormat(file)
            val forceCompat = shouldForceStaticJpegForShare(
                targetPkg = targetPkg,
                format = format,
                payloadType = item.payloadType,
                isMultiImage = isMultiImage
            )
            val pair = prepareShareableUri(
                context = context,
                file = file,
                format = format,
                targetPkg = targetPkg,
                payloadType = item.payloadType,
                forceJpegForCompatibility = forceCompat
            ) ?: continue
            uris += pair.first
            includedIds += item.id
            mimeTypes += pair.second
        }
        if (uris.isEmpty()) return null
        if (targetPkg.isNotBlank() && targetPkg != context.packageName) {
            for (uri in uris) {
                runCatching {
                    context.grantUriPermission(targetPkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                if (targetPkg == PKG_GEMINI) {
                    runCatching {
                        context.grantUriPermission(PKG_GOOGLE_APP, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
            }
        }
        val mime = if (mimeTypes.size == 1) mimeTypes.first() else "image/*"
        val isQqFamily = targetPkg in setOf("com.tencent.mobileqq", "com.tencent.tim")
        fun buildSingleSendIntent(): Intent = Intent(Intent.ACTION_SEND).apply {
            val singleMime = mimeTypes.firstOrNull() ?: "image/jpeg"
            type = singleMime
            putExtra(Intent.EXTRA_STREAM, uris.first())
            clipData = buildUriClipData("HyperHaloStash", listOf(uris.first()), listOf(singleMime))
            if (extraText.isNotBlank() && !isQqFamily) putExtra(Intent.EXTRA_TEXT, extraText)
            val useExplicit = !explicitActivityName.isNullOrBlank() &&
                targetPkg.isNotBlank() &&
                targetPkg != context.packageName
            if (useExplicit && applyExplicitOrPrimaryShareComponent(context, this, targetPkg, explicitActivityName)) {
                if (targetPkg == "com.tencent.mm" && extraText.isNotBlank()) {
                    if (explicitActivityName == "com.tencent.mm.ui.tools.ShareImgUI") {
                        putExtra(EXTRA_WECHAT_SHARE_CAPTION, extraText)
                    } else if (explicitActivityName == "com.tencent.mm.ui.tools.ShareToTimeLineUI") {
                        putExtra("Kdescription", extraText)
                    }
                }
            } else if (targetPkg == "com.tencent.mm") {
                if (extraText.isNotBlank()) {
                    putExtra(EXTRA_WECHAT_SHARE_CAPTION, extraText)
                }
                component = ComponentName("com.tencent.mm", "com.tencent.mm.ui.tools.ShareImgUI")
                if (context.packageManager.resolveActivity(this, 0) == null) {
                    component = null
                    setPackage("com.tencent.mm")
                }
            } else if (targetPkg == PKG_GEMINI) {
                component = ComponentName(PKG_GEMINI, GEMINI_SHARE_ACTIVITY)
                if (context.packageManager.resolveActivity(this, 0) == null) {
                    component = null
                    setPackage(PKG_GEMINI)
                }
            } else if (targetPkg.isNotBlank() && targetPkg != context.packageName) {
                setPackage(targetPkg)
                applyDirectShareComponent(context, this, targetPkg)
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return if (uris.size == 1) {
            MultiImageShareResult(
                intent = buildSingleSendIntent(),
                downgradedToSingle = false,
                includedImageIds = includedIds.toSet()
            )
        } else {
            val clip = buildUriClipData("HyperHaloStash", uris, mimeTypes.toList())
            val multiIntent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                val useExplicit = !explicitActivityName.isNullOrBlank() &&
                    targetPkg.isNotBlank() &&
                    targetPkg != context.packageName
                if (useExplicit) {
                    type = if (targetPkg == "com.tencent.mm") "image/*" else mime
                    if (targetPkg == "com.tencent.mm" && extraText.isNotBlank()) {
                        if (explicitActivityName == "com.tencent.mm.ui.tools.ShareImgUI") {
                            putExtra(EXTRA_WECHAT_SHARE_CAPTION, extraText)
                        } else if (explicitActivityName == "com.tencent.mm.ui.tools.ShareToTimeLineUI") {
                            putExtra("Kdescription", extraText)
                        }
                    } else if (extraText.isNotBlank() && !isQqFamily) {
                        putExtra(Intent.EXTRA_TEXT, extraText)
                    }
                    component = ComponentName(targetPkg, explicitActivityName!!)
                } else if (targetPkg == "com.tencent.mm") {
                    // WeChat ShareImgUI rejects ACTION_SEND_MULTIPLE containing EXTRA_TEXT or non-image/* MIME.
                    // Pass caption via our private extra so WeChatScanHook auto-fills the dialog's message box.
                    type = "image/*"
                    if (extraText.isNotBlank()) {
                        putExtra(EXTRA_WECHAT_SHARE_CAPTION, extraText)
                    }
                    component = ComponentName("com.tencent.mm", "com.tencent.mm.ui.tools.ShareImgUI")
                    if (context.packageManager.resolveActivity(this, 0) == null) {
                        component = null
                        setPackage("com.tencent.mm")
                    }
                } else if (targetPkg == PKG_GEMINI) {
                    type = mime
                    if (extraText.isNotBlank()) putExtra(Intent.EXTRA_TEXT, extraText)
                    component = ComponentName(PKG_GEMINI, GEMINI_SHARE_ACTIVITY)
                    if (context.packageManager.resolveActivity(this, 0) == null) {
                        component = null
                        setPackage(PKG_GEMINI)
                    }
                } else {
                    type = mime
                    if (extraText.isNotBlank() && !isQqFamily) putExtra(Intent.EXTRA_TEXT, extraText)
                    if (targetPkg.isNotBlank() && targetPkg != context.packageName) {
                        setPackage(targetPkg)
                        applyDirectShareComponent(context, this, targetPkg)
                    }
                }
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (targetPkg.isNotBlank() &&
                targetPkg != context.packageName &&
                context.packageManager.resolveActivity(multiIntent, 0) == null
            ) {
                // Gracefully downgrade to single-image + text share if target app lacks ACTION_SEND_MULTIPLE,
                // keeping remaining images in TransferStationStore instead of silently dropping them.
                MultiImageShareResult(
                    intent = buildSingleSendIntent(),
                    downgradedToSingle = true,
                    includedImageIds = setOf(includedIds.first())
                )
            } else {
                MultiImageShareResult(
                    intent = multiIntent,
                    downgradedToSingle = false,
                    includedImageIds = includedIds.toSet()
                )
            }
        }
    }

    fun launchDirectUri(
        context: Context,
        uriString: String,
        targetPackage: String? = null,
        sourceText: String = ""
    ): Boolean {
        val rawUri = uriString.trim()
        val parsedInitial = runCatching { Uri.parse(rawUri) }.getOrNull() ?: return false
        val scheme = parsedInitial.scheme?.lowercase().orEmpty()
        if (scheme !in SAFE_DIRECT_SCHEMES) return false

        val isWebLink = scheme == "http" || scheme == "https"
        val shareCode = if (isWebLink) {
            UrlExtractor.extractShareCode(sourceText).takeIf { !it.isNullOrBlank() }
                ?: UrlExtractor.extractShareCode(rawUri)
        } else {
            null
        }
        val finalUriStr = if (shareCode != null) {
            UrlExtractor.appendBaiduPanPwdIfNeeded(rawUri, shareCode)
        } else {
            rawUri
        }
        val parsed = runCatching { Uri.parse(finalUriStr) }.getOrNull() ?: parsedInitial

        val freeform = PortalPrefs.settings.value.openInFreeform
        val intent = Intent(Intent.ACTION_VIEW, parsed).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!targetPackage.isNullOrBlank() && !isWebLink) {
                setPackage(targetPackage)
            }
            if (freeform) {
                putExtra(EXTRA_HYPER_HALO_FREEFORM, true)
            }
        }
        if (shareCode != null) {
            copyTextReliably(context, shareCode)
        }
        val launched = startWithFreeform(context, intent, targetPackage.orEmpty(), finalUriStr, freeform)
        if (launched && shareCode != null) {
            SystemToastHelper.show(context, "已打开链接，自动复制提取码：$shareCode")
        }
        return launched
    }

    fun isMiuiBackgroundPopupAllowed(context: Context): Boolean {
        return runCatching {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return true
            val method = AppOpsManager::class.java.getMethod(
                "checkOpNoThrow",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java
            )
            val mode = method.invoke(appOps, 10021, Process.myUid(), context.packageName) as? Int
            mode == null || mode == AppOpsManager.MODE_ALLOWED
        }.getOrDefault(true)
    }

    fun ensureMiuiBackgroundPopupAllowedAsync(context: Context) {
        val appCtx = context.applicationContext ?: context
        if (isMiuiBackgroundPopupAllowed(appCtx)) return
        if (!bgPopupGrantAttempted.compareAndSet(false, true)) return
        sharedPruneExecutor.execute {
            val ok = RootScreenCapture.ensureMiuiBackgroundPopupAllowedSync(appCtx.packageName)
            DiagnosticLogger.i(TAG, "MIUIOP(10021) auto-grant ok=$ok")
        }
    }

    private fun startWithFreeform(
        context: Context,
        intent: Intent,
        targetPackage: String,
        fallbackQuery: String,
        freeform: Boolean,
        fallbackImagePath: String? = null,
        fallbackImageType: PayloadType = PayloadType.IMAGE,
        fallbackCopyText: String? = null
    ): Boolean {
        val streamAuthority = runCatching {
            @Suppress("DEPRECATION")
            val single = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
            }
            single?.authority
        }.getOrNull()
        val bgPopupAllowed = isMiuiBackgroundPopupAllowed(context)
        if (!bgPopupAllowed) {
            ensureMiuiBackgroundPopupAllowedAsync(context)
        }
        DiagnosticLogger.i(
            TAG,
            "launch target=$targetPackage action=${intent.action} type=${intent.type} freeform=$freeform bgPopupAllowed=$bgPopupAllowed uriAuthority=${streamAuthority ?: "none"}"
        )
        return try {
            val options = if (freeform) {
                createFreeformOptions(context, targetPackage)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ActivityOptions.makeBasic().also { allowBackgroundStart(it) }
            } else {
                null
            }
            if (options != null) {
                context.startActivity(intent, options.toBundle())
            } else {
                context.startActivity(intent)
            }
            true
        } catch (err: Throwable) {
            Log.w(TAG, "Primary launch failed ($targetPackage): ${err.message}")
            DiagnosticLogger.w(TAG, "Primary launch failed target=$targetPackage freeform=$freeform err=${err.message}")
            // Fallback 0: if freeform launch failed, retry the exact same Intent in a normal window.
            val launchedNormal = if (freeform) {
                runCatching {
                    val normalIntent = Intent(intent).apply {
                        removeExtra(EXTRA_HYPER_HALO_FREEFORM)
                    }
                    val normalOptions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        ActivityOptions.makeBasic().also { allowBackgroundStart(it) }
                    } else {
                        null
                    }
                    if (normalOptions != null) {
                        context.startActivity(normalIntent, normalOptions.toBundle())
                    } else {
                        context.startActivity(normalIntent)
                    }
                    DiagnosticLogger.i(TAG, "Normal-window retry succeeded target=$targetPackage action=${normalIntent.action}")
                    true
                }.onFailure { retryErr ->
                    DiagnosticLogger.w(TAG, "Normal-window retry failed target=$targetPackage err=${retryErr.message}")
                }.getOrDefault(false)
            } else {
                false
            }
            if (launchedNormal) return true
            // Fallback 1: launch target app main activity directly (prepare clipboard so the app can still receive the content)
            val launchedMain = if (targetPackage.isNotBlank()) {
                runCatching {
                    val launchIntent = context.packageManager.getLaunchIntentForPackage(targetPackage)
                        ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (launchIntent != null) {
                        val copiedImage = if (!fallbackImagePath.isNullOrBlank()) {
                            copyImageReliably(context, fallbackImagePath, fallbackImageType)
                        } else {
                            false
                        }
                        if (!copiedImage && !fallbackCopyText.isNullOrBlank()) {
                            copyTextReliably(context, fallbackCopyText)
                        }
                        if (freeform) launchIntent.putExtra(EXTRA_HYPER_HALO_FREEFORM, true)
                        val options = if (freeform) createFreeformOptions(context, targetPackage) else null
                        if (options != null) {
                            context.startActivity(launchIntent, options.toBundle())
                        } else {
                            context.startActivity(launchIntent)
                        }
                        if (copiedImage) {
                            SystemToastHelper.show(context, "该应用不支持直接发图，已复制图片并打开应用")
                        }
                        true
                    } else {
                        false
                    }
                }.getOrDefault(false)
            } else {
                false
            }
            if (launchedMain) return true
            if (fallbackQuery.isNotBlank()) {
                // Fallback 2: generic web search
                runCatching {
                    val fallback = Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://www.bing.com/search?q=${IntentRouter.encodeQueryParam(fallbackQuery)}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(fallback)
                }
            }
            false
        }
    }

    internal fun buildWeChatMiniProgramIntent(
        context: Context,
        link: SmartEntityExtractor.WeChatMiniProgramLink
    ): Intent? {
        return when (link.kind) {
            SmartEntityExtractor.WeChatMiniProgramLinkKind.WEIXIN_SCHEME -> {
                Intent(Intent.ACTION_VIEW, Uri.parse(link.rawLink)).apply {
                    setPackage("com.tencent.mm")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            SmartEntityExtractor.WeChatMiniProgramLinkKind.WXA_URL -> {
                Intent(Intent.ACTION_VIEW, Uri.parse(link.rawLink)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            SmartEntityExtractor.WeChatMiniProgramLinkKind.SHORT_LINK -> {
                copyTextReliably(context, link.rawLink)
                context.packageManager.getLaunchIntentForPackage("com.tencent.mm")?.apply {
                    putExtra(EXTRA_WECHAT_MINIPROGRAM_SHORTLINK, link.rawLink)
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                }
            }
        }
    }

    private fun buildIntent(
        context: Context,
        match: RouteMatch,
        payload: PortalPayload,
        resolvedPackage: String = match.rule.packageName
    ): Intent? {
        val imagePath = payload.imagePath
        val isImage = imagePath != null && payload.type in setOf(
            PayloadType.IMAGE, PayloadType.SCREENSHOT, PayloadType.GIF, PayloadType.LIVE_PHOTO
        )

        if (isImage && match.rule.supportsImage) {
            val file = File(imagePath)
            if (file.exists()) {
                val targetPkg = resolvedPackage
                val format = GallerySaver.detectFileFormat(file)
                val forceCompat = shouldForceStaticJpegForShare(
                    targetPkg = targetPkg,
                    format = format,
                    payloadType = payload.type,
                    isMultiImage = false
                )
                val pair = prepareShareableUri(
                    context = context,
                    file = file,
                    format = format,
                    targetPkg = targetPkg,
                    payloadType = payload.type,
                    forceJpegForCompatibility = forceCompat
                )
                if (pair != null) {
                    val (uri, mimeType) = pair
                    val isQqFamily = targetPkg in setOf("com.tencent.mobileqq", "com.tencent.tim")
                    val captionText = match.queryText.ifBlank { payload.text }.trim()
                    val explicitAct = match.rule.activityName
                    return Intent(Intent.ACTION_SEND).apply {
                        type = mimeType
                        putExtra(Intent.EXTRA_STREAM, uri)
                        clipData = buildUriClipData("HyperHalo", listOf(uri), listOf(mimeType))
                        if (captionText.isNotBlank() && !isQqFamily) {
                            putExtra(Intent.EXTRA_TEXT, captionText)
                        }
                        val useExplicit = !explicitAct.isNullOrBlank() &&
                            targetPkg.isNotBlank() &&
                            targetPkg != context.packageName
                        if (useExplicit && applyExplicitOrPrimaryShareComponent(context, this, targetPkg, explicitAct)) {
                            if (targetPkg == "com.tencent.mm" && captionText.isNotBlank()) {
                                if (explicitAct == "com.tencent.mm.ui.tools.ShareImgUI") {
                                    putExtra(EXTRA_WECHAT_SHARE_CAPTION, captionText)
                                } else if (explicitAct == "com.tencent.mm.ui.tools.ShareToTimeLineUI") {
                                    putExtra("Kdescription", captionText)
                                }
                            }
                        } else if (targetPkg == "com.tencent.mm") {
                            if (captionText.isNotBlank()) {
                                putExtra(EXTRA_WECHAT_SHARE_CAPTION, captionText)
                            }
                            component = ComponentName("com.tencent.mm", "com.tencent.mm.ui.tools.ShareImgUI")
                            if (context.packageManager.resolveActivity(this, 0) == null) {
                                component = null
                                setPackage("com.tencent.mm")
                            }
                        } else if (targetPkg.isNotBlank() && targetPkg != context.packageName) {
                            setPackage(targetPkg)
                            applyDirectShareComponent(context, this, targetPkg)
                        }
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
            }
        }

        if (payload.isTextLike &&
            match.rule.activityName.isNullOrBlank() &&
            (match.rule.id == "wechat" || resolvedPackage == "com.tencent.mm")
        ) {
            val rawCandidate = match.queryText.ifBlank { payload.text }
            val mpLink = SmartEntityExtractor.extractWeChatMiniProgramLink(rawCandidate)
                ?: SmartEntityExtractor.extractWeChatMiniProgramLink(payload.text)
            if (mpLink != null) {
                buildWeChatMiniProgramIntent(context, mpLink)?.let { return it }
            }
        }

        if (match.rule.schemeTemplate == "action://dial_phone" || match.rule.id == "dial") {
            val phone = match.queryText.trim().ifBlank {
                SmartEntityExtractor.extractPhoneNumber(payload.text).orEmpty()
            }
            if (phone.isEmpty()) return null
            return Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(phone)}"))
        }

        if (match.rule.schemeTemplate == "action://save_contact" || match.rule.id == "save_contact") {
            val phone = match.queryText.trim().ifBlank {
                SmartEntityExtractor.extractPhoneNumber(payload.text).orEmpty()
            }
            if (phone.isEmpty()) return null
            return Intent(ContactsContract.Intents.Insert.ACTION).apply {
                type = ContactsContract.RawContacts.CONTENT_TYPE
                putExtra(ContactsContract.Intents.Insert.PHONE, phone)
            }
        }

        if (match.rule.schemeTemplate == "action://create_calendar_event" || match.rule.id == "calendar") {
            val rawText = match.queryText.ifBlank { payload.text }.trim()
            val event = CalendarEventExtractor.extractOrFallback(rawText)
            val calIntent = Intent(Intent.ACTION_INSERT).apply {
                data = CalendarContract.Events.CONTENT_URI
                putExtra(CalendarContract.Events.TITLE, event.title)
                putExtra(CalendarContract.Events.DESCRIPTION, event.description)
                event.location?.takeIf { it.isNotBlank() }?.let {
                    putExtra(CalendarContract.Events.EVENT_LOCATION, it)
                }
                event.beginTimeMillis?.let {
                    putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, it)
                }
                event.endTimeMillis?.let {
                    putExtra(CalendarContract.EXTRA_EVENT_END_TIME, it)
                }
                if (event.allDay) {
                    putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, true)
                }
            }
            val preferredPkg = listOf(
                resolvedPackage,
                "com.android.calendar",
                "com.google.android.calendar"
            ).firstOrNull { pkg ->
                pkg.isNotBlank() && context.packageManager.resolveActivity(
                    Intent(calIntent).setPackage(pkg),
                    0
                ) != null
            }
            if (preferredPkg != null) {
                calIntent.setPackage(preferredPkg)
            }
            return calIntent
        }

        if (match.rule.id == "gemini" && match.rule.activityName.isNullOrBlank()) {
            val ptIntent = Intent(Intent.ACTION_PROCESS_TEXT).apply {
                type = "text/plain"
                component = ComponentName(
                    "com.google.android.googlequicksearchbox",
                    "com.google.android.apps.search.assistant.surfaces.voice.robin.launcher.ProcessTextGatewayActivity"
                )
                putExtra(Intent.EXTRA_PROCESS_TEXT, match.queryText)
                putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
            }
            if (context.packageManager.resolveActivity(ptIntent, 0) != null) {
                return ptIntent
            }
            return Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, match.queryText)
                clipData = ClipData.newPlainText("HyperHalo", match.queryText)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                setPackage(match.rule.packageName)
            }
        }

        if (match.rule.schemeTemplate == "action://process_text" || match.rule.kind == TargetKind.PROCESS_TEXT) {
            val ptIntent = Intent(Intent.ACTION_PROCESS_TEXT).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_PROCESS_TEXT, match.queryText)
                putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
                val actName = match.rule.activityName?.takeIf { it.isNotBlank() }
                if (actName != null && match.rule.packageName.isNotBlank()) {
                    component = ComponentName(match.rule.packageName, actName)
                } else if (match.rule.packageName.isNotBlank()) {
                    setPackage(match.rule.packageName)
                }
            }
            if (context.packageManager.resolveActivity(ptIntent, 0) != null) {
                return ptIntent
            }
            return Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, match.queryText)
                clipData = ClipData.newPlainText("HyperHalo", match.queryText)
                if (match.rule.packageName.isNotBlank()) {
                    setPackage(match.rule.packageName)
                }
            }
        }

        if (match.rule.schemeTemplate == "action://wechat_scan") {
            val scanUri = prepareWeChatScanImageUri(context, payload.imagePath)
            val attachScanUri: Intent.() -> Unit = {
                if (scanUri != null) {
                    putExtra(EXTRA_WECHAT_SCAN_IMAGE_URI, scanUri.toString())
                    clipData = ClipData.newUri(context.contentResolver, "HyperHaloQr", scanUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            val shortcutIntent = Intent("com.tencent.mm.ui.ShortCutDispatchAction").apply {
                component = ComponentName("com.tencent.mm", "com.tencent.mm.ui.ShortCutDispatchActivity")
                putExtra("LauncherUI.Shortcut.LaunchType", "launch_type_scan_qrcode")
                attachScanUri()
            }
            if (context.packageManager.resolveActivity(shortcutIntent, 0) != null) {
                return shortcutIntent
            }
            return context.packageManager.getLaunchIntentForPackage("com.tencent.mm")?.apply {
                putExtra("LauncherUI.From.Scaner.Shortcut", true)
                attachScanUri()
            }
        }

        if (match.rule.schemeTemplate == "action://share" || match.rule.schemeTemplate == "action://share_text") {
            return Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, match.queryText)
                clipData = ClipData.newPlainText("HyperHalo", match.queryText)
                if (match.rule.packageName.isNotBlank()) {
                    applyExplicitOrPrimaryShareComponent(
                        context = context,
                        intent = this,
                        targetPkg = match.rule.packageName,
                        explicitActivityName = match.rule.activityName
                    )
                }
            }
        }

        if (match.rule.id == "jd") {
            val query = IntentRouter.cleanShoppingQuery(match.queryText)
            val jdSend = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                component = ComponentName(
                    "com.jingdong.app.mall",
                    "com.jingdong.app.mall.search.SearchBridgeActivity"
                )
                putExtra(Intent.EXTRA_TEXT, query)
                clipData = ClipData.newPlainText("HyperHalo", query)
            }
            if (context.packageManager.resolveActivity(jdSend, 0) != null) {
                return jdSend
            }
            val jdJson = org.json.JSONObject()
                .put("category", "jump")
                .put("des", "productList")
                .put("keyWord", query)
                .put("from", "search")
                .toString()
            val fallbackUri = "openapp.jdmobile://virtual?params=${IntentRouter.encodeQueryParam(jdJson)}"
            return Intent(Intent.ACTION_VIEW, Uri.parse(fallbackUri)).apply {
                setPackage("com.jingdong.app.mall")
            }
        }

        if (match.rule.id == "taobao") {
            val query = IntentRouter.cleanShoppingQuery(match.queryText)
            val tbUri = IntentRouter.buildTargetUri(match.rule, query)
            val tbIntent = Intent(Intent.ACTION_VIEW, Uri.parse(tbUri)).apply {
                component = ComponentName(
                    "com.taobao.taobao",
                    "com.taobao.browser.BrowserActivity"
                )
            }
            if (context.packageManager.resolveActivity(tbIntent, 0) != null) {
                return tbIntent
            }
            return Intent(Intent.ACTION_VIEW, Uri.parse(tbUri)).apply {
                setPackage("com.taobao.taobao")
            }
        }

        val targetUri = IntentRouter.buildTargetUri(
            rule = match.rule,
            query = match.queryText,
            extractedGroups = match.extractedGroups,
            manualSelection = match.manualSelection
        )
        if (!isSafeCustomRuleUri(targetUri)) {
            Log.w(TAG, "Blocked unsafe URI scheme from rule=${match.rule.id}: $targetUri")
            return null
        }
        return Intent(Intent.ACTION_VIEW, Uri.parse(targetUri)).apply {
            if (match.rule.id == "netease") {
                component = ComponentName(
                    "com.netease.cloudmusic",
                    "com.netease.cloudmusic.activity.RedirectActivity"
                )
            } else if (resolvedPackage.isNotBlank()) {
                setPackage(resolvedPackage)
            }
        }
    }

    private fun prepareWeChatScanImageUri(context: Context, imagePath: String?): Uri? {
        val path = imagePath?.trim().orEmpty()
        if (path.isEmpty() || !PortalBridgeProvider.isAllowedImagePath(context, path)) return null
        val srcFile = File(path)
        if (!srcFile.exists() || srcFile.length() <= 0L) return null

        val authority = "${BuildConfig.APPLICATION_ID}.fileprovider"
        val uri = runCatching {
            FileProvider.getUriForFile(context, authority, srcFile)
        }.getOrElse {
            runCatching {
                val dir = PortalBridgeProvider.captureDir(context)
                PortalBridgeProvider.pruneOldCapturesAsync(dir, 28)
                val ext = srcFile.extension.ifBlank { "png" }
                val staged = File(dir, "qr_scan_${System.currentTimeMillis()}_${shareStageSeq.incrementAndGet()}.$ext")
                if (!TransferStationStore.linkOrCopyFile(srcFile, staged)) {
                    throw IllegalStateException("link/copy failed")
                }
                FileProvider.getUriForFile(context, authority, staged)
            }.getOrNull()
        } ?: return null

        runCatching {
            context.grantUriPermission("com.tencent.mm", uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return uri
    }

    private fun createFreeformOptions(context: Context, targetPackage: String): ActivityOptions? {
        val effectivePkg = targetPackage.ifBlank { context.packageName }

        // 1. Try HyperOS / MIUI native MiuiMultiWindowUtils first (matched against HyperOS 4.0)
        runCatching {
            val clazz = Class.forName("android.util.MiuiMultiWindowUtils")
            val opt = runCatching {
                clazz.getMethod(
                    "getActivityOptions",
                    Context::class.java,
                    String::class.java,
                    Boolean::class.javaPrimitiveType
                ).invoke(null, context, effectivePkg, true) as? ActivityOptions
            }.getOrNull() ?: runCatching {
                clazz.getMethod(
                    "getActivityOptions",
                    Context::class.java,
                    String::class.java,
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType
                ).invoke(null, context, effectivePkg, true, false) as? ActivityOptions
            }.getOrNull() ?: runCatching {
                clazz.getMethod(
                    "getActivityOptions",
                    Context::class.java,
                    String::class.java
                ).invoke(null, context, effectivePkg) as? ActivityOptions
            }.getOrNull()

            if (opt != null) {
                allowBackgroundStart(opt)
                return opt
            }
        }

        // 2. Fallback to AOSP standard ActivityOptions + WINDOWING_MODE_FREEFORM (5)
        return runCatching {
            val options = ActivityOptions.makeBasic()
            val setMode = ActivityOptions::class.java.getMethod(
                "setLaunchWindowingMode",
                Int::class.javaPrimitiveType
            )
            setMode.invoke(options, WINDOWING_MODE_FREEFORM)

            val dm = context.resources.displayMetrics
            val w = (dm.widthPixels * 0.78f).toInt()
            val h = (dm.heightPixels * 0.56f).toInt()
            val left = (dm.widthPixels - w) / 2
            val top = (dm.heightPixels * 0.14f).toInt()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                options.launchBounds = Rect(left, top, left + w, top + h)
            }
            allowBackgroundStart(options)
            options
        }.getOrNull()
    }

    private fun allowBackgroundStart(options: ActivityOptions) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                val method = ActivityOptions::class.java.getMethod(
                    "setPendingIntentBackgroundActivityStartMode",
                    Int::class.javaPrimitiveType
                )
                // MODE_BACKGROUND_ACTIVITY_START_ALLOWED = 1
                method.invoke(options, 1)
            }
        }
    }
}
