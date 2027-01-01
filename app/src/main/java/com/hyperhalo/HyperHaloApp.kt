package com.hyperhalo

import android.app.Application
import android.app.NotificationManager
import com.hyperhalo.core.FxRateCache
import com.hyperhalo.core.HyperFreeformLauncher
import com.hyperhalo.core.HyperMaterialHelper
import com.hyperhalo.core.PortalPrefs
import com.hyperhalo.core.TransferStationStore
import com.hyperhalo.overlay.PortalOverlayController
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class HyperHaloApp : Application() {
    override fun onCreate() {
        super.onCreate()
        PortalPrefs.init(this)
        TransferStationStore.init(this)
        HyperFreeformLauncher.scheduleStartupTempMediaSweep(this)
        HyperFreeformLauncher.ensureMiuiBackgroundPopupAllowedAsync(this)
        if (!TransferStationStore.isEmpty()) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (!TransferStationStore.isEmpty()) {
                    PortalOverlayController.getInstance(this)
                }
            }
        }
        HyperMaterialHelper.init(this)
        Thread({ FxRateCache.init(this) }, "HyperHalo-FxWarmup").apply {
            isDaemon = true
            start()
        }
        XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
            override fun onServiceBind(service: XposedService) {
                _xposedService.value = service
                PortalPrefs.attachXposedService(service)
            }

            override fun onServiceDied(service: XposedService) {
                if (_xposedService.value === service) {
                    _xposedService.value = null
                    PortalPrefs.detachXposedService()
                }
            }
        })
        val cleanupPrefs = getSharedPreferences("hyper_halo_internal_flags", MODE_PRIVATE)
        if (!cleanupPrefs.getBoolean("legacy_overlay_notif_cleaned_v1", false)) {
            runCatching {
                val nm = getSystemService(NotificationManager::class.java)
                nm?.cancel(4096)
                nm?.deleteNotificationChannel("hyper_halo_overlay")
            }
            cleanupPrefs.edit().putBoolean("legacy_overlay_notif_cleaned_v1", true).apply()
        }
    }

    companion object {
        private val _xposedService = MutableStateFlow<XposedService?>(null)
        val xposedService: StateFlow<XposedService?> = _xposedService.asStateFlow()

        fun isModuleActivated(): Boolean = _xposedService.value != null
    }
}
