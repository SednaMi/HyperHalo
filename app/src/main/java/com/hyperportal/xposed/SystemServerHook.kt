package com.hyperportal.xposed

import android.app.ActivityOptions
import android.content.Intent
import com.hyperportal.core.HyperFreeformLauncher
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * Hooks inside system_server ("android"):
 * Intercepts Intents stamped with EXTRA_HYPER_PORTAL_FREEFORM and upgrades their
 * ActivityOptions to HyperOS native freeform windowing mode while bypassing BAL.
 */
object SystemServerHook {

    private const val TAG = "HyperPortal.SystemServer"
    private const val WINDOWING_MODE_FREEFORM = 5

    fun install(lpparam: XC_LoadPackage.LoadPackageParam) {
        runCatching {
            val starterClass = XposedHelpers.findClass(
                "com.android.server.wm.ActivityStarter",
                lpparam.classLoader
            )
            XposedBridge.hookAllMethods(starterClass, "executeRequest", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val request = param.args.firstOrNull() ?: return
                    val intent = XposedHelpers.getObjectField(request, "intent") as? Intent ?: return
                    if (!intent.getBooleanExtra(HyperFreeformLauncher.EXTRA_HYPER_PORTAL_FREEFORM, false)) {
                        return
                    }
                    // Strip our private flag before passing to target app
                    intent.removeExtra(HyperFreeformLauncher.EXTRA_HYPER_PORTAL_FREEFORM)

                    // Ensure ActivityOptions enforces freeform windowing mode inside system_server
                    val safeOptions = XposedHelpers.getObjectField(request, "activityOptions")
                    val options = if (safeOptions != null) {
                        runCatching {
                            XposedHelpers.callMethod(safeOptions, "getOriginalOptions") as? ActivityOptions
                        }.getOrNull()
                    } else {
                        null
                    } ?: ActivityOptions.makeBasic()

                    runCatching {
                        val setMode = ActivityOptions::class.java.getMethod(
                            "setLaunchWindowingMode",
                            Int::class.javaPrimitiveType
                        )
                        setMode.invoke(options, WINDOWING_MODE_FREEFORM)
                    }

                    // Mark request as allowed to launch from background (HyperPortal overlay)
                    runCatching {
                        XposedHelpers.setBooleanField(request, "allowPendingRemoteAnimationRegistryLookup", true)
                    }
                }
            })
            XposedBridge.log("$TAG: ActivityStarter freeform hook installed")
        }.onFailure {
            XposedBridge.log("$TAG: hook failed (HyperOS version mismatch?): ${it.message}")
        }
    }
}
