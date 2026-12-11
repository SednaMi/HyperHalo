package com.hyperportal.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.hyperportal.core.PayloadType
import com.hyperportal.core.PortalPayload
import com.hyperportal.core.PortalPrefs
import com.hyperportal.core.PortalSide
import com.hyperportal.overlay.PortalOverlayService

/**
 * Handles Android system text-selection menu ("任意门" via ACTION_PROCESS_TEXT).
 * Allows lifting any selectable text directly into HyperPortal without long-press conflicts.
 */
class ProcessTextActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PortalPrefs.init(applicationContext)

        val selectedText = intent?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)
            ?.toString()
            ?.trim()
            .orEmpty()

        if (selectedText.isNotBlank()) {
            val side = when (PortalPrefs.settings.value.defaultDockSide) {
                "LEFT" -> PortalSide.LEFT
                else -> PortalSide.RIGHT
            }
            PortalOverlayService.openFromBridge(
                applicationContext,
                PortalPayload(
                    type = PayloadType.TEXT,
                    text = selectedText,
                    sourcePackage = callingPackage ?: packageName,
                    preferredSide = side
                )
            )
        }

        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
