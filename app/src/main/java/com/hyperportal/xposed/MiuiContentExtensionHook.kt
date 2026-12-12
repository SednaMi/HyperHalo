package com.hyperportal.xposed

import android.app.Service
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.PointF
import android.graphics.Rect
import android.os.SystemClock
import com.hyperportal.core.PayloadType
import com.hyperportal.core.PortalContentFilter
import com.hyperportal.core.PortalSide
import io.github.libxposed.api.XposedInterface

/**
 * Hooks HyperOS Content Extension (com.miui.contentextension.services.TextContentExtensionService):
 * - Respects user blacklist (e.g. MT Manager) so file managers never trigger accidental grabs.
 * - Filters Douyin / video player edge speed-up zones and accessibility noise ("暂停视频，按钮").
 * - Deduplicates rapid double-triggers within 750ms.
 * - Routes directly to HyperPortal with exact touch coordinates and configured dock side.
 */
object MiuiContentExtensionHook {

    private const val TAG = "HyperPortal.ContentExt"
    private const val SERVICE_CLASS = "com.miui.contentextension.services.TextContentExtensionService"
    private const val DEBOUNCE_WINDOW_MS = 750L

    @Volatile
    private var lastTriggerTimeMs: Long = 0L

    fun install(
        xposed: XposedInterface,
        pkgName: String,
        classLoader: ClassLoader,
        prefs: SharedPreferences?
    ) {
        runCatching {
            val svcClass = XposedReflect.findClass(SERVICE_CLASS, classLoader)

            XposedReflect.hookMethod(xposed, svcClass, "startPickTextTask") { chain ->
                val svc = chain.thisObject as? Service ?: return@hookMethod chain.proceed()
                val sourcePkg = readSourcePackage(svcClass, pkgName)
                if (isSourceBlacklisted(sourcePkg, prefs)) return@hookMethod chain.proceed()

                val text = runCatching {
                    XposedReflect.getStaticObjectField(svcClass, "sContent") as? String
                }.getOrNull()?.trim().orEmpty()
                if (text.isBlank()) return@hookMethod chain.proceed()

                val (touchX, touchY) = readTouchCoordinates(svcClass)
                val screenW = svc.resources.displayMetrics.widthPixels

                if (PortalContentFilter.isNoisePlayerText(text) ||
                    PortalContentFilter.isVideoEdgeSpeedZone(sourcePkg, touchX, screenW)
                ) {
                    if (shouldTakeoverPopup(prefs)) {
                        suppressLegacyTaplus(svc, svcClass)
                        return@hookMethod null
                    }
                    return@hookMethod chain.proceed()
                }

                if (isDuplicateTrigger()) {
                    if (shouldTakeoverPopup(prefs)) {
                        suppressLegacyTaplus(svc, svcClass)
                        return@hookMethod null
                    }
                    return@hookMethod chain.proceed()
                }

                val side = resolvePreferredSide(svc, touchX, prefs)
                val contentRect = readContentRect(svcClass)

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
                    requireCharge = true
                )
                XposedReflect.logInfo(
                    xposed,
                    TAG,
                    "routed Taplus text (${text.take(24)}) from $sourcePkg @($touchX,$touchY) rect=$contentRect -> $side"
                )

                if (shouldTakeoverPopup(prefs)) {
                    suppressLegacyTaplus(svc, svcClass)
                    return@hookMethod null
                }
                chain.proceed()
            }

            XposedReflect.hookMethod(xposed, svcClass, "startPickImageTask") { chain ->
                val svc = chain.thisObject as? Service ?: return@hookMethod chain.proceed()
                val sourcePkg = readSourcePackage(svcClass, pkgName)
                if (isSourceBlacklisted(sourcePkg, prefs)) return@hookMethod chain.proceed()

                val (touchX, touchY) = readTouchCoordinates(svcClass)
                val screenW = svc.resources.displayMetrics.widthPixels
                if (PortalContentFilter.isVideoEdgeSpeedZone(sourcePkg, touchX, screenW)) {
                    if (shouldTakeoverPopup(prefs)) {
                        suppressLegacyTaplus(svc, svcClass)
                        return@hookMethod null
                    }
                    return@hookMethod chain.proceed()
                }

                val bmp = readCapturedBitmap(svcClass) ?: return@hookMethod chain.proceed()

                if (isDuplicateTrigger()) {
                    if (shouldTakeoverPopup(prefs)) {
                        suppressLegacyTaplus(svc, svcClass)
                        return@hookMethod null
                    }
                    return@hookMethod chain.proceed()
                }

                val imagePath = ContentCaptureHook.writeRawBitmapViaBridge(svc, bmp)
                    ?: return@hookMethod chain.proceed()
                val side = resolvePreferredSide(svc, touchX, prefs)
                val contentRect = readContentRect(svcClass)

                ContentCaptureHook.sendToPortal(
                    context = svc,
                    type = PayloadType.IMAGE,
                    text = "",
                    imagePath = imagePath,
                    sourcePkg = sourcePkg,
                    side = side,
                    touchX = touchX,
                    touchY = touchY,
                    contentRect = contentRect,
                    requireCharge = true
                )
                XposedReflect.logInfo(
                    xposed,
                    TAG,
                    "routed Taplus image from $sourcePkg @($touchX,$touchY) rect=$contentRect -> $side"
                )

                if (shouldTakeoverPopup(prefs)) {
                    suppressLegacyTaplus(svc, svcClass)
                    return@hookMethod null
                }
                chain.proceed()
            }

            XposedReflect.logInfo(xposed, TAG, "hooked TextContentExtensionService startPickTextTask/startPickImageTask")
        }.onFailure {
            XposedReflect.logWarn(xposed, TAG, "hook failed: ${it.message}")
        }
    }

    private fun isSourceBlacklisted(sourcePkg: String, prefs: SharedPreferences?): Boolean {
        val blacklist = prefs?.getStringSet("blacklisted_packages", PortalContentFilter.DEFAULT_BLACKLIST)
            ?: PortalContentFilter.DEFAULT_BLACKLIST
        return sourcePkg in blacklist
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

    private fun readTouchCoordinates(svcClass: Class<*>): Pair<Float, Float> {
        runCatching {
            val pt = XposedReflect.getStaticObjectField(svcClass, "sFirstTouchPoint") as? PointF
            if (pt != null && (pt.x > 0f || pt.y > 0f)) {
                return pt.x to pt.y
            }
        }
        runCatching {
            val pt = XposedReflect.getStaticObjectField(svcClass, "sInjectorPoint") as? Point
            if (pt != null && (pt.x > 0 || pt.y > 0)) {
                return pt.x.toFloat() to pt.y.toFloat()
            }
        }
        runCatching {
            val rect = XposedReflect.getStaticObjectField(svcClass, "sContentRect") as? Rect
            if (rect != null && !rect.isEmpty) {
                return rect.centerX().toFloat() to rect.centerY().toFloat()
            }
        }
        return -1f to -1f
    }

    private fun readContentRect(svcClass: Class<*>): Rect? {
        return runCatching {
            val rect = XposedReflect.getStaticObjectField(svcClass, "sContentRect") as? Rect
            rect?.takeIf { !it.isEmpty }
        }.getOrNull()
    }

    private fun readCapturedBitmap(svcClass: Class<*>): Bitmap? {
        val primary = runCatching {
            XposedReflect.getStaticObjectField(svcClass, "sBitmap") as? Bitmap
        }.getOrNull()?.takeIf { !it.isRecycled }
        if (primary != null) return primary

        return runCatching {
            XposedReflect.getStaticObjectField(svcClass, "sBackupBitmap") as? Bitmap
        }.getOrNull()?.takeIf { !it.isRecycled }
    }

    private fun readSourcePackage(svcClass: Class<*>, fallback: String): String {
        return runCatching {
            XposedReflect.getStaticObjectField(svcClass, "sInjectorPackage") as? String
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallback
    }

    private fun resolvePreferredSide(svc: Service, touchX: Float, prefs: SharedPreferences?): PortalSide {
        return when (prefs?.getString("default_dock_side", "RIGHT")) {
            "LEFT" -> PortalSide.LEFT
            "AUTO" -> {
                val width = svc.resources.displayMetrics.widthPixels.coerceAtLeast(1)
                if (touchX >= 0f && touchX < width * 0.42f) PortalSide.LEFT else PortalSide.RIGHT
            }
            else -> PortalSide.RIGHT
        }
    }

    private fun shouldTakeoverPopup(prefs: SharedPreferences?): Boolean =
        prefs?.getBoolean("takeover_taplus_popup", true) ?: true

    private fun suppressLegacyTaplus(svc: Service, svcClass: Class<*>) {
        runCatching { XposedReflect.setStaticBooleanField(svcClass, "sIsTaskFinished", true) }
        runCatching { XposedReflect.callMethod(svc, "destroySplashFloatView") }
        runCatching { XposedReflect.callMethod(svc, "destroyFloatView") }
    }
}
