package com.hyperhalo.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.hyperhalo.overlay.PortalOverlayController
import com.hyperhalo.xposed.SystemServerHook

/**
 * Warms up HyperLight SFG client registration after device boot or package replacement.
 */
class BootWarmupReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        val appCtx = context.applicationContext ?: context
        val pendingResult = goAsync()
        Thread({
            try {
                PortalPrefs.init(appCtx)
                runCatching {
                    appCtx.sendBroadcast(
                        Intent(SystemServerHook.ACTION_CAPTURE_PREFS).apply {
                            setPackage(appCtx.packageName)
                            putExtra(
                                SystemServerHook.KEY_GESTURE_BAR_CAPTURE,
                                PortalPrefs.settings.value.gestureBarScreenCapture
                            )
                            putExtra(
                                SystemServerHook.KEY_BAROMETER_PRESS_CAPTURE,
                                PortalPrefs.settings.value.barometerPressScreenCapture
                            )
                            putExtra(
                                SystemServerHook.KEY_BAROMETER_THRESHOLD_HPA,
                                PortalPrefs.settings.value.barometerPressThresholdHpa
                            )
                            putExtra(
                                SystemServerHook.KEY_BAROMETER_ACTION_MODE,
                                PortalPrefs.settings.value.barometerPressActionMode
                            )
                        }
                    )
                }
                TransferStationStore.init(appCtx)
                if (!TransferStationStore.isEmpty()) {
                    Handler(Looper.getMainLooper()).post {
                        runCatching { PortalOverlayController.getInstance(appCtx) }
                    }
                }
                HyperMaterialHelper.init(appCtx)
                if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                    HyperMaterialHelper.refreshSfgSnapshot(appCtx)
                }
            } catch (t: Throwable) {
                DiagnosticLogger.w("BootWarmup", "warmup failed: ${t.message}")
            } finally {
                runCatching { pendingResult.finish() }
            }
        }, "HyperHalo-BootWarmup").apply {
            isDaemon = true
            start()
        }
    }
}
