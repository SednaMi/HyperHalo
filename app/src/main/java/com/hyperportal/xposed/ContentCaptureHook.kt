package com.hyperportal.xposed

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import com.hyperportal.core.PayloadType
import com.hyperportal.core.PortalBridgeProvider
import com.hyperportal.core.PortalContentFilter
import com.hyperportal.core.PortalSide
import com.hyperportal.overlay.PortalOverlayService
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.nio.ByteBuffer
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Hooks View long-press + edge drag inside third-party apps (e.g. WeChat, Xiaohongshu, NetEase Music).
 * Uses per-View TouchState with configurable hold threshold, scroll cancellation guard,
 * per-view coordinates, Glide GIF preservation, and PortalBridgeProvider IPC.
 */
object ContentCaptureHook {

    private const val TAG = "HyperPortal.Capture"
    private const val DEFAULT_HOLD_THRESHOLD_MS = 680
    private const val MOVE_SLOP_DP = 16f
    private const val DRAG_THRESHOLD_DP = 28f
    private const val MAX_IMAGE_SIDE = 2048

    private data class TouchState(
        val downX: Float,
        val downY: Float,
        val downTime: Long,
        var triggered: Boolean = false,
        var cancelled: Boolean = false
    )

    private val touchStates = WeakHashMap<View, TouchState>()
    private var injectingCancel = false

    fun install(lpparam: XC_LoadPackage.LoadPackageParam, prefs: XSharedPreferences) {
        if (!prefs.getBoolean("bypass_long_press", true)) return

        runCatching {
            hookLongPressDrag(lpparam, prefs)
        }.onFailure {
            XposedBridge.log("$TAG: failed in ${lpparam.packageName}: ${it.message}")
        }
    }

    private fun hookLongPressDrag(lpparam: XC_LoadPackage.LoadPackageParam, prefs: XSharedPreferences) {
        XposedHelpers.findAndHookMethod(
            View::class.java,
            "dispatchTouchEvent",
            MotionEvent::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (injectingCancel) return
                    val view = param.thisObject as? View ?: return
                    if (view !is TextView && view !is ImageView) return
                    val event = param.args[0] as? MotionEvent ?: return

                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            touchStates[view] = TouchState(
                                downX = event.rawX,
                                downY = event.rawY,
                                downTime = SystemClock.uptimeMillis()
                            )
                        }

                        MotionEvent.ACTION_MOVE -> {
                            val state = touchStates[view] ?: return
                            if (state.cancelled) return
                            if (state.triggered) {
                                param.result = true
                                return
                            }

                            val density = view.resources.displayMetrics.density
                            val dx = event.rawX - state.downX
                            val dy = event.rawY - state.downY
                            val heldMs = SystemClock.uptimeMillis() - state.downTime

                            prefs.reload()
                            val holdThresholdMs = prefs.getInt("long_press_delay_ms", DEFAULT_HOLD_THRESHOLD_MS)
                                .toLong()
                                .coerceIn(400L, 1500L)

                            // Cancel if user moved finger before reaching holdThresholdMs (normal scroll/swipe)
                            if (heldMs < holdThresholdMs) {
                                if (hypot(dx, dy) > MOVE_SLOP_DP * density) {
                                    state.cancelled = true
                                }
                                return
                            }

                            val thresholdPx = DRAG_THRESHOLD_DP * density
                            if (abs(dx) > thresholdPx && abs(dx) > abs(dy) * 1.3f) {
                                state.triggered = true
                                val screenW = view.resources.displayMetrics.widthPixels
                                if (!PortalContentFilter.isVideoEdgeSpeedZone(lpparam.packageName, state.downX, screenW)) {
                                    val side = when (prefs.getString("default_dock_side", "RIGHT")) {
                                        "LEFT" -> PortalSide.LEFT
                                        "AUTO" -> if (dx < 0) PortalSide.LEFT else PortalSide.RIGHT
                                        else -> PortalSide.RIGHT
                                    }
                                    dispatchCapturedView(
                                        view = view,
                                        pkgName = lpparam.packageName,
                                        side = side,
                                        touchX = event.rawX,
                                        touchY = event.rawY
                                    )
                                    cancelHostGesture(view, event)
                                    param.result = true
                                }
                            }
                        }

                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            touchStates.remove(view)
                        }
                    }
                }
            }
        )
    }

    private fun cancelHostGesture(view: View, sourceEvent: MotionEvent) {
        runCatching {
            injectingCancel = true
            val cancelEvent = MotionEvent.obtain(sourceEvent).apply {
                action = MotionEvent.ACTION_CANCEL
            }
            view.dispatchTouchEvent(cancelEvent)
            cancelEvent.recycle()
        }.also {
            injectingCancel = false
        }
    }

    private fun dispatchCapturedView(
        view: View,
        pkgName: String,
        side: PortalSide,
        touchX: Float,
        touchY: Float
    ) {
        val ctx = view.context ?: return
        when (view) {
            is TextView -> {
                val raw = view.text?.toString().orEmpty()
                val selStart = view.selectionStart
                val selEnd = view.selectionEnd
                val selected = if (selStart >= 0 && selEnd > selStart && selEnd <= raw.length) {
                    raw.substring(selStart, selEnd).trim()
                } else {
                    raw.trim()
                }
                if (selected.isNotBlank() && !PortalContentFilter.isNoisePlayerText(selected)) {
                    sendToPortal(ctx, PayloadType.TEXT, selected, null, pkgName, side, touchX, touchY)
                }
            }

            is ImageView -> {
                val gifPath = tryWriteGlideGifViaBridge(ctx, view)
                if (gifPath != null) {
                    sendToPortal(ctx, PayloadType.GIF, "", gifPath, pkgName, side, touchX, touchY)
                    return
                }
                val imgPath = writeBitmapViaBridge(ctx, view)
                if (imgPath != null) {
                    sendToPortal(ctx, PayloadType.IMAGE, "", imgPath, pkgName, side, touchX, touchY)
                }
            }
        }
    }

    private fun tryWriteGlideGifViaBridge(context: Context, imageView: ImageView): String? {
        return runCatching {
            val drawable = imageView.drawable ?: return null
            if (!drawable.javaClass.name.contains("GifDrawable")) return null
            val buffer = XposedHelpers.callMethod(drawable, "getBuffer") as? ByteBuffer ?: return null
            val dup = buffer.asReadOnlyBuffer()
            dup.rewind()
            val bytes = ByteArray(dup.remaining())
            dup.get(bytes)
            if (bytes.isEmpty()) return null

            writeBytesToBridge(context, "gif", bytes)
        }.getOrNull()
    }

    private fun writeBitmapViaBridge(context: Context, imageView: ImageView): String? {
        return runCatching {
            val drawable = imageView.drawable ?: return null
            val rawBitmap = if (drawable is BitmapDrawable && drawable.bitmap != null) {
                drawable.bitmap
            } else {
                val w = drawable.intrinsicWidth.coerceAtLeast(1).coerceAtMost(MAX_IMAGE_SIDE)
                val h = drawable.intrinsicHeight.coerceAtLeast(1).coerceAtMost(MAX_IMAGE_SIDE)
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
                    val canvas = Canvas(bmp)
                    drawable.setBounds(0, 0, canvas.width, canvas.height)
                    drawable.draw(canvas)
                }
            }
            writeRawBitmapViaBridge(context, rawBitmap)
        }.onFailure {
            XposedBridge.log("$TAG: writeBitmapViaBridge failed: ${it.message}")
        }.getOrNull()
    }

    internal fun writeRawBitmapViaBridge(context: Context, rawBitmap: Bitmap): String? {
        return runCatching {
            val maxSide = max(rawBitmap.width, rawBitmap.height)
            val finalBitmap = if (maxSide > MAX_IMAGE_SIDE) {
                val ratio = MAX_IMAGE_SIDE.toFloat() / maxSide.toFloat()
                Bitmap.createScaledBitmap(
                    rawBitmap,
                    (rawBitmap.width * ratio).roundToInt().coerceAtLeast(1),
                    (rawBitmap.height * ratio).roundToInt().coerceAtLeast(1),
                    true
                )
            } else {
                rawBitmap
            }

            val alloc = context.contentResolver.call(
                PortalBridgeProvider.CONTENT_URI,
                PortalBridgeProvider.METHOD_ALLOC_CAPTURE,
                "jpg",
                null
            ) ?: return null

            val writeUri = alloc.getString(PortalBridgeProvider.KEY_WRITE_URI)?.let(Uri::parse) ?: return null
            val imagePath = alloc.getString(PortalBridgeProvider.KEY_IMAGE_PATH) ?: return null

            context.contentResolver.openOutputStream(writeUri, "wt")?.use { out ->
                finalBitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
            } ?: return null

            if (finalBitmap !== rawBitmap) {
                finalBitmap.recycle()
            }
            imagePath
        }.onFailure {
            XposedBridge.log("$TAG: writeRawBitmapViaBridge failed: ${it.message}")
        }.getOrNull()
    }

    private fun writeBytesToBridge(context: Context, ext: String, bytes: ByteArray): String? {
        val alloc = context.contentResolver.call(
            PortalBridgeProvider.CONTENT_URI,
            PortalBridgeProvider.METHOD_ALLOC_CAPTURE,
            ext,
            null
        ) ?: return null

        val writeUri = alloc.getString(PortalBridgeProvider.KEY_WRITE_URI)?.let(Uri::parse) ?: return null
        val imagePath = alloc.getString(PortalBridgeProvider.KEY_IMAGE_PATH) ?: return null

        context.contentResolver.openOutputStream(writeUri, "wt")?.use { out ->
            out.write(bytes)
        } ?: return null
        return imagePath
    }

    internal fun sendToPortal(
        context: Context,
        type: PayloadType,
        text: String,
        imagePath: String?,
        sourcePkg: String,
        side: PortalSide,
        touchX: Float = -1f,
        touchY: Float = -1f,
        contentRect: android.graphics.Rect? = null,
        requireCharge: Boolean = false
    ) {
        val extras = Bundle().apply {
            putString(PortalOverlayService.EXTRA_TYPE, type.name)
            putString(PortalOverlayService.EXTRA_TEXT, text)
            putString(PortalOverlayService.EXTRA_IMAGE_PATH, imagePath)
            putString(PortalOverlayService.EXTRA_SOURCE_PKG, sourcePkg)
            putString(PortalOverlayService.EXTRA_SIDE, side.name)
            putFloat(PortalOverlayService.EXTRA_TOUCH_X, touchX)
            putFloat(PortalOverlayService.EXTRA_TOUCH_Y, touchY)
            if (contentRect != null && !contentRect.isEmpty) {
                putInt(PortalOverlayService.EXTRA_CONTENT_LEFT, contentRect.left)
                putInt(PortalOverlayService.EXTRA_CONTENT_TOP, contentRect.top)
                putInt(PortalOverlayService.EXTRA_CONTENT_RIGHT, contentRect.right)
                putInt(PortalOverlayService.EXTRA_CONTENT_BOTTOM, contentRect.bottom)
            }
            putBoolean(PortalOverlayService.EXTRA_REQUIRE_CHARGE, requireCharge)
        }

        val bridged = runCatching {
            val res = context.contentResolver.call(
                PortalBridgeProvider.CONTENT_URI,
                PortalBridgeProvider.METHOD_OPEN_PORTAL,
                null,
                extras
            )
            res?.getBoolean("ok", false) == true
        }.getOrDefault(false)

        if (bridged) return

        // Fallback for text payloads when bridge is unreachable
        runCatching {
            val intent = Intent(PortalOverlayService.ACTION_OPEN_PORTAL).apply {
                component = ComponentName("com.hyperportal", PortalOverlayService::class.java.name)
                putExtras(extras)
            }
            context.startService(intent)
        }.onFailure {
            XposedBridge.log("$TAG: failed to invoke PortalOverlayService: ${it.message}")
        }
    }
}
