package com.hyperportal.xposed

import com.hyperportal.core.PortalContentFilter
import com.hyperportal.core.PortalPrefs
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

/**
 * Modern libxposed API 102 module entry point.
 * Registered via META-INF/xposed/java_init.list.
 */
class HyperPortalEntry : XposedModule() {

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        SystemServerHook.install(this, param.classLoader)
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (!param.isFirstPackage) return
        if (param.packageName == "com.hyperportal") return

        val prefs = runCatching { getRemotePreferences(PortalPrefs.PREFS_NAME) }.getOrNull()
        if (prefs != null && !prefs.getBoolean("module_enabled", true)) return

        val blacklist = prefs?.getStringSet("blacklisted_packages", PortalContentFilter.DEFAULT_BLACKLIST)
            ?: PortalContentFilter.DEFAULT_BLACKLIST
        if (param.packageName in blacklist) return

        if (param.packageName == "com.miui.contentextension") {
            if (prefs?.getBoolean("hook_content_extension", true) != false) {
                MiuiContentExtensionHook.install(this, param.packageName, param.classLoader, prefs)
            }
            return
        }

        ContentCaptureHook.install(this, param.packageName, param.classLoader, prefs)
    }
}
