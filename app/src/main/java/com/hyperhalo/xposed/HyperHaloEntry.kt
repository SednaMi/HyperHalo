package com.hyperhalo.xposed

import com.hyperhalo.core.PortalContentFilter
import com.hyperhalo.core.PortalPrefs
import com.hyperhalo.core.ProcessFilter
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

/**
 * Modern libxposed API 102 module entry point.
 * Registered via META-INF/xposed/java_init.list.
 */
class HyperHaloEntry : XposedModule() {

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        runCatching {
            SystemServerHook.install(this, param.classLoader)
        }.onFailure { err ->
            XposedReflect.logWarn(this, "HyperHalo.Entry", "onSystemServerStarting failed: ${err.message}")
        }
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        runCatching {
            if (!param.isFirstPackage) return@runCatching
            val processName = ProcessFilter.currentProcessName()
            if (!ProcessFilter.shouldHookProcess(param.packageName, processName)) {
                return@runCatching
            }

            val prefs = runCatching { getRemotePreferences(PortalPrefs.PREFS_NAME) }.getOrNull()
            val enabled = runCatching { prefs?.getBoolean("module_enabled", true) ?: true }.getOrDefault(true)
            if (!enabled) return@runCatching

            val blacklist = runCatching {
                prefs?.getStringSet("blacklisted_packages", PortalContentFilter.DEFAULT_BLACKLIST)
            }.getOrNull() ?: PortalContentFilter.DEFAULT_BLACKLIST
            if (param.packageName in blacklist) return@runCatching

            if (param.packageName == "com.miui.contentextension") {
                val hookContentExt = runCatching {
                    prefs?.getBoolean("hook_content_extension", true) != false
                }.getOrDefault(true)
                if (hookContentExt) {
                    MiuiContentExtensionHook.install(this, param.packageName, param.classLoader, prefs)
                }
                return@runCatching
            }

            if (param.packageName == com.hyperhalo.core.NativeSidebarGeometry.SECURITY_CENTER_PKG) {
                SecurityCenterSidebarHook.install(this, param.classLoader)
                return@runCatching
            }

            if (param.packageName == "com.tencent.mobileqq" || param.packageName == "com.tencent.tim") {
                val allowQqHook = runCatching {
                    prefs?.getBoolean("qq_in_process_hook_enabled", false) == true
                }.getOrDefault(false)
                if (!allowQqHook) return@runCatching
            }

            if (param.packageName == "com.tencent.mm") {
                WeChatScanHook.install(this, param.packageName)
            }

            ContentCaptureHook.install(this, param.packageName, param.classLoader, prefs)
        }.onFailure { err ->
            XposedReflect.logWarn(
                this,
                "HyperHalo.Entry",
                "onPackageReady(${param.packageName}) failed: ${err.message}"
            )
        }
    }
}
