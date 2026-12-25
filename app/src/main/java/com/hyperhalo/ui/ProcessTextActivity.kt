package com.hyperhalo.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.hyperhalo.core.PayloadType
import com.hyperhalo.core.PortalPayload
import com.hyperhalo.core.PortalPrefs
import com.hyperhalo.core.PortalSide
import com.hyperhalo.overlay.PortalOverlayService

/**
 * Handles Android system text-selection menu ("任意门" via ACTION_PROCESS_TEXT).
 * Allows lifting any selectable text directly into HyperHalo without long-press conflicts.
 */
class ProcessTextActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PortalPrefs.init(applicationContext)

        if (intent?.action == Intent.ACTION_PROCESS_TEXT) {
            val selectedText = runCatching {
                intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)
                    ?.toString()
                    ?.trim()
                    ?.take(8192)
                    .orEmpty()
            }.getOrDefault("")

            if (selectedText.isNotBlank()) {
                val settings = PortalPrefs.settings.value
                val callerPkg = callingPackage
                    ?: runCatching { referrer?.takeIf { it.scheme == "android-app" }?.host }.getOrNull()
                    ?: ""
                if (settings.moduleEnabled && (callerPkg.isBlank() || callerPkg !in settings.blacklistedPackages)) {
                    val side = when (settings.defaultDockSide) {
                        "LEFT" -> PortalSide.LEFT
                        else -> PortalSide.RIGHT
                    }
                    PortalOverlayService.openFromBridge(
                        applicationContext,
                        PortalPayload(
                            type = PayloadType.TEXT,
                            text = selectedText,
                            sourcePackage = callerPkg,
                            preferredSide = side
                        )
                    )
                }
            }
        }

        finish()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
