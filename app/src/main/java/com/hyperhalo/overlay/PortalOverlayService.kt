package com.hyperhalo.overlay

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.hyperhalo.core.DiagnosticLogger
import com.hyperhalo.core.NativeSidebarGeometry
import com.hyperhalo.core.PayloadType
import com.hyperhalo.core.PortalPayload
import com.hyperhalo.core.PortalPrefs
import com.hyperhalo.core.PortalSide

/**
 * Compatibility service shim + public entrypoints for overlay portal operations.
 * All overlay windows are managed in-process by PortalOverlayController with zero persistent notification.
 */
class PortalOverlayService : Service() {

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val controller = PortalOverlayController.getInstance(applicationContext)
        when (intent?.action) {
            ACTION_OPEN_PORTAL -> {
                PortalPrefs.init(applicationContext)
                val settings = PortalPrefs.settings.value
                val sourcePkg = intent.getStringExtra(EXTRA_SOURCE_PKG).orEmpty()
                if (!settings.moduleEnabled || (sourcePkg.isNotBlank() && sourcePkg in settings.blacklistedPackages)) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                val rawImagePath = intent.getStringExtra(EXTRA_IMAGE_PATH)
                val safeImagePath = rawImagePath?.takeIf {
                    com.hyperhalo.core.PortalBridgeProvider.isAllowedImagePath(applicationContext, it)
                }
                if (!rawImagePath.isNullOrBlank() && safeImagePath == null) {
                    DiagnosticLogger.w("PortalOverlayService", "ACTION_OPEN_PORTAL rejected disallowed image path")
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                val payload = PortalPayload(
                    type = runCatching {
                        PayloadType.valueOf(intent.getStringExtra(EXTRA_TYPE) ?: PayloadType.TEXT.name)
                    }.getOrDefault(PayloadType.TEXT),
                    text = intent.getStringExtra(EXTRA_TEXT).orEmpty(),
                    imagePath = safeImagePath,
                    sourcePackage = sourcePkg,
                    preferredSide = runCatching {
                        PortalSide.valueOf(intent.getStringExtra(EXTRA_SIDE) ?: PortalSide.RIGHT.name)
                    }.getOrDefault(PortalSide.RIGHT),
                    touchX = intent.getFloatExtra(EXTRA_TOUCH_X, -1f),
                    touchY = intent.getFloatExtra(EXTRA_TOUCH_Y, -1f),
                    contentLeft = intent.getIntExtra(EXTRA_CONTENT_LEFT, -1),
                    contentTop = intent.getIntExtra(EXTRA_CONTENT_TOP, -1),
                    contentRight = intent.getIntExtra(EXTRA_CONTENT_RIGHT, -1),
                    contentBottom = intent.getIntExtra(EXTRA_CONTENT_BOTTOM, -1),
                    requireCharge = intent.getBooleanExtra(EXTRA_REQUIRE_CHARGE, false),
                    anchorCharOffset = intent.getIntExtra(EXTRA_ANCHOR_OFFSET, -1),
                    anchorParagraphRatio = intent.getFloatExtra(EXTRA_ANCHOR_RATIO, -1f)
                )
                controller.showPortal(payload)
            }

            ACTION_CAPTURE_SCREEN -> {
                // Root screen capture must never be triggered by unauthenticated external Intents.
                val token = intent.getStringExtra(EXTRA_INTERNAL_TOKEN)
                if (token != INTERNAL_PROCESS_TOKEN) {
                    DiagnosticLogger.w("PortalOverlayService", "ACTION_CAPTURE_SCREEN rejected without valid internal token")
                } else {
                    controller.triggerScreenCapture(
                        runCatching {
                            PortalSide.valueOf(intent.getStringExtra(EXTRA_SIDE) ?: PortalSide.RIGHT.name)
                        }.getOrDefault(PortalSide.RIGHT)
                    )
                }
            }

            ACTION_UPGRADE_PORTAL -> {
                val sourcePkg = intent.getStringExtra(EXTRA_SOURCE_PKG).orEmpty()
                val rawImagePath = intent.getStringExtra(EXTRA_IMAGE_PATH)
                val safeImagePath = rawImagePath?.takeIf {
                    com.hyperhalo.core.PortalBridgeProvider.isAllowedImagePath(applicationContext, it)
                }
                if (!safeImagePath.isNullOrBlank()) {
                    val type = runCatching {
                        PayloadType.valueOf(intent.getStringExtra(EXTRA_TYPE) ?: PayloadType.LIVE_PHOTO.name)
                    }.getOrDefault(PayloadType.LIVE_PHOTO)
                    val touchX = intent.getFloatExtra(EXTRA_TOUCH_X, -1f)
                    val touchY = intent.getFloatExtra(EXTRA_TOUCH_Y, -1f)
                    controller.upgradeActivePayload(sourcePkg, touchX, touchY, type, safeImagePath)
                }
            }

            ACTION_CLOSE_PORTAL -> controller.dismissOverlay()
        }
        stopSelf(startId)
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_OPEN_PORTAL = "com.hyperhalo.action.OPEN_PORTAL"
        const val ACTION_UPGRADE_PORTAL = "com.hyperhalo.action.UPGRADE_PORTAL"
        const val ACTION_CLOSE_PORTAL = "com.hyperhalo.action.CLOSE_PORTAL"
        const val ACTION_CAPTURE_SCREEN = "com.hyperhalo.action.CAPTURE_SCREEN"

        const val ANCHOR_OFFSET_UPGRADE_ONLY = Int.MAX_VALUE

        const val EXTRA_TYPE = "extra_type"
        const val EXTRA_TEXT = "extra_text"
        const val EXTRA_IMAGE_PATH = "extra_image_path"
        const val EXTRA_SOURCE_PKG = "extra_source_pkg"
        const val EXTRA_SIDE = "extra_side"
        const val EXTRA_TOUCH_X = "extra_touch_x"
        const val EXTRA_TOUCH_Y = "extra_touch_y"
        const val EXTRA_CONTENT_LEFT = "extra_content_left"
        const val EXTRA_CONTENT_TOP = "extra_content_top"
        const val EXTRA_CONTENT_RIGHT = "extra_content_right"
        const val EXTRA_CONTENT_BOTTOM = "extra_content_bottom"
        const val EXTRA_REQUIRE_CHARGE = "extra_require_charge"
        const val EXTRA_ANCHOR_OFFSET = "extra_anchor_offset"
        const val EXTRA_ANCHOR_RATIO = "extra_anchor_ratio"
        private const val EXTRA_INTERNAL_TOKEN = "extra_internal_token"
        private val INTERNAL_PROCESS_TOKEN: String = java.util.UUID.randomUUID().toString()

        private val mainHandler = Handler(Looper.getMainLooper())

        fun openFromBridge(
            context: Context,
            payload: PortalPayload,
            overrideSide: PortalSide? = null,
            forceSmartHold: Boolean = false
        ) {
            val appCtx = context.applicationContext ?: context
            mainHandler.post {
                PortalOverlayController.getInstance(appCtx).showPortal(payload, overrideSide, forceSmartHold)
            }
        }

        fun triggerCapture(context: Context, side: PortalSide = PortalSide.RIGHT) {
            val appCtx = context.applicationContext ?: context
            mainHandler.post {
                PortalOverlayController.getInstance(appCtx).triggerScreenCapture(side)
            }
        }

        fun notifyNativeSidebarShown(
            context: Context,
            rect: NativeSidebarGeometry.ScreenRect,
            exact: Boolean = false,
            topAppPackage: String = "",
            wmsNarrow: Boolean = false
        ) {
            val appCtx = context.applicationContext ?: context
            mainHandler.post {
                PortalOverlayController.getInstance(appCtx)
                    .onNativeSidebarShownFromBridge(rect, exact, topAppPackage, wmsNarrow)
            }
        }

        fun notifyNativeSidebarHidden(context: Context) {
            val appCtx = context.applicationContext ?: context
            mainHandler.post {
                PortalOverlayController.getInstance(appCtx).onNativeSidebarHiddenFromBridge()
            }
        }

        fun openTransferStationFromBridge(context: Context) {
            val appCtx = context.applicationContext ?: context
            mainHandler.post {
                PortalOverlayController.getInstance(appCtx).onOpenTransferStationFromTriggerTap()
            }
        }

        fun appendCollectItemFromBridge(context: Context, payload: PortalPayload) {
            val appCtx = context.applicationContext ?: context
            mainHandler.post {
                PortalOverlayController.getInstance(appCtx).onCollectItemFromBridge(payload)
            }
        }

        fun startGestureBarChargeFromBridge(context: Context, durationMs: Long) {
            val appCtx = context.applicationContext ?: context
            mainHandler.post {
                PortalOverlayController.getInstance(appCtx).startGestureBarEdgeTransition(durationMs)
            }
        }

        fun cancelGestureBarChargeFromBridge(context: Context) {
            val appCtx = context.applicationContext ?: context
            mainHandler.post {
                PortalOverlayController.getInstance(appCtx).cancelGestureBarEdgeTransition(animate = true)
            }
        }

        fun openScreenCaptureFromBridge(
            context: Context,
            imagePath: String?,
            sourcePkg: String,
            captured: Boolean
        ) {
            val appCtx = context.applicationContext ?: context
            mainHandler.post {
                PortalOverlayController.getInstance(appCtx)
                    .openGestureBarScreenCapture(imagePath, sourcePkg, captured)
            }
        }

        fun triggerBarometerDirectCaptureFromBridge(
            context: Context,
            sourcePkg: String,
            touchX: Float,
            touchY: Float
        ) {
            val appCtx = context.applicationContext ?: context
            mainHandler.post {
                PortalOverlayController.getInstance(appCtx)
                    .triggerBarometerDirectCapture(sourcePkg, touchX, touchY)
            }
        }

        fun updateBarometerPressFeedbackFromBridge(
            context: Context,
            progress: Float,
            touchX: Float,
            touchY: Float,
            generation: Int = 0,
            isRepress: Boolean = false
        ) {
            val appCtx = context.applicationContext ?: context
            mainHandler.post {
                PortalOverlayController.getInstance(appCtx)
                    .updateBarometerPressFeedback(
                        progress = progress,
                        touchX = touchX,
                        touchY = touchY,
                        generation = generation,
                        isRepress = isRepress
                    )
            }
        }

        fun cancelBarometerPressFeedbackFromBridge(
            context: Context,
            generation: Int = -1,
            animate: Boolean = true
        ) {
            val appCtx = context.applicationContext ?: context
            mainHandler.post {
                PortalOverlayController.getInstance(appCtx)
                    .cancelBarometerPressFeedback(generation = generation, animate = animate)
            }
        }

        fun notifyBarometerDirectCaptureMissFromBridge(
            context: Context,
            sourcePkg: String,
            touchX: Float = -1f,
            touchY: Float = -1f
        ) {
            val appCtx = context.applicationContext ?: context
            mainHandler.post {
                PortalOverlayController.getInstance(appCtx)
                    .onBarometerDirectCaptureMiss(sourcePkg = sourcePkg, touchX = touchX, touchY = touchY)
            }
        }

        fun openDemo(
            context: Context,
            sampleText: String,
            side: PortalSide = PortalSide.RIGHT,
            touchX: Float = -1f,
            touchY: Float = -1f,
            overrideSide: PortalSide? = null,
            forceSmartHold: Boolean = false
        ) {
            openFromBridge(
                context,
                PortalPayload(
                    type = PayloadType.TEXT,
                    text = sampleText,
                    sourcePackage = context.packageName,
                    preferredSide = side,
                    touchX = touchX,
                    touchY = touchY
                ),
                overrideSide = overrideSide,
                forceSmartHold = forceSmartHold
            )
        }
    }
}
