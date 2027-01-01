package com.hyperhalo.core

import android.app.Application
import android.os.Build
import java.io.File

/**
 * Filters out child processes (e.g. :push, :miniapp, :sandboxed_process, :tool)
 * and irrelevant background/system processes so HyperHalo only hooks UI main processes
 * (plus com.miui.contentextension).
 */
object ProcessFilter {

    private val HYPER_HALO_PKGS = setOf("io.github.sednami.hyperhalo", "com.hyperhalo")
    private const val MIUI_CONTENT_EXT_PKG = "com.miui.contentextension"
    private const val MIUI_SECURITY_CENTER_PKG = "com.miui.securitycenter"
    private const val MIUI_SECURITY_CENTER_UI_PROC = "com.miui.securitycenter:ui"
    private val ZERO_HOOK_PKGS = setOf("com.tencent.mobileqq", "com.tencent.tim")

    private val IRRELEVANT_PACKAGE_PREFIXES = listOf(
        "com.android.providers.",
        "com.google.android.providers.",
        "com.xiaomi.xmsf",
        "com.miui.daemon",
        "com.miui.analytics",
        "com.miui.powerkeeper",
        "com.qualcomm.",
        "com.qti."
    )

    private val IRRELEVANT_EXACT_PACKAGES = setOf(
        "com.google.android.gms",
        "com.google.android.gsf",
        "com.android.se",
        "com.android.phone",
        "com.android.bluetooth",
        "com.android.nfc",
        "com.android.shell",
        "com.xiaomi.finddevice",
        "com.xiaomi.account"
    )

    fun currentProcessName(): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val name = runCatching { Application.getProcessName() }.getOrNull()
            if (!name.isNullOrBlank()) return name.trim()
        }
        return runCatching {
            File("/proc/self/cmdline").readText(Charsets.UTF_8)
                .substringBefore('\u0000')
                .trim()
                .takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    /**
     * Returns true only when [packageName] running in [processName] should receive Xposed hooks.
     */
    fun shouldHookProcess(packageName: String, processName: String?): Boolean {
        val pkg = packageName.trim()
        if (pkg.isEmpty() || pkg in HYPER_HALO_PKGS) return false

        // Always allow Xiaomi Taplus / ContentExtension service process and system_server
        if (pkg == MIUI_CONTENT_EXT_PKG) return true
        if (pkg == "android" && processName?.trim() == "system_server") return true

        if (isIrrelevantPackage(pkg)) return false
        // QQ/TIM run 100% zero-hook (Taplus + external cache matching + region GIF + system share)
        // to eliminate risk-control login kicks even if still checked in LSPosed scope.
        if (pkg in ZERO_HOOK_PKGS) return false

        val proc = processName?.trim().orEmpty()
        if (proc.isEmpty()) return true

        // Strictly skip child processes (:push, :miniapp, :sandboxed_process, :wxa_container, etc.)
        // except com.miui.securitycenter:ui which hosts HyperOS 4's native sidebar windows.
        if (pkg == MIUI_SECURITY_CENTER_PKG && proc == MIUI_SECURITY_CENTER_UI_PROC) {
            return true
        }
        return proc == pkg && !proc.contains(':')
    }

    fun isIrrelevantPackage(packageName: String): Boolean {
        if (packageName in IRRELEVANT_EXACT_PACKAGES) return true
        return IRRELEVANT_PACKAGE_PREFIXES.any { packageName.startsWith(it) }
    }
}
