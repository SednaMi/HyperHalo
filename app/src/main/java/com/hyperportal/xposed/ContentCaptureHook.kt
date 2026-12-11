package com.hyperportal.xposed

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import com.hyperportal.core.PayloadType
import com.hyperportal.core.PortalSide
import com.hyperportal.overlay.PortalOverlayService
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

/**
 * Hooks View long-press + edge drag inside third-party apps (e.g. WeChat, Xiaohongshu, NetEase Music).
 * Bypasses app-level "block save / report only" menus by reading raw TextView text or ImageView Bitmap
 * directly in memory and forwarding to HyperPortal's dual-edge floating portal.
 */
object ContentCaptureHook {

    private const val TAG = "HyperPortal.Capture"
    private const val DRAG_THRESHOLD_PX = 140f

    fun install(lpparam: XC_LoadPackage.LoadPackageParam, prefs: XSharedPreferences) {
        if (!prefs.getBoolean("bypass_long_press", true)) return

        runCatching {
            hookLongPressDrag(lpparam)
        }.onFailure {
            XposedBridge.log("$TAG: failed in ${lpparam.packageName}: ${it.message}")
        }
    }

    private fun hookLongPressDrag(lpparam: XC_LoadPackage.LoadPackageParam) {
        var downX = 0f
        var downY = 0f
        var downTime = 0L
        var triggered = false

        XposedHelpers.findAndHookMethod(
            View::class.java,
            "dispatchTouchEvent",
            MotionEvent::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    if (view !is TextView && view !is ImageView) return
                    val event = param.args[0] as? MotionEvent ?: return

                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = event.rawX
                            downY = event.rawY
                            downTime = System.currentTimeMillis()
                            triggered = false
                        }

                        MotionEvent.ACTION_MOVE -> {
                            if (triggered) return
                            val heldMs = System.currentTimeMillis() - downTime
                            val dx = event.rawX - downX
                            val dy = event.rawY - downY
                            // Long press (> 420ms) + horizontal drag towards left/right edge
                            if (heldMs > 420 && abs(dx) > DRAG_THRESHOLD_PX && abs(dx) > abs(dy) * 1.4f) {
                                triggered = true
                                val side = if (dx < 0) PortalSide.LEFT else PortalSide.RIGHT
                                dispatchCapturedView(view, lpparam.packageName, side)
                            }
                        }

                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            triggered = false
                        }
                    }
                }
            }
        )
    }

    private fun dispatchCapturedView(view: View, pkgName: String, side: PortalSide) {
        val ctx = view.context ?: return
        when (view) {
            is TextView -> {
                val text = view.text?.toString()?.trim().orEmpty()
                if (text.isNotBlank()) {
                    sendToPortal(ctx, PayloadType.TEXT, text, null, pkgName, side)
                }
            }

            is ImageView -> {
                val path = dumpImageViewToCache(ctx, view)
                if (path != null) {
                    sendToPortal(ctx, PayloadType.IMAGE, "", path, pkgName, side)
                }
            }
        }
    }

    private fun dumpImageViewToCache(context: Context, imageView: ImageView): String? {
        return runCatching {
            val drawable = imageView.drawable ?: return null
            val bitmap = if (drawable is BitmapDrawable && drawable.bitmap != null) {
                drawable.bitmap
            } else {
                val w = drawable.intrinsicWidth.coerceAtLeast(1).coerceAtMost(2048)
                val h = drawable.intrinsicHeight.coerceAtLeast(1).coerceAtMost(2048)
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
                    val canvas = Canvas(bmp)
                    drawable.setBounds(0, 0, canvas.width, canvas.height)
                    drawable.draw(canvas)
                }
            }
            val dir = File(context.externalCacheDir ?: context.cacheDir, "hyperportal_capture")
            dir.mkdirs()
            val outFile = File(dir, "cap_${System.currentTimeMillis()}.jpg")
            FileOutputStream(outFile).use { fos ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 92, fos)
            }
            outFile.absolutePath
        }.getOrNull()
    }

    private fun sendToPortal(
        context: Context,
        type: PayloadType,
        text: String,
        imagePath: String?,
        sourcePkg: String,
        side: PortalSide
    ) {
        runCatching {
            val intent = Intent(PortalOverlayService.ACTION_OPEN_PORTAL).apply {
                component = ComponentName("com.hyperportal", PortalOverlayService::class.java.name)
                putExtra(PortalOverlayService.EXTRA_TYPE, type.name)
                putExtra(PortalOverlayService.EXTRA_TEXT, text)
                putExtra(PortalOverlayService.EXTRA_IMAGE_PATH, imagePath)
                putExtra(PortalOverlayService.EXTRA_SOURCE_PKG, sourcePkg)
                putExtra(PortalOverlayService.EXTRA_SIDE, side.name)
            }
            context.startForegroundService(intent)
        }.onFailure {
            XposedBridge.log("$TAG: failed to invoke PortalOverlayService: ${it.message}")
        }
    }
}
