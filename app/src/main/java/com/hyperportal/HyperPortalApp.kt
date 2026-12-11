package com.hyperportal

import android.app.Application
import com.hyperportal.core.PortalPrefs

class HyperPortalApp : Application() {
    override fun onCreate() {
        super.onCreate()
        PortalPrefs.init(this)
    }

    companion object {
        /** Hooked by LSPosed inside this module's own process to return true when active. */
        fun isModuleActivated(): Boolean = false
    }
}
