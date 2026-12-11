package com.hyperportal

import android.app.Application
import android.app.NotificationManager
import android.provider.Settings
import com.hyperportal.core.PortalPrefs
import com.hyperportal.overlay.PortalOverlayService

class HyperPortalApp : Application() {
    override fun onCreate() {
        super.onCreate()
        PortalPrefs.init(this)
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.cancel(4096)
            nm?.deleteNotificationChannel("hyper_portal_overlay")
        }
        if (PortalPrefs.settings.value.showEdgeHandle && Settings.canDrawOverlays(this)) {
            PortalOverlayService.syncEdgeHandle(this)
        }
    }

    companion object {
        /** Hooked by LSPosed inside this module's own process to return true when active. */
        fun isModuleActivated(): Boolean = false
    }
}
