package com.hyperportal.xposed

import android.app.Service
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.PointF
import android.graphics.Rect
import android.os.SystemClock
import com.hyperportal.core.PayloadType
import com.hyperportal.core.PortalContentFilter
import com.hyperportal.core.PortalSide
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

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

    fun install(lpparam: XC_LoadPackage.LoadPackageParam, prefs: XSharedPreferences) {
        runCatching {
            val svcClass = XposedHelpers.findClass(SERVICE_CLASS, lpparam.classLoader)

            XposedHelpers.findAndHookMethod(
                svcClass,
                "startPickTextTask",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val svc = param.thisObject as? Service ?: return
                        val sourcePkg = readSourcePackage(svcClass, lpparam.packageName)
                        if (isSourceBlacklisted(sourcePkg, prefs)) return

                        val text = runCatching {
                            XposedHelpers.getStaticObjectField(svcClass, "sContent") as? String
                        }.getOrNull()?.trim().orEmpty()
                        if (text.isBlank()) return

                        val (touchX, touchY) = readTouchCoordinates(svcClass)
                        val screenW = svc.resources.displayMetrics.widthPixels

                        if (PortalContentFilter.isNoisePlayerText(text) ||
                            PortalContentFilter.isVideoEdgeSpeedZone(sourcePkg, touchX, screenW)
                        ) {
                            if (shouldTakeoverPopup(prefs)) {
                                suppressLegacyTaplus(svc, svcClass)
                                param.result = null
                            }
                            return
                        }

                        if (isDuplicateTrigger()) {
                            if (shouldTakeoverPopup(prefs)) {
                                suppressLegacyTaplus(svc, svcClass)
                                param.result = null
                            }
                            return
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
                        XposedBridge.log("$TAG: routed Taplus text (${text.take(24)}) from $sourcePkg @($touchX,$touchY) rect=$contentRect -> $side")

                        if (shouldTakeoverPopup(prefs)) {
                            suppressLegacyTaplus(svc, svcClass)
                            param.result = null
                        }
                    }
                }
            )

            XposedHelpers.findAndHookMethod(
                svcClass,
                "startPickImageTask",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val svc = param.thisObject as? Service ?: return
                        val sourcePkg = readSourcePackage(svcClass, lpparam.packageName)
                        if (isSourceBlacklisted(sourcePkg, prefs)) return

                        val (touchX, touchY) = readTouchCoordinates(svcClass)
                        val screenW = svc.resources.displayMetrics.widthPixels
                        if (PortalContentFilter.isVideoEdgeSpeedZone(sourcePkg, touchX, screenW)) {
                            if (shouldTakeoverPopup(prefs)) {
                                suppressLegacyTaplus(svc, svcClass)
                                param.result = null
                            }
                            return
                        }

                        val bmp = readCapturedBitmap(svcClass) ?: return

                        if (isDuplicateTrigger()) {
                            if (shouldTakeoverPopup(prefs)) {
                                suppressLegacyTaplus(svc, svcClass)
                                param.result = null
                            }
                            return
                        }

                        val imagePath = ContentCaptureHook.writeRawBitmapViaBridge(svc, bmp) ?: return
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
                        XposedBridge.log("$TAG: routed Taplus image from $sourcePkg @($touchX,$touchY) rect=$contentRect -> $side")

                        if (shouldTakeoverPopup(prefs)) {
                            suppressLegacyTaplus(svc, svcClass)
                            param.result = null
                        }
                    }
                }
            )

            XposedBridge.log("$TAG: hooked TextContentExtensionService startPickTextTask/startPickImageTask")
        }.onFailure {
            XposedBridge.log("$TAG: hook failed: ${it.message}")
        }
    }

    private fun isSourceBlacklisted(sourcePkg: String, prefs: XSharedPreferences): Boolean {
        prefs.reload()
        val blacklist = prefs.getStringSet("blacklisted_packages", PortalContentFilter.DEFAULT_BLACKLIST)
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
            val pt = XposedHelpers.getStaticObjectField(svcClass, "sFirstTouchPoint") as? PointF
            if (pt != null && (pt.x > 0f || pt.y > 0f)) {
                return pt.x to pt.y
            }
        }
        runCatching {
            val pt = XposedHelpers.getStaticObjectField(svcClass, "sInjectorPoint") as? Point
            if (pt != null && (pt.x > 0 || pt.y > 0)) {
                return pt.x.toFloat() to pt.y.toFloat()
            }
        }
        runCatching {
            val rect = XposedHelpers.getStaticObjectField(svcClass, "sContentRect") as? Rect
            if (rect != null && !rect.isEmpty) {
                return rect.centerX().toFloat() to rect.centerY().toFloat()
            }
        }
        return -1f to -1f
    }

    private fun readContentRect(svcClass: Class<*>): Rect? {
        return runCatching {
            val rect = XposedHelpers.getStaticObjectField(svcClass, "sContentRect") as? Rect
            rect?.takeIf { !it.isEmpty }
        }.getOrNull()
    }

    private fun readCapturedBitmap(svcClass: Class<*>): Bitmap? {
        val primary = runCatching {
            XposedHelpers.getStaticObjectField(svcClass, "sBitmap") as? Bitmap
        }.getOrNull()?.takeIf { !it.isRecycled }
        if (primary != null) return primary

        return runCatching {
            XposedHelpers.getStaticObjectField(svcClass, "sBackupBitmap") as? Bitmap
        }.getOrNull()?.takeIf { !it.isRecycled }
    }

    private fun readSourcePackage(svcClass: Class<*>, fallback: String): String {
        return runCatching {
            XposedHelpers.getStaticObjectField(svcClass, "sInjectorPackage") as? String
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallback
    }

    private fun resolvePreferredSide(svc: Service, touchX: Float, prefs: XSharedPreferences): PortalSide {
        prefs.reload()
        return when (prefs.getString("default_dock_side", "RIGHT")) {
            "LEFT" -> PortalSide.LEFT
            "AUTO" -> {
                val width = svc.resources.displayMetrics.widthPixels.coerceAtLeast(1)
                if (touchX >= 0f && touchX < width * 0.42f) PortalSide.LEFT else PortalSide.RIGHT
            }
            else -> PortalSide.RIGHT
        }
    }

    private fun shouldTakeoverPopup(prefs: XSharedPreferences): Boolean {
        prefs.reload()
        return prefs.getBoolean("takeover_taplus_popup", true)
    }

    private fun suppressLegacyTaplus(svc: Service, svcClass: Class<*>) {
        runCatching { XposedHelpers.setStaticBooleanField(svcClass, "sIsTaskFinished", true) }
        runCatching { XposedHelpers.callMethod(svc, "destroySplashFloatView") }
        runCatching { XposedHelpers.callMethod(svc, "destroyFloatView") }
    }
}
