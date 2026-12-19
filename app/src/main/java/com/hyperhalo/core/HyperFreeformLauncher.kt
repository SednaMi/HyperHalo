package com.hyperhalo.core

import android.app.ActivityOptions
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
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

/**
 * Launches target apps via DeepLink / ACTION_SEND inside HyperOS 4 Freeform (小窗).
 */
object HyperFreeformLauncher {
    private const val TAG = "HyperFreeformLauncher"
    const val EXTRA_HYPER_HALO_FREEFORM = "com.hyperhalo.EXTRA_FREEFORM"
    const val EXTRA_WECHAT_SCAN_IMAGE_URI = "com.hyperhalo.EXTRA_WECHAT_SCAN_IMAGE_URI"
    private const val WINDOWING_MODE_FREEFORM = 5

    private val SAFE_DIRECT_SCHEMES = setOf(
        "http", "https", "androidamap", "amapuri", "baidumap", "ctrip", "fliggy",
        "taobao", "fleamarket", "openapp.jdmobile", "pinduoduo", "imeituan", "eleme",
        "snssdk1128", "bilibili", "iqiyi", "youku", "qqmusic", "dragonread",
        "xhsdiscover", "zhihu", "sinaweibo", "orpheus", "coolmarket", "dianping", "taptap", "alipays"
    )

    fun launchMatch(context: Context, match: RouteMatch, payload: PortalPayload): Boolean {
        if (match.rule.schemeTemplate == "action://save_gallery" || match.rule.id == "gallery") {
            return GallerySaver.saveToGallery(context, payload.imagePath)
        }
        if (match.rule.schemeTemplate == "action://copy_text" || match.rule.id == "copy") {
            val textToCopy = match.queryText.ifBlank { payload.text }.trim()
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

        if (shareCode != null) {
            // Write extraction code before launching target app so it is immediately available on resume.
            copyTextReliably(context, shareCode)
        } else if (
            (settings.autoCopyOnLaunch || match.rule.id in setOf("taobao", "jd", "gemini")) &&
            textToCopy.isNotBlank()
        ) {
            copyTextReliably(context, textToCopy)
        }

        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (freeform) {
            intent.putExtra(EXTRA_HYPER_HALO_FREEFORM, true)
        }

        val launched = startWithFreeform(context, intent, resolvedPackage, match.queryText, freeform)
        if (launched && shareCode != null) {
            SystemToastHelper.show(context, "已打开链接，自动复制提取码：$shareCode")
        }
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
    fun copyTextReliably(context: Context, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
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

    private fun startWithFreeform(
        context: Context,
        intent: Intent,
        targetPackage: String,
        fallbackQuery: String,
        freeform: Boolean
    ): Boolean {
        return runCatching {
            val options = if (freeform) createFreeformOptions(context, targetPackage) else null
            if (options != null) {
                context.startActivity(intent, options.toBundle())
            } else {
                context.startActivity(intent)
            }
            true
        }.onFailure { err ->
            Log.w(TAG, "Primary launch failed ($targetPackage): ${err.message}")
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
            if (!launchedMain && fallbackQuery.isNotBlank()) {
                // Fallback 2: generic web search
                runCatching {
                    val fallback = Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://www.bing.com/search?q=${IntentRouter.encodeQueryParam(fallbackQuery)}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(fallback)
                }
            }
        }.getOrDefault(false)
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
                val prepared = AnimatedMediaConverter.prepareForShare(
                    context = context,
                    sourceFile = file,
                    format = format,
                    targetPkg = targetPkg,
                    payloadType = payload.type
                )
                val authority = "${BuildConfig.APPLICATION_ID}.fileprovider"
                val uri = runCatching {
                    FileProvider.getUriForFile(context, authority, prepared.file)
                }.getOrElse { err ->
                    runCatching {
                        val dir = PortalBridgeProvider.captureDir(context)
                        val ext = prepared.file.extension.ifBlank { format.ext.ifBlank { "jpg" } }
                        val staged = File(dir, "share_${System.currentTimeMillis()}.$ext")
                        prepared.file.copyTo(staged, overwrite = true)
                        FileProvider.getUriForFile(context, authority, staged)
                    }.onFailure { fallbackErr ->
                        Log.w(TAG, "FileProvider URI failed for ${prepared.file.absolutePath}: ${err.message}; fallback failed: ${fallbackErr.message}")
                    }.getOrNull()
                }
                if (uri != null) {
                    if (targetPkg.isNotBlank() && targetPkg != context.packageName) {
                        runCatching {
                            context.grantUriPermission(targetPkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        if (targetPkg == "com.google.android.apps.bard") {
                            runCatching {
                                context.grantUriPermission(
                                    "com.google.android.googlequicksearchbox",
                                    uri,
                                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                                )
                            }
                        }
                    }
                    return Intent(Intent.ACTION_SEND).apply {
                        type = prepared.mimeType
                        putExtra(Intent.EXTRA_STREAM, uri)
                        clipData = ClipData.newUri(context.contentResolver, "HyperHalo", uri)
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
                        }
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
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
            val fallbackUri = "openapp.jdmobile://virtual?params=${
                IntentRouter.encodeQueryParam("{\"category\":\"jump\",\"des\":\"productList\",\"keyWord\":\"$query\",\"from\":\"search\"}")
            }"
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
        if (path.isEmpty()) return null
        val srcFile = File(path)
        if (!srcFile.exists() || srcFile.length() <= 0L) return null

        val authority = "${BuildConfig.APPLICATION_ID}.fileprovider"
        val uri = runCatching {
            FileProvider.getUriForFile(context, authority, srcFile)
        }.getOrElse {
            runCatching {
                val dir = PortalBridgeProvider.captureDir(context)
                val ext = srcFile.extension.ifBlank { "png" }
                val staged = File(dir, "qr_scan_${System.currentTimeMillis()}.$ext")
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
