package com.hyperhalo.core

import android.app.ActivityOptions
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File

/**
 * Launches target apps via DeepLink / ACTION_SEND inside HyperOS 4 Freeform (小窗).
 */
object HyperFreeformLauncher {
    private const val TAG = "HyperFreeformLauncher"
    const val EXTRA_HYPER_HALO_FREEFORM = "com.hyperhalo.EXTRA_FREEFORM"
    private const val WINDOWING_MODE_FREEFORM = 5

    private val SAFE_DIRECT_SCHEMES = setOf(
        "http", "https", "androidamap", "baidumap", "ctrip", "fliggy",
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
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("HyperHalo", textToCopy))
            SystemToastHelper.show(context, "已复制到剪贴板")
            return true
        }
        val settings = PortalPrefs.settings.value
        val freeform = settings.openInFreeform
        val textToCopy = match.queryText.ifBlank { payload.text }.trim()

        if ((settings.autoCopyOnLaunch || match.rule.id in setOf("taobao", "jd", "gemini")) && textToCopy.isNotBlank()) {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("HyperHalo", textToCopy))
        }

        val resolvedPackage = if (match.rule.id == "browser") {
            UrlExtractor.resolveDefaultBrowserPackage(context).orEmpty()
        } else {
            match.rule.packageName
        }

        val intent = buildIntent(context, match, payload, resolvedPackage) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (freeform) {
            intent.putExtra(EXTRA_HYPER_HALO_FREEFORM, true)
        }

        return startWithFreeform(context, intent, resolvedPackage, match.queryText, freeform)
    }

    fun launchDirectUri(
        context: Context,
        uriString: String,
        targetPackage: String? = null
    ): Boolean {
        val parsed = runCatching { Uri.parse(uriString.trim()) }.getOrNull() ?: return false
        val scheme = parsed.scheme?.lowercase().orEmpty()
        if (scheme !in SAFE_DIRECT_SCHEMES) return false

        val freeform = PortalPrefs.settings.value.openInFreeform
        val intent = Intent(Intent.ACTION_VIEW, parsed).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!targetPackage.isNullOrBlank() && scheme != "http" && scheme != "https") {
                setPackage(targetPackage)
            }
            if (freeform) {
                putExtra(EXTRA_HYPER_HALO_FREEFORM, true)
            }
        }
        return startWithFreeform(context, intent, targetPackage.orEmpty(), uriString, freeform)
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
                val uri = runCatching {
                    FileProvider.getUriForFile(context, "com.hyperhalo.fileprovider", prepared.file)
                }.getOrNull()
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

        if (match.rule.schemeTemplate == "action://process_text") {
            val ptIntent = Intent(Intent.ACTION_PROCESS_TEXT).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_PROCESS_TEXT, match.queryText)
                putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
                if (match.rule.packageName.isNotBlank()) {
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

        val targetUri = IntentRouter.buildTargetUri(match.rule, match.queryText)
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
