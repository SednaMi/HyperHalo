package com.hyperhalo.xposed

import android.app.Service
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.PointF
import android.graphics.Rect
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import com.hyperhalo.BuildConfig
import com.hyperhalo.core.PayloadType
import com.hyperhalo.core.PortalBridgeProvider
import com.hyperhalo.core.PortalContentFilter
import com.hyperhalo.core.PortalSide
import com.hyperhalo.overlay.PortalOverlayService
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.concurrent.Executors

/**
 * Hooks HyperOS Content Extension (com.miui.contentextension.services.TextContentExtensionService):
 * - Respects user blacklist (e.g. MT Manager) so file managers never trigger accidental grabs.
 * - Filters Douyin / video player edge speed-up zones and accessibility noise ("暂停视频，按钮").
 * - Deduplicates rapid double-triggers within 750ms.
 * - Routes directly to HyperHalo with exact touch coordinates and configured dock side.
 */
object MiuiContentExtensionHook {

    private const val TAG = "HyperHalo.ContentExt"
    private const val SERVICE_CLASS = "com.miui.contentextension.services.TextContentExtensionService"
    private const val DEBOUNCE_WINDOW_MS = 750L

    @Volatile
    private var lastTriggerTimeMs: Long = 0L
    private val staleCloudBlacklistCleaned = java.util.concurrent.atomic.AtomicBoolean(false)

    private val taplusDispatchExecutor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "HyperHalo-TaplusDispatch").apply { isDaemon = true }
    }

    internal fun shouldDispatchTaplusImageAsync(
        takeover: Boolean,
        hasValidBitmap: Boolean,
        sourcePkg: String
    ): Boolean = takeover && (hasValidBitmap || PortalBridgeProvider.isOnDemandAnimatedPackage(sourcePkg))

    private fun isMainThread(): Boolean =
        runCatching { Looper.myLooper() == Looper.getMainLooper() }.getOrDefault(false)

    fun install(
        xposed: XposedInterface,
        pkgName: String,
        classLoader: ClassLoader,
        prefs: SharedPreferences?
    ) {
        val svcClass = runCatching {
            XposedReflect.findClass(SERVICE_CLASS, classLoader)
        }.onFailure { err ->
            XposedReflect.logWarn(xposed, TAG, "service class not found: ${err.message}")
        }.getOrNull() ?: return

        val textHooked = runCatching {
            XposedReflect.hookAllMethods(xposed, svcClass, "startPickTextTask") { chain ->
                try {
                    val svc = chain.thisObject as? Service ?: return@hookAllMethods chain.proceed()
                    val sourcePkg = readSourcePackage(svcClass, svc, pkgName)
                    if (shouldBypassCloudBlacklist(prefs)) {
                        clearStaleCloudTaplusBlacklist(svc, prefs)
                    }
                    if (isSourceBlacklisted(sourcePkg, prefs)) return@hookAllMethods chain.proceed()

                    val text = (readField(svcClass, svc, "sContent", "mContent") as? String)
                        ?.trim().orEmpty()
                    if (text.isBlank()) return@hookAllMethods chain.proceed()

                    val (touchX, touchY) = readTouchCoordinates(svcClass, svc)
                    val screenW = svc.resources.displayMetrics.widthPixels
                    val screenH = svc.resources.displayMetrics.heightPixels
                    val contentRect = readContentRect(svcClass, svc)

                    if (PortalContentFilter.isNoisePlayerText(text) ||
                        PortalContentFilter.shouldBlockTaplusEdgeSpeedZone(
                            sourcePkg = sourcePkg,
                            touchX = touchX,
                            screenWidth = screenW,
                            contentWidth = contentRect?.width() ?: 0,
                            contentHeight = contentRect?.height() ?: 0,
                            screenHeight = screenH
                        )
                    ) {
                        if (shouldTakeoverPopup(prefs)) {
                            suppressLegacyTaplus(svc, svcClass)
                            return@hookAllMethods defaultInterceptResult(chain.executable as? Method)
                        }
                        return@hookAllMethods chain.proceed()
                    }

                    if (isDuplicateTrigger()) {
                        if (shouldTakeoverPopup(prefs)) {
                            suppressLegacyTaplus(svc, svcClass)
                            return@hookAllMethods defaultInterceptResult(chain.executable as? Method)
                        }
                        return@hookAllMethods chain.proceed()
                    }

                    val side = resolvePreferredSide(svc, touchX, prefs)
                    val anchorRatio = if (contentRect != null && contentRect.height() > 0 && touchY >= 0f) {
                        ((touchY - contentRect.top) / contentRect.height().toFloat()).coerceIn(0f, 1f)
                    } else {
                        -1f
                    }

                    ContentCaptureHook.sendToPortal(
                        context = svc,
                        type = PayloadType.TEXT,
                        text = text,
                        imagePath = null,
                        sourcePkg = sourcePkg,
                        side = side,
                        touchX = touchX,
                        touchY = touchY,
                        contentRect = contentRect,
                        requireCharge = true,
                        anchorParagraphRatio = anchorRatio
                    )
                    if (BuildConfig.DEBUG) {
                        XposedReflect.logInfo(
                            xposed,
                            TAG,
                            "routed Taplus text (len=${text.length}) from $sourcePkg @($touchX,$touchY) -> $side"
                        )
                    }

                    if (shouldTakeoverPopup(prefs)) {
                        suppressLegacyTaplus(svc, svcClass)
                        return@hookAllMethods defaultInterceptResult(chain.executable as? Method)
                    }
                } catch (t: Throwable) {
                    XposedReflect.logWarn(xposed, TAG, "startPickTextTask error: ${t.message}")
                }
                chain.proceed()
            }
            true
        }.onFailure { err ->
            XposedReflect.logWarn(xposed, TAG, "hook startPickTextTask failed: ${err.message}")
        }.getOrDefault(false)

        runCatching {
            XposedReflect.hookAllMethods(xposed, svcClass, "onPickImage") { chain ->
                runCatching {
                    val svc = chain.thisObject as? Service ?: return@runCatching
                    clearBitmapFields(svcClass, svc, recycle = false)
                }
                chain.proceed()
            }
        }

        val imageHooked = runCatching {
            XposedReflect.hookAllMethods(xposed, svcClass, "startPickImageTask") { chain ->
                try {
                    val svc = chain.thisObject as? Service ?: return@hookAllMethods chain.proceed()
                    val sourcePkg = readSourcePackage(svcClass, svc, pkgName)
                    if (shouldBypassCloudBlacklist(prefs)) {
                        clearStaleCloudTaplusBlacklist(svc, prefs)
                    }
                    if (isSourceBlacklisted(sourcePkg, prefs)) return@hookAllMethods chain.proceed()

                    val (touchX, touchY) = readTouchCoordinates(svcClass, svc)
                    val screenW = svc.resources.displayMetrics.widthPixels
                    val screenH = svc.resources.displayMetrics.heightPixels
                    val contentRect = readContentRect(svcClass, svc)
                    val bmp = readCapturedBitmap(svcClass, svc)
                    val validBmp = bmp?.takeIf { !it.isRecycled }
                    if (PortalContentFilter.shouldBlockTaplusEdgeSpeedZone(
                            sourcePkg = sourcePkg,
                            touchX = touchX,
                            screenWidth = screenW,
                            contentWidth = contentRect?.width() ?: 0,
                            contentHeight = contentRect?.height() ?: 0,
                            screenHeight = screenH,
                            bitmapWidth = validBmp?.width ?: 0,
                            bitmapHeight = validBmp?.height ?: 0
                        )
                    ) {
                        if (shouldTakeoverPopup(prefs)) {
                            suppressLegacyTaplus(svc, svcClass)
                            return@hookAllMethods defaultInterceptResult(chain.executable as? Method)
                        }
                        return@hookAllMethods chain.proceed()
                    }

                    if (isWithinDebounceWindow()) {
                        if (shouldTakeoverPopup(prefs)) {
                            suppressLegacyTaplus(svc, svcClass)
                            return@hookAllMethods defaultInterceptResult(chain.executable as? Method)
                        }
                        return@hookAllMethods chain.proceed()
                    }

                    val takeover = shouldTakeoverPopup(prefs)
                    val side = resolvePreferredSide(svc, touchX, prefs)

                    if (shouldDispatchTaplusImageAsync(takeover, validBmp != null, sourcePkg)) {
                        // Detach from MIUI ContentExtension's UI/service thread immediately so
                        // consume_recent_media never blocks Taplus with a 1s+ Binder wait.
                        // Copy validBmp before suppressing so MIUI's recycleBitmaps()/clearResult()
                        // can cleanly reclaim its own bitmaps without racing our background worker.
                        markTriggered()
                        val ownedCopy = validBmp?.let { src ->
                            runCatching {
                                val cfg = src.config ?: Bitmap.Config.ARGB_8888
                                val targetCfg = if (cfg == Bitmap.Config.HARDWARE) Bitmap.Config.ARGB_8888 else cfg
                                src.copy(targetCfg, false)
                            }.getOrNull()
                        }
                        val asyncBmp = ownedCopy ?: validBmp
                        val borrowedFromService = validBmp != null && ownedCopy == null
                        suppressLegacyTaplus(
                            svc = svc,
                            svcClass = svcClass,
                            recycleBitmaps = !borrowedFromService,
                            keepBitmap = if (borrowedFromService) validBmp else null
                        )
                        val appCtx = svc.applicationContext ?: svc
                        runCatching {
                            taplusDispatchExecutor.execute {
                                var sentInstantHalo = false
                                try {
                                    // 0ms halo start: immediately write the captured bitmap & launch the charging halo
                                    // when a bitmap is available, then resolve Live Photo / GIF in parallel and upgrade in place.
                                    val bmpPath = asyncBmp?.takeIf { !it.isRecycled }?.let { bmp ->
                                        ContentCaptureHook.writeRawBitmapViaBridge(appCtx, bmp)
                                    }
                                    // Recycle asyncBmp promptly once written to bridge so memory is reclaimed immediately.
                                    asyncBmp?.let {
                                        if (!it.isRecycled) {
                                            runCatching { it.recycle() }
                                        }
                                    }
                                    if (bmpPath != null) {
                                        ContentCaptureHook.sendToPortal(
                                            context = appCtx,
                                            type = PayloadType.IMAGE,
                                            text = "",
                                            imagePath = bmpPath,
                                            sourcePkg = sourcePkg,
                                            side = side,
                                            touchX = touchX,
                                            touchY = touchY,
                                            contentRect = contentRect,
                                            requireCharge = true
                                        )
                                        sentInstantHalo = true
                                    }

                                    val consumeStartMs = SystemClock.uptimeMillis()
                                    val recentMedia = consumeRecentAnimatedMedia(
                                        xposed = xposed,
                                        context = appCtx,
                                        sourcePkg = sourcePkg,
                                        touchX = touchX,
                                        touchY = touchY,
                                        callerOnMainThread = false
                                    )
                                    val consumeWaitMs = SystemClock.uptimeMillis() - consumeStartMs

                                    if (sentInstantHalo) {
                                        if (recentMedia != null &&
                                            (recentMedia.first == PayloadType.LIVE_PHOTO ||
                                                recentMedia.first == PayloadType.GIF ||
                                                recentMedia.first == PayloadType.IMAGE)
                                        ) {
                                            ContentCaptureHook.sendToPortal(
                                                context = appCtx,
                                                type = recentMedia.first,
                                                text = "",
                                                imagePath = recentMedia.second,
                                                sourcePkg = sourcePkg,
                                                side = side,
                                                touchX = touchX,
                                                touchY = touchY,
                                                contentRect = contentRect,
                                                requireCharge = true,
                                                anchorCharOffset = PortalOverlayService.ANCHOR_OFFSET_UPGRADE_ONLY
                                            )
                                        }
                                        if (BuildConfig.DEBUG) {
                                            XposedReflect.logInfo(
                                                xposed,
                                                TAG,
                                                "routed Taplus instant IMAGE + upgrade=${recentMedia?.first?.name ?: "none"} (wait=${consumeWaitMs}ms) from $sourcePkg -> $side"
                                            )
                                        }
                                    } else if (recentMedia != null) {
                                        val (payloadType, imagePath) = recentMedia
                                        ContentCaptureHook.sendToPortal(
                                            context = appCtx,
                                            type = payloadType,
                                            text = "",
                                            imagePath = imagePath,
                                            sourcePkg = sourcePkg,
                                            side = side,
                                            touchX = touchX,
                                            touchY = touchY,
                                            contentRect = contentRect,
                                            requireCharge = true
                                        )
                                        if (BuildConfig.DEBUG) {
                                            XposedReflect.logInfo(
                                                xposed,
                                                TAG,
                                                "routed Taplus ${payloadType.name} async (recentHit=true, wait=${consumeWaitMs}ms) from $sourcePkg -> $side"
                                            )
                                        }
                                    }
                                } catch (err: Throwable) {
                                    XposedReflect.logWarn(xposed, TAG, "async startPickImageTask error: ${err.message}")
                                } finally {
                                    asyncBmp?.let {
                                        if (!it.isRecycled) {
                                            runCatching { it.recycle() }
                                        }
                                    }
                                }
                            }
                        }.onFailure { err ->
                            asyncBmp?.let {
                                if (!it.isRecycled) {
                                    runCatching { it.recycle() }
                                }
                            }
                            XposedReflect.logWarn(xposed, TAG, "taplusDispatchExecutor rejected: ${err.message}")
                        }
                        return@hookAllMethods defaultInterceptResult(chain.executable as? Method)
                    }

                    val consumeStartMs = SystemClock.uptimeMillis()
                    val recentMedia = consumeRecentAnimatedMedia(
                        xposed = xposed,
                        context = svc,
                        sourcePkg = sourcePkg,
                        touchX = touchX,
                        touchY = touchY,
                        callerOnMainThread = isMainThread()
                    )
                    val consumeWaitMs = SystemClock.uptimeMillis() - consumeStartMs
                    if (recentMedia == null && validBmp == null) {
                        return@hookAllMethods chain.proceed()
                    }
                    val (payloadType, imagePath) = if (recentMedia != null) {
                        recentMedia
                    } else {
                        val bmpPath = ContentCaptureHook.writeRawBitmapViaBridge(svc, validBmp!!)
                            ?: return@hookAllMethods chain.proceed()
                        PayloadType.IMAGE to bmpPath
                    }
                    markTriggered()

                    ContentCaptureHook.sendToPortal(
                        context = svc,
                        type = payloadType,
                        text = "",
                        imagePath = imagePath,
                        sourcePkg = sourcePkg,
                        side = side,
                        touchX = touchX,
                        touchY = touchY,
                        contentRect = contentRect,
                        requireCharge = true
                    )
                    if (BuildConfig.DEBUG) {
                        XposedReflect.logInfo(
                            xposed,
                            TAG,
                            "routed Taplus ${payloadType.name} (recentHit=${recentMedia != null}, wait=${consumeWaitMs}ms) from $sourcePkg -> $side"
                        )
                    }

                    if (takeover) {
                        suppressLegacyTaplus(svc, svcClass)
                        return@hookAllMethods defaultInterceptResult(chain.executable as? Method)
                    }
                } catch (t: Throwable) {
                    XposedReflect.logWarn(xposed, TAG, "startPickImageTask error: ${t.message}")
                }
                chain.proceed()
            }
            true
        }.onFailure { err ->
            XposedReflect.logWarn(xposed, TAG, "hook startPickImageTask failed: ${err.message}")
        }.getOrDefault(false)

        val cloudBypassCount = if (shouldBypassCloudBlacklist(prefs)) {
            hookCloudBlacklistBypass(xposed, classLoader, prefs)
        } else {
            0
        }

        if (textHooked || imageHooked || cloudBypassCount > 0) {
            XposedReflect.logInfo(
                xposed,
                TAG,
                "hooked TextContentExtensionService (text=$textHooked, image=$imageHooked, cloudBlacklistBypass=$cloudBypassCount)"
            )
        }
    }

    private fun shouldBypassCloudBlacklist(prefs: SharedPreferences?): Boolean =
        runCatching { prefs?.getBoolean("bypass_taplus_cloud_blacklist", true) ?: true }.getOrDefault(true)

    internal fun cleanCloudTaplusBlacklistJson(
        rawJson: String?,
        userLocalBlacklist: Set<String> = emptySet()
    ): String? {
        val raw = rawJson?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return runCatching {
            if (raw.startsWith("{")) {
                val root = kotlinx.serialization.json.Json.parseToJsonElement(raw)
                    as? kotlinx.serialization.json.JsonObject ?: return null
                val arr = root["taplus_blacklist"]
                    as? kotlinx.serialization.json.JsonArray ?: return null
                val kept = ArrayList<kotlinx.serialization.json.JsonElement>()
                var changed = false
                for (item in arr) {
                    val pkg = (item as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim().orEmpty()
                    if (pkg.isEmpty()) {
                        changed = true
                        continue
                    }
                    if (pkg in userLocalBlacklist) {
                        kept.add(kotlinx.serialization.json.JsonPrimitive(pkg))
                    } else {
                        changed = true
                    }
                }
                if (!changed) return null
                val updated = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(root)
                updated["taplus_blacklist"] = kotlinx.serialization.json.JsonArray(kept)
                kotlinx.serialization.json.JsonObject(updated).toString()
            } else {
                val parts = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                val kept = parts.filter { it in userLocalBlacklist }
                if (kept.size == parts.size) null else kept.joinToString(",")
            }
        }.getOrNull()
    }

    internal fun emptyResultForBlacklistReturnType(rt: Class<*>): Any? = when {
        rt == Void.TYPE || rt.name == "kotlin.Unit" -> null
        rt == Boolean::class.javaPrimitiveType || rt == Boolean::class.javaObjectType -> false
        rt == String::class.java -> ""
        rt == Array<String>::class.java -> emptyArray<String>()
        rt.isAssignableFrom(HashSet::class.java) -> HashSet<String>()
        rt.isAssignableFrom(ArrayList::class.java) -> ArrayList<String>()
        rt.isAssignableFrom(HashMap::class.java) -> HashMap<Any, Any>()
        Set::class.java.isAssignableFrom(rt) -> HashSet<String>()
        List::class.java.isAssignableFrom(rt) || Collection::class.java.isAssignableFrom(rt) -> ArrayList<String>()
        Map::class.java.isAssignableFrom(rt) -> HashMap<Any, Any>()
        else -> null
    }

    private fun clearStaleCloudTaplusBlacklist(context: Context, prefs: SharedPreferences?) {
        if (!staleCloudBlacklistCleaned.compareAndSet(false, true)) return
        runCatching {
            val cr = context.contentResolver
            val raw = android.provider.Settings.Global.getString(cr, "taplus_blacklist")
            val userLocal = runCatching {
                prefs?.getStringSet("blacklisted_packages", emptySet()).orEmpty()
            }.getOrDefault(emptySet())
            val cleaned = cleanCloudTaplusBlacklistJson(raw, userLocal) ?: return@runCatching
            android.provider.Settings.Global.putString(cr, "taplus_blacklist", cleaned)
        }
    }

    /**
     * Unlocks Xiaomi Taplus cloud-control app blacklists inside com.miui.contentextension,
     * while still strictly honoring HyperHalo's own user-configured blacklist.
     */
    private fun hookCloudBlacklistBypass(
        xposed: XposedInterface,
        classLoader: ClassLoader,
        prefs: SharedPreferences?
    ): Int {
        var hookedMethods = 0

        // Exact HyperOS 4 Taplus cloud blacklist utility:
        // com.miui.contentextension.setting.whitelist.utils.BlacklistUtils
        val exactBlacklistClass = runCatching {
            XposedReflect.findClass(
                "com.miui.contentextension.setting.whitelist.utils.BlacklistUtils",
                classLoader
            )
        }.getOrNull()
        if (exactBlacklistClass != null) {
            val exactListMethods = setOf(
                "getBlackListFromCloud",
                "getBlacklistFromAssets",
                "getBlacklistFromCloudOrAssets",
                "getBlackListFromSP",
                "getAllBlacklist",
                "getCloudBlacklist"
            )
            val exactMapMethods = setOf(
                "getBlackPageConfig",
                "getBlackPageConfigFromAssets",
                "getPreloadBlackPageConfig"
            )
            for (method in exactBlacklistClass.declaredMethods) {
                if (java.lang.reflect.Modifier.isAbstract(method.modifiers)) continue
                val name = method.name
                val rt = method.returnType
                val handler: ((io.github.libxposed.api.XposedInterface.Chain) -> Any?)? = when {
                    name == "getBlacklistIfNeed" -> { chain ->
                        if (!shouldBypassCloudBlacklist(prefs)) {
                            chain.proceed()
                        } else {
                            val ctxArg = chain.args.firstOrNull { it is Context } as? Context
                            if (ctxArg != null) {
                                clearStaleCloudTaplusBlacklist(ctxArg, prefs)
                            }
                            defaultInterceptResult(method)
                        }
                    }
                    name in exactListMethods -> { chain ->
                        if (!shouldBypassCloudBlacklist(prefs)) {
                            chain.proceed()
                        } else {
                            emptyResultForBlacklistReturnType(rt) ?: chain.proceed()
                        }
                    }
                    name in exactMapMethods -> { chain ->
                        if (!shouldBypassCloudBlacklist(prefs)) {
                            chain.proceed()
                        } else {
                            emptyResultForBlacklistReturnType(rt) ?: chain.proceed()
                        }
                    }
                    name == "getCurrentSettingBlacklist" && rt == String::class.java -> { chain ->
                        if (!shouldBypassCloudBlacklist(prefs)) chain.proceed() else ""
                    }
                    else -> null
                }
                if (handler != null) {
                    runCatching {
                        xposed.hook(method).intercept(handler)
                        hookedMethods++
                    }
                }
            }
        }

        val candidateClasses = listOf(
            SERVICE_CLASS,
            "com.miui.contentextension.utils.ContentCatcherUtil",
            "com.miui.contentextension.utils.CloudControlUtils",
            "com.miui.contentextension.utils.TaplusSetting",
            "com.miui.contentextension.utils.ContentExtensionUtils",
            "com.miui.contentextension.setting.TaplusSetting",
            "com.miui.contentextension.setting.BlackListUtils",
            "com.miui.contentextension.cloud.CloudDataManager",
            "com.miui.contentextension.cloud.CloudControlManager"
        )
        val collectionBlacklistMethodHints = listOf(
            "getblacklist", "getcloudblacklist", "getappblacklist", "getblocklist"
        )

        for (className in candidateClasses) {
            val clazz = runCatching { XposedReflect.findClass(className, classLoader) }.getOrNull() ?: continue
            for (method in clazz.declaredMethods) {
                if (java.lang.reflect.Modifier.isAbstract(method.modifiers) || method.isSynthetic || method.isBridge) continue
                val lower = method.name.lowercase()
                val rt = method.returnType
                val isBoolCheck = (rt == Boolean::class.javaPrimitiveType || rt == Boolean::class.javaObjectType) &&
                    isBlacklistBoolQueryMethodName(method.name)
                val isCollectionGetter = (Collection::class.java.isAssignableFrom(rt) || rt == Array<String>::class.java) &&
                    collectionBlacklistMethodHints.any { lower.contains(it) }

                if (!isBoolCheck && !isCollectionGetter) continue

                runCatching {
                    xposed.hook(method).intercept { chain ->
                        if (!shouldBypassCloudBlacklist(prefs)) {
                            return@intercept chain.proceed()
                        }
                        if (isBoolCheck) {
                            val pkgArg = chain.args.firstOrNull { it is String && it.contains('.') } as? String
                            if (pkgArg != null && isSourceBlacklisted(pkgArg, prefs)) {
                                return@intercept true
                            }
                            return@intercept false
                        }
                        when {
                            rt.isAssignableFrom(HashSet::class.java) -> HashSet<String>()
                            rt.isAssignableFrom(ArrayList::class.java) -> ArrayList<String>()
                            rt == Array<String>::class.java -> emptyArray<String>()
                            else -> chain.proceed()
                        }
                    }
                    hookedMethods++
                }
            }
        }
        return hookedMethods
    }

    internal fun isBlacklistBoolQueryMethodName(methodName: String): Boolean {
        val lower = methodName.lowercase()
        val boolQueryPrefixes = listOf(
            "is", "in", "check", "should", "contain", "match", "hit", "need", "block", "forbid", "deny", "filter", "has"
        )
        val boolMutatorPrefixes = listOf("update", "set", "save", "sync", "load", "refresh", "clear", "reset", "init", "allow")
        val boolBlacklistMethodHints = listOf(
            "blacklist", "blocklist", "notsupport", "unsupport", "filteredapp", "disabledapp"
        )
        return boolQueryPrefixes.any { lower.startsWith(it) } &&
            boolMutatorPrefixes.none { lower.startsWith(it) } &&
            boolBlacklistMethodHints.any { lower.contains(it) }
    }

    private fun defaultInterceptResult(method: Method?): Any? {
        val returnType = method?.returnType ?: return null
        return when (returnType) {
            Boolean::class.javaPrimitiveType, Boolean::class.javaObjectType -> false
            Int::class.javaPrimitiveType, Int::class.javaObjectType -> 0
            Long::class.javaPrimitiveType, Long::class.javaObjectType -> 0L
            else -> null
        }
    }

    private fun consumeRecentAnimatedMedia(
        xposed: XposedInterface,
        context: Context,
        sourcePkg: String,
        touchX: Float,
        touchY: Float,
        callerOnMainThread: Boolean = isMainThread()
    ): Pair<PayloadType, String>? {
        return runCatching {
            val extras = Bundle().apply {
                putString(PortalOverlayService.EXTRA_SOURCE_PKG, sourcePkg)
                putFloat(PortalOverlayService.EXTRA_TOUCH_X, touchX)
                putFloat(PortalOverlayService.EXTRA_TOUCH_Y, touchY)
                putBoolean(PortalBridgeProvider.KEY_CALLER_MAIN_THREAD, callerOnMainThread)
            }
            val res = context.contentResolver.call(
                PortalBridgeProvider.CONTENT_URI,
                PortalBridgeProvider.METHOD_CONSUME_RECENT_MEDIA,
                null,
                extras
            ) ?: return@runCatching null
            if (!res.getBoolean("hit", false)) return@runCatching null
            val path = res.getString(PortalOverlayService.EXTRA_IMAGE_PATH)?.takeIf { it.isNotBlank() }
                ?: return@runCatching null
            val type = runCatching {
                PayloadType.valueOf(res.getString(PortalOverlayService.EXTRA_TYPE) ?: PayloadType.GIF.name)
            }.getOrDefault(PayloadType.GIF)
            type to path
        }.onFailure { err ->
            XposedReflect.logWarn(xposed, TAG, "consume_recent_media failed for $sourcePkg: ${err.message}")
        }.getOrNull()
    }

    private fun isSourceBlacklisted(sourcePkg: String, prefs: SharedPreferences?): Boolean {
        val blacklist = runCatching {
            prefs?.getStringSet("blacklisted_packages", PortalContentFilter.DEFAULT_BLACKLIST)
        }.getOrNull() ?: PortalContentFilter.DEFAULT_BLACKLIST
        return sourcePkg in blacklist
    }

    @Synchronized
    private fun isWithinDebounceWindow(): Boolean =
        SystemClock.uptimeMillis() - lastTriggerTimeMs < DEBOUNCE_WINDOW_MS

    @Synchronized
    private fun markTriggered() {
        lastTriggerTimeMs = SystemClock.uptimeMillis()
    }

    @Synchronized
    private fun isDuplicateTrigger(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now - lastTriggerTimeMs < DEBOUNCE_WINDOW_MS) {
            return true
        }
        lastTriggerTimeMs = now
        return false
    }

    private fun readField(svcClass: Class<*>, svc: Service, vararg names: String): Any? {
        for (name in names) {
            val staticVal = runCatching { XposedReflect.getStaticObjectField(svcClass, name) }.getOrNull()
            if (staticVal != null) return staticVal
            val instanceVal = runCatching { XposedReflect.getObjectField(svc, name) }.getOrNull()
            if (instanceVal != null) return instanceVal
        }
        return null
    }

    private fun readTouchCoordinates(svcClass: Class<*>, svc: Service): Pair<Float, Float> {
        val ptF = readField(svcClass, svc, "sFirstTouchPoint", "mFirstTouchPoint") as? PointF
        if (ptF != null && (ptF.x > 0f || ptF.y > 0f)) {
            return ptF.x to ptF.y
        }
        val pt = readField(svcClass, svc, "sInjectorPoint", "mInjectorPoint") as? Point
        if (pt != null && (pt.x > 0 || pt.y > 0)) {
            return pt.x.toFloat() to pt.y.toFloat()
        }
        val rect = readField(svcClass, svc, "sContentRect", "mContentRect") as? Rect
        if (rect != null && !rect.isEmpty) {
            return rect.centerX().toFloat() to rect.centerY().toFloat()
        }
        return -1f to -1f
    }

    private fun readContentRect(svcClass: Class<*>, svc: Service): Rect? {
        val rect = readField(svcClass, svc, "sContentRect", "mContentRect") as? Rect
        return rect?.takeIf { !it.isEmpty }
    }

    private fun readCapturedBitmap(svcClass: Class<*>, svc: Service): Bitmap? {
        val primary = (readField(svcClass, svc, "sBitmap", "mBitmap") as? Bitmap)
            ?.takeIf { !it.isRecycled }
        if (primary != null) return primary

        return (readField(svcClass, svc, "sBackupBitmap", "mBackupBitmap") as? Bitmap)
            ?.takeIf { !it.isRecycled }
    }

    private fun readSourcePackage(svcClass: Class<*>, svc: Service, fallback: String): String {
        return (readField(svcClass, svc, "sInjectorPackage", "mInjectorPackage") as? String)
            ?.takeIf { it.isNotBlank() } ?: fallback
    }

    private fun resolvePreferredSide(svc: Service, touchX: Float, prefs: SharedPreferences?): PortalSide {
        val prefSide = runCatching { prefs?.getString("default_dock_side", "RIGHT") }.getOrNull()
        return when (prefSide) {
            "LEFT" -> PortalSide.LEFT
            "AUTO", "SMART" -> {
                val width = svc.resources.displayMetrics.widthPixels.coerceAtLeast(1)
                if (touchX >= 0f && touchX < width * 0.42f) PortalSide.LEFT else PortalSide.RIGHT
            }
            else -> PortalSide.RIGHT
        }
    }

    private fun shouldTakeoverPopup(prefs: SharedPreferences?): Boolean =
        runCatching { prefs?.getBoolean("takeover_taplus_popup", true) ?: true }.getOrDefault(true)

    private fun clearBitmapFields(
        svcClass: Class<*>,
        svc: Service,
        recycle: Boolean,
        keepBitmap: Bitmap? = null
    ) {
        if (keepBitmap != null) {
            for (name in arrayOf("sBitmap", "sBackupBitmap")) {
                val b = runCatching { XposedReflect.getStaticObjectField(svcClass, name) as? Bitmap }.getOrNull()
                if (b != null && b !== keepBitmap && !b.isRecycled) {
                    runCatching { b.recycle() }
                }
            }
            for (name in arrayOf("mBitmap", "mBackupBitmap")) {
                val b = runCatching { XposedReflect.getObjectField(svc, name) as? Bitmap }.getOrNull()
                if (b != null && b !== keepBitmap && !b.isRecycled) {
                    runCatching { b.recycle() }
                }
            }
        } else if (recycle) {
            runCatching { XposedReflect.callMethod(svc, "recycleBitmaps") }
        }
        for (name in arrayOf("sBitmap", "sBackupBitmap")) {
            runCatching { XposedReflect.setStaticObjectField(svcClass, name, null) }
        }
        for (name in arrayOf("mBitmap", "mBackupBitmap")) {
            runCatching { XposedReflect.setObjectField(svc, name, null) }
        }
    }

    private fun suppressLegacyTaplus(
        svc: Service,
        svcClass: Class<*>,
        recycleBitmaps: Boolean = true,
        keepBitmap: Bitmap? = null
    ) {
        runCatching { XposedReflect.setStaticBooleanField(svcClass, "sIsTaskFinished", true) }
        runCatching { XposedReflect.callMethod(svc, "destroySplashFloatView") }
        runCatching { XposedReflect.callMethod(svc, "destroyFloatView") }
        clearBitmapFields(svcClass, svc, recycle = recycleBitmaps, keepBitmap = keepBitmap)
        runCatching { XposedReflect.callStaticMethod(svcClass, "clearResult") }
            .onFailure { runCatching { XposedReflect.setStaticObjectField(svcClass, "mCatcherResult", null) } }
    }
}
