package com.hyperhalo.core

import android.app.ActivityOptions
import android.app.AppOpsManager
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
    private const val SHARED_MEDIA_MIN_AGE_SEC = 5L
    private const val SHARED_MEDIA_SWEEP_INTERVAL_MS = 3_000L
    const val DEFAULT_TEMP_MEDIA_TTL_MS = 4_500L
    const val ACCEPTED_DROP_TEMP_MEDIA_TTL_MS = 2_000L
    const val CANCELED_DROP_TEMP_MEDIA_TTL_MS = 0L
    const val CLIPBOARD_TEMP_MEDIA_TTL_MS = 20_000L
    private const val MEDIA_STORE_CACHE_MAX = 24
    private val mediaStoreUriCache = object : LinkedHashMap<String, Uri>(MEDIA_STORE_CACHE_MAX, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Uri>?): Boolean =
            size > MEDIA_STORE_CACHE_MAX
    }
    private val tempMediaDeadlines = ConcurrentHashMap<String, Long>()
    private val tempMediaRunnables = ConcurrentHashMap<String, Runnable>()
    private val deletingMediaUris = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val recentDeletedMediaUris = ConcurrentHashMap<String, Long>()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val sharedPruneExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HyperHalo-SharedPrune").apply { isDaemon = true }
    }

    private val SAFE_DIRECT_SCHEMES = setOf(
        "http", "https", "tel", "androidamap", "amapuri", "baidumap", "ctrip", "fliggy",
        "taobao", "fleamarket", "openapp.jdmobile", "pinduoduo", "imeituan", "eleme",
        "snssdk1128", "bilibili", "iqiyi", "youku", "qqmusic", "dragonread",
        "xhsdiscover", "zhihu", "sinaweibo", "orpheus", "coolmarket", "dianping", "taptap", "alipays"
    )

    fun launchMatch(context: Context, match: RouteMatch, payload: PortalPayload): Boolean {
        if (match.rule.schemeTemplate == "action://save_gallery" || match.rule.id == "gallery") {
            return GallerySaver.saveToGallery(context, payload.imagePath)
        }
        if (match.rule.schemeTemplate == "action://copy_text" || match.rule.id == "copy") {
            val isImage = payload.type in setOf(
                PayloadType.IMAGE,
                PayloadType.SCREENSHOT,
                PayloadType.GIF,
                PayloadType.LIVE_PHOTO
            ) && !payload.imagePath.isNullOrBlank()
            val textToCopy = match.queryText.ifBlank { payload.text }.trim()
            if (isImage && match.queryText.isBlank()) {
                val ok = copyImageReliably(context, payload.imagePath!!, payload.type)
                if (ok) {
                    SystemToastHelper.show(context, "图片已复制到剪贴板")
                }
                return ok
            }
            if (textToCopy.isBlank()) return false
            copyTextReliably(context, textToCopy)
            SystemToastHelper.show(context, "已复制到剪贴板")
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

        if (match.rule.id == "baidunetdisk" && payload.type == PayloadType.TEXT) {
            val cleanRules = PortalPrefs.getUrlCleanRules()
            val cleanUrl = UrlExtractor.extractFirstUrl(match.queryText, cleanRules)
                ?: UrlExtractor.extractFirstUrl(payload.text, cleanRules)
            if (cleanUrl != null && cleanUrl.contains("pan.baidu.com", ignoreCase = true)) {
                val shareCode = UrlExtractor.extractShareCode(match.queryText)
                    ?: UrlExtractor.extractShareCode(payload.text)
                val fullUrl = UrlExtractor.appendBaiduPanPwdIfNeeded(cleanUrl, shareCode)
                copyTextReliably(context, fullUrl)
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
                    return launched
                }
            }
        }

        val intent = buildIntent(context, match, payload, resolvedPackage) ?: return false
        val shareCode = maybeApplyShareCodeToLinkIntent(intent, match, payload)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (freeform) {
            intent.putExtra(EXTRA_HYPER_HALO_FREEFORM, true)
        }

        val textToWrite = when {
            shareCode != null -> shareCode
            (settings.autoCopyOnLaunch || match.rule.id in setOf("taobao", "jd", "gemini")) &&
                textToCopy.isNotBlank() -> textToCopy
            else -> null
        }

        if (textToWrite != null) {
            copyTextReliably(context, textToWrite) {
                val launched = startWithFreeform(context, intent, resolvedPackage, match.queryText, freeform)
                if (launched && shareCode != null) {
                    SystemToastHelper.show(context, "已打开链接，自动复制提取码：$shareCode")
                }
            }
            return true
        }

        return startWithFreeform(context, intent, resolvedPackage, match.queryText, freeform)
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
        val format = GallerySaver.detectImageFormat(
            GallerySaver.readFileHeader(file),
            file.extension
        )
        val uriPair = prepareShareableUri(
            context = appCtx,
            file = file,
            format = format,
            targetPkg = "",
            payloadType = payloadType,
            tempMediaTtlMs = CLIPBOARD_TEMP_MEDIA_TTL_MS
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

        if (Settings.canDrawOverlays(appCtx)) {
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
        return true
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
        val prepared = AnimatedMediaConverter.prepareForShare(
            context = context,
            sourceFile = file,
            format = format,
            targetPkg = targetPkg,
            payloadType = payloadType
        )
        var effectiveFile = prepared.file
        var effectiveMime = prepared.mimeType
        val extLower = effectiveFile.extension.lowercase()
        val isStaticCompatExt = extLower in setOf("jpg", "jpeg", "png")

        if (forceJpegForCompatibility && !isStaticCompatExt) {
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

        // Prefer MediaStore URI (content://media/...) so receivers like WhatsApp, WeChat, QQ
        // get a stock Gallery-style URI supporting OpenableColumns (DISPLAY_NAME, SIZE).
        // Every temporary MediaStore entry is auto-deleted after tempMediaTtlMs (with system_server
        // wake-up so MIUI SmartPower freezing never leaves stale images in the Gallery).
        var uri = publishToMediaStoreForShare(context, effectiveFile, effectiveMime, safeExt, tempMediaTtlMs)
        if (uri == null) {
            // CRITICAL: Never expose a FileProvider URI backed directly by cacheDir/transfer_stash/
            // because TransferStationStore.removeByIds deletes stash_* files immediately after send/drop.
            if (effectiveFile.absolutePath.contains(TransferStationStore.STASH_DIR_NAME)) {
                val staged = stageFileIntoPortalImages(context, effectiveFile, safeExt)
                if (staged != null) {
                    effectiveFile = staged
                }
            }

            val authority = "${BuildConfig.APPLICATION_ID}.fileprovider"
            uri = runCatching {
                FileProvider.getUriForFile(context, authority, effectiveFile)
            }.getOrElse { err ->
                runCatching {
                    val staged = stageFileIntoPortalImages(context, effectiveFile, safeExt)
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
        return uri to effectiveMime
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
        ttlMs: Long
    ): Uri? {
        val appCtx = context.applicationContext ?: context
        val resolver = appCtx.contentResolver
        val cacheKey = computeFileFingerprint(file, mimeType)
        val cached = synchronized(mediaStoreUriCache) { mediaStoreUriCache[cacheKey] }
        if (cached != null) {
            val readable = runCatching {
                resolver.openAssetFileDescriptor(cached, "r")?.use { true } == true
            }.getOrDefault(false)
            if (readable) {
                scheduleTempMediaCleanup(appCtx, cached, ttlMs, allowShorten = false)
                return cached
            }
            synchronized(mediaStoreUriCache) { mediaStoreUriCache.remove(cacheKey, cached) }
        }
        val safeExt = ext.lowercase().ifBlank { "jpg" }
        val relPath = "${Environment.DIRECTORY_PICTURES}/$SHARED_MEDIA_SUBDIR"
        val displayName = "HyperHalo_share_${System.currentTimeMillis()}_${shareStageSeq.incrementAndGet()}.$safeExt"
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
            synchronized(mediaStoreUriCache) { mediaStoreUriCache[cacheKey] = uri }
            scheduleTempMediaCleanup(appCtx, uri, ttlMs, allowShorten = false)
            uri
        } catch (t: Throwable) {
            Log.w(TAG, "MediaStore write failed: ${t.message}")
            DiagnosticLogger.w(TAG, "MediaStore write failed: ${t.message}")
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    private fun scheduleTempMediaCleanup(
        context: Context,
        uri: Uri,
        ttlMs: Long,
        allowShorten: Boolean
    ) {
        val uriStr = uri.toString()
        if (!isTempMediaStoreUri(uriStr)) return
        val appCtx = context.applicationContext ?: context
        val safeDelayMs = ttlMs.coerceIn(200L, 180_000L)
        val newDeadline = System.currentTimeMillis() + safeDelayMs
        val effectiveDeadline = tempMediaDeadlines.compute(uriStr) { _, existing ->
            when {
                existing == null -> newDeadline
                allowShorten -> newDeadline
                else -> max(existing, newDeadline)
            }
        } ?: newDeadline
        val effectiveDelayMs = (effectiveDeadline - System.currentTimeMillis()).coerceIn(200L, 180_000L)

        tempMediaRunnables.remove(uriStr)?.let { mainHandler.removeCallbacks(it) }
        val cleanupRun = Runnable {
            tempMediaRunnables.remove(uriStr)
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

    fun rescheduleTempMediaCleanup(context: Context, uris: List<Uri>, delayMs: Long) {
        if (uris.isEmpty()) return
        val appCtx = context.applicationContext ?: context
        if (delayMs <= 0L) {
            for (uri in uris) {
                val uriStr = uri.toString()
                if (!isTempMediaStoreUri(uriStr)) continue
                tempMediaRunnables.remove(uriStr)?.let { mainHandler.removeCallbacks(it) }
                runCatching {
                    val intent = Intent(SystemServerHook.ACTION_SCHEDULE_TEMP_MEDIA_CLEANUP).apply {
                        setPackage(appCtx.packageName)
                        putExtra("uri", uriStr)
                        putExtra("cancel", true)
                    }
                    appCtx.sendBroadcast(intent)
                }
                cleanupTempMediaUri(appCtx, uriStr, force = true)
            }
            return
        }
        for (uri in uris) {
            scheduleTempMediaCleanup(appCtx, uri, delayMs, allowShorten = true)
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
                val deadline = tempMediaDeadlines[key]
                val isDue = force || deadline == null || System.currentTimeMillis() >= deadline - 500L
                if (isDue) {
                    if (recentDeletedMediaUris.containsKey(key) || !deletingMediaUris.add(key)) {
                        tempMediaDeadlines.remove(key)
                        tempMediaRunnables.remove(key)?.let { mainHandler.removeCallbacks(it) }
                        synchronized(mediaStoreUriCache) {
                            mediaStoreUriCache.entries.removeAll { it.value.toString() == key }
                        }
                    } else {
                        try {
                            val uri = Uri.parse(key)
                            runCatching {
                                val deleted = resolver.delete(uri, null, null)
                                recentDeletedMediaUris[key] = System.currentTimeMillis()
                                if (deleted > 0) {
                                    DiagnosticLogger.i(TAG, "temp MediaStore image deleted uri=$key")
                                }
                            }.onFailure { err ->
                                if (err is SecurityException) {
                                    recentDeletedMediaUris[key] = System.currentTimeMillis()
                                } else {
                                    DiagnosticLogger.w(TAG, "temp MediaStore delete failed uri=$key err=${err.message}")
                                }
                            }
                            if (recentDeletedMediaUris.size > 64) {
                                val cutoff = System.currentTimeMillis() - 60_000L
                                recentDeletedMediaUris.entries.removeAll { it.value < cutoff }
                            }
                        } finally {
                            deletingMediaUris.remove(key)
                        }
                        tempMediaDeadlines.remove(key)
                        tempMediaRunnables.remove(key)?.let { mainHandler.removeCallbacks(it) }
                        synchronized(mediaStoreUriCache) {
                            mediaStoreUriCache.entries.removeAll { it.value.toString() == key }
                        }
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
                    val activeDeadline = tempMediaDeadlines[uriStr]
                    if (activeDeadline != null && nowMs < activeDeadline - 500L) {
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
                val removed = runCatching { resolver.delete(delUri, null, null) }.getOrDefault(0)
                if (removed > 0) deletedCount++
                tempMediaDeadlines.remove(delStr)
                tempMediaRunnables.remove(delStr)?.let { mainHandler.removeCallbacks(it) }
                synchronized(mediaStoreUriCache) {
                    mediaStoreUriCache.entries.removeAll { it.value.toString() == delStr }
                }
            }
            if (deletedCount > 0) {
                DiagnosticLogger.i(TAG, "swept $deletedCount stale temp MediaStore images")
            }
        }
    }

    internal fun prestageStashFile(
        context: Context,
        src: File,
        fallbackExt: String
    ): File? = stageFileIntoPortalImages(context, src, fallbackExt)

    private fun stageFileIntoPortalImages(
        context: Context,
        src: File,
        fallbackExt: String
    ): File? = runCatching {
        val dir = PortalBridgeProvider.captureDir(context)
        PortalBridgeProvider.pruneOldCaptures(dir, 28)
        val ext = src.extension.ifBlank { fallbackExt.ifBlank { "jpg" } }
        val staged = File(dir, "share_${System.currentTimeMillis()}_${shareStageSeq.incrementAndGet()}.$ext")
        src.copyTo(staged, overwrite = true)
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
        val bmp: Bitmap? = runCatching {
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
        }.getOrNull() ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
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
        }
        if (bmp == null) return@runCatching null
        try {
            val dir = PortalBridgeProvider.captureDir(context)
            PortalBridgeProvider.pruneOldCaptures(dir, 28)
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

    fun launchStashItems(
        context: Context,
        match: RouteMatch,
        items: List<StashItem>
    ): Boolean {
        if (items.isEmpty()) return false
        val textItems = items.filter { it.kind == StashItemKind.TEXT && it.text.isNotBlank() }
        val imageItems = items.filter { it.kind == StashItemKind.IMAGE && !it.imagePath.isNullOrBlank() }
        val mergedText = TransferStationStore.mergeTexts(textItems)

        if (match.rule.schemeTemplate == "action://save_gallery" || match.rule.id == "gallery") {
            var saved = 0
            for (img in imageItems) {
                if (GallerySaver.saveToGallery(context, img.imagePath)) {
                    saved++
                }
            }
            return saved > 0
        }

        if (match.rule.schemeTemplate == "action://copy_text" || match.rule.id == "copy") {
            return when {
                mergedText.isNotBlank() && imageItems.isEmpty() -> {
                    copyTextReliably(context, mergedText)
                    val msg = if (textItems.size > 1) "已合并复制 ${textItems.size} 条文字" else "已复制到剪贴板"
                    SystemToastHelper.show(context, msg)
                    true
                }
                imageItems.isNotEmpty() && mergedText.isBlank() -> {
                    SystemToastHelper.show(context, "图片不支持复制，请拖入目标应用或相册")
                    false
                }
                else -> {
                    copyTextReliably(context, mergedText)
                    SystemToastHelper.show(context, "已合并复制文字内容")
                    true
                }
            }
        }

        if (imageItems.isEmpty()) {
            val payload = PortalPayload(
                type = PayloadType.TEXT,
                text = mergedText,
                sourcePackage = textItems.firstOrNull()?.sourcePackage.orEmpty()
            )
            return launchMatch(context, match.copy(queryText = mergedText), payload)
        }

        if (imageItems.size == 1 && mergedText.isBlank()) {
            val img = imageItems.first()
            val payload = PortalPayload(
                type = img.payloadType,
                text = "",
                imagePath = img.imagePath,
                sourcePackage = img.sourcePackage
            )
            return launchMatch(context, match.copy(queryText = ""), payload)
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
            copyImageReliably(context, firstImg.imagePath!!, firstImg.payloadType)
            val textPayload = PortalPayload(
                type = PayloadType.TEXT,
                text = mergedText,
                sourcePackage = textItems.firstOrNull()?.sourcePackage.orEmpty()
            )
            val launchedText = launchMatch(context, match.copy(queryText = mergedText), textPayload)
            if (launchedText) {
                SystemToastHelper.show(context, "已传入文字，图片已复制到剪贴板")
            }
            return launchedText
        }

        val shareIntent = buildMultiImageShareIntent(
            context = context,
            imageItems = imageItems,
            targetPkg = resolvedPkg,
            extraText = mergedText
        )
        if (shareIntent == null) {
            Log.w(TAG, "buildMultiImageShareIntent returned null for pkg=$resolvedPkg (images=${imageItems.size}, textLen=${mergedText.length})")
            if (mergedText.isNotBlank()) {
                val textPayload = PortalPayload(
                    type = PayloadType.TEXT,
                    text = mergedText,
                    sourcePackage = textItems.firstOrNull()?.sourcePackage.orEmpty()
                )
                return launchMatch(context, match.copy(queryText = mergedText), textPayload)
            }
            if (resolvedPkg.isNotBlank()) {
                val launchIntent = context.packageManager.getLaunchIntentForPackage(resolvedPkg)
                    ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (launchIntent != null) {
                    if (freeform) launchIntent.putExtra(EXTRA_HYPER_HALO_FREEFORM, true)
                    return startWithFreeform(context, launchIntent, resolvedPkg, "", freeform)
                }
            }
            return false
        }

        val canResolveShare = resolvedPkg.isBlank() ||
            resolvedPkg == context.packageName ||
            context.packageManager.resolveActivity(shareIntent, 0) != null
        if (!canResolveShare && mergedText.isNotBlank()) {
            val firstImg = imageItems.first()
            copyImageReliably(context, firstImg.imagePath!!, firstImg.payloadType)
            val textPayload = PortalPayload(
                type = PayloadType.TEXT,
                text = mergedText,
                sourcePackage = textItems.firstOrNull()?.sourcePackage.orEmpty()
            )
            val launchedText = launchMatch(context, match.copy(queryText = mergedText), textPayload)
            if (launchedText) {
                SystemToastHelper.show(context, "该应用不支持直接发图，已传入文字并复制图片")
            }
            return launchedText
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
                    SystemToastHelper.show(context, "已发图并同步复制文字")
                }
            }
            return true
        }
        return startWithFreeform(context, shareIntent, resolvedPkg, mergedText, freeform)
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
        val mergedText = TransferStationStore.mergeTexts(textItems)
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
                if (mergedText.isNotBlank()) {
                    copyTextReliably(context, mergedText)
                }
                val shareIntent = if (validTargetPkg.isNotEmpty()) {
                    buildMultiImageShareIntent(
                        context = context,
                        imageItems = imageItems,
                        targetPkg = validTargetPkg,
                        extraText = mergedText
                    )?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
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
                        val msg = if (mergedText.isNotBlank()) "已发送图片，文字已复制到剪贴板" else "已发送图片到当前应用"
                        SystemToastHelper.show(context, msg)
                        return true
                    }
                }
                val firstImg = imageItems.first()
                val copied = copyImageReliably(context, firstImg.imagePath!!, firstImg.payloadType)
                if (copied) {
                    val msg = if (mergedText.isNotBlank()) "文字与图片已准备到剪贴板" else "已复制图片到剪贴板"
                    SystemToastHelper.show(context, msg)
                }
                copied || mergedText.isNotBlank()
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
            )?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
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
        extraText: String
    ): Intent? {
        val needsStaticJpegMulti = imageItems.size > 1 &&
            targetPkg in setOf("com.tencent.mm", "com.tencent.mobileqq", "com.tencent.tim")
        val uris = ArrayList<Uri>(imageItems.size)
        val mimeTypes = mutableSetOf<String>()
        for (item in imageItems) {
            val file = item.imagePath?.let { File(it) }?.takeIf { it.exists() && it.length() > 0L } ?: continue
            val format = GallerySaver.detectImageFormat(GallerySaver.readFileHeader(file), file.extension)
            val pair = prepareShareableUri(
                context = context,
                file = file,
                format = format,
                targetPkg = targetPkg,
                payloadType = item.payloadType,
                forceJpegForCompatibility = needsStaticJpegMulti
            ) ?: continue
            uris += pair.first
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
        val clip = buildUriClipData("HyperHaloStash", uris, mimeTypes.toList())
        val isQqFamily = targetPkg in setOf("com.tencent.mobileqq", "com.tencent.tim")
        fun buildSingleSendIntent(): Intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uris.first())
            clipData = clip
            if (extraText.isNotBlank() && !isQqFamily) putExtra(Intent.EXTRA_TEXT, extraText)
            if (targetPkg == "com.tencent.mm") {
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
            buildSingleSendIntent()
        } else {
            val multiIntent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                if (targetPkg == "com.tencent.mm") {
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
                // Gracefully downgrade to single-image + text share if target app lacks ACTION_SEND_MULTIPLE.
                buildSingleSendIntent()
            } else {
                multiIntent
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
        freeform: Boolean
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
            // Fallback 1: launch target app main activity directly (text is already in clipboard)
            val launchedMain = if (targetPackage.isNotBlank()) {
                runCatching {
                    val launchIntent = context.packageManager.getLaunchIntentForPackage(targetPackage)
                        ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (launchIntent != null) {
                        if (freeform) launchIntent.putExtra(EXTRA_HYPER_HALO_FREEFORM, true)
                        val options = if (freeform) createFreeformOptions(context, targetPackage) else null
                        if (options != null) {
                            context.startActivity(launchIntent, options.toBundle())
                        } else {
                            context.startActivity(launchIntent)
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
                val format = GallerySaver.detectImageFormat(
                    GallerySaver.readFileHeader(file),
                    file.extension
                )
                val pair = prepareShareableUri(
                    context = context,
                    file = file,
                    format = format,
                    targetPkg = targetPkg,
                    payloadType = payload.type
                )
                if (pair != null) {
                    val (uri, mimeType) = pair
                    return Intent(Intent.ACTION_SEND).apply {
                        type = mimeType
                        putExtra(Intent.EXTRA_STREAM, uri)
                        clipData = buildUriClipData("HyperHalo", listOf(uri), listOf(mimeType))
                        if (match.queryText.isNotBlank()) {
                            putExtra(Intent.EXTRA_TEXT, match.queryText)
                        }
                        if (targetPkg == "com.tencent.mm") {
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

        if (match.rule.id == "gemini") {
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

        if (match.rule.schemeTemplate == "action://share") {
            return Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, match.queryText)
                clipData = ClipData.newPlainText("HyperHalo", match.queryText)
                if (match.rule.packageName.isNotBlank()) {
                    setPackage(match.rule.packageName)
                    applyDirectShareComponent(context, this, match.rule.packageName)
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
                PortalBridgeProvider.pruneOldCaptures(dir, 28)
                val ext = srcFile.extension.ifBlank { "png" }
                val staged = File(dir, "qr_scan_${System.currentTimeMillis()}_${shareStageSeq.incrementAndGet()}.$ext")
                srcFile.copyTo(staged, overwrite = true)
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
