package com.hyperportal.overlay

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import com.hyperportal.core.PayloadType
import com.hyperportal.core.PortalPayload
import com.hyperportal.core.PortalSide

/**
 * Compatibility service shim + public entrypoints for overlay portal operations.
 * All overlay windows are managed in-process by PortalOverlayController with zero persistent notification.
 */
class PortalOverlayService : Service() {

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val controller = PortalOverlayController.getInstance(applicationContext)
        when (intent?.action) {
            ACTION_OPEN_PORTAL -> {
                val payload = PortalPayload(
                    type = runCatching {
                        PayloadType.valueOf(intent.getStringExtra(EXTRA_TYPE) ?: PayloadType.TEXT.name)
                    }.getOrDefault(PayloadType.TEXT),
                    text = intent.getStringExtra(EXTRA_TEXT).orEmpty(),
                    imagePath = intent.getStringExtra(EXTRA_IMAGE_PATH),
                    sourcePackage = intent.getStringExtra(EXTRA_SOURCE_PKG).orEmpty(),
                    preferredSide = runCatching {
                        PortalSide.valueOf(intent.getStringExtra(EXTRA_SIDE) ?: PortalSide.RIGHT.name)
                    }.getOrDefault(PortalSide.RIGHT),
                    touchX = intent.getFloatExtra(EXTRA_TOUCH_X, -1f),
                    touchY = intent.getFloatExtra(EXTRA_TOUCH_Y, -1f),
                    contentLeft = intent.getIntExtra(EXTRA_CONTENT_LEFT, -1),
                    contentTop = intent.getIntExtra(EXTRA_CONTENT_TOP, -1),
                    contentRight = intent.getIntExtra(EXTRA_CONTENT_RIGHT, -1),
                    contentBottom = intent.getIntExtra(EXTRA_CONTENT_BOTTOM, -1),
                    requireCharge = intent.getBooleanExtra(EXTRA_REQUIRE_CHARGE, false)
                )
                controller.showPortal(payload)
            }

            ACTION_CAPTURE_SCREEN -> controller.triggerScreenCapture(
                runCatching {
                    PortalSide.valueOf(intent.getStringExtra(EXTRA_SIDE) ?: PortalSide.RIGHT.name)
                }.getOrDefault(PortalSide.RIGHT)
            )

            ACTION_SYNC_HANDLES -> controller.refreshEdgeHandles()
            ACTION_CLOSE_PORTAL -> controller.dismissOverlay()
        }
        stopSelf(startId)
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_OPEN_PORTAL = "com.hyperportal.action.OPEN_PORTAL"
        const val ACTION_CLOSE_PORTAL = "com.hyperportal.action.CLOSE_PORTAL"
        const val ACTION_CAPTURE_SCREEN = "com.hyperportal.action.CAPTURE_SCREEN"
        const val ACTION_SYNC_HANDLES = "com.hyperportal.action.SYNC_HANDLES"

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

        private val mainHandler = Handler(Looper.getMainLooper())

        fun openFromBridge(
            context: Context,
            payload: PortalPayload,
            overrideSide: PortalSide? = null,
            forceSmartHold: Boolean = false
        ) {
            val controller = PortalOverlayController.getInstance(context)
            mainHandler.post { controller.showPortal(payload, overrideSide, forceSmartHold) }
        }

        fun syncEdgeHandle(context: Context) {
            if (!Settings.canDrawOverlays(context)) return
            val controller = PortalOverlayController.getInstance(context)
            mainHandler.post { controller.refreshEdgeHandles() }
        }

        fun triggerCapture(context: Context, side: PortalSide = PortalSide.RIGHT) {
            val controller = PortalOverlayController.getInstance(context)
            mainHandler.post { controller.triggerScreenCapture(side) }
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
