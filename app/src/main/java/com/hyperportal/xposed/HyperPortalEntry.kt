package com.hyperportal.xposed

import com.hyperportal.core.PortalContentFilter
import com.hyperportal.core.PortalPrefs
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

class HyperPortalEntry : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        when (lpparam.packageName) {
            "com.hyperportal" -> hookSelfActivation(lpparam)
            "android" -> SystemServerHook.install(lpparam)
            else -> {
                val prefs = XSharedPreferences("com.hyperportal", PortalPrefs.PREFS_NAME).apply {
                    makeWorldReadable()
                    reload()
                }
                if (!prefs.getBoolean("module_enabled", true)) return
                val blacklist = prefs.getStringSet("blacklisted_packages", PortalContentFilter.DEFAULT_BLACKLIST)
                    ?: PortalContentFilter.DEFAULT_BLACKLIST
                if (lpparam.packageName in blacklist) return

                if (lpparam.packageName == "com.miui.contentextension") {
                    if (prefs.getBoolean("hook_content_extension", true)) {
                        MiuiContentExtensionHook.install(lpparam, prefs)
                    }
                    return
                }

                ContentCaptureHook.install(lpparam, prefs)
            }
        }
    }

    private fun hookSelfActivation(lpparam: XC_LoadPackage.LoadPackageParam) {
        runCatching {
            XposedHelpers.findAndHookMethod(
                "com.hyperportal.HyperPortalApp\$Companion",
                lpparam.classLoader,
                "isModuleActivated",
                XC_MethodReplacement.returnConstant(true)
            )
        }.onFailure {
            XposedBridge.log("HyperPortal: failed to hook self activation: ${it.message}")
        }
    }
}
