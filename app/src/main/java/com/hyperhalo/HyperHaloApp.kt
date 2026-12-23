package com.hyperhalo

import android.app.Application
import android.app.NotificationManager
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
        if (!TransferStationStore.isEmpty()) {
            PortalOverlayController.getInstance(this)
        }
        HyperMaterialHelper.init(this)
        XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
            override fun onServiceBind(service: XposedService) {
                _xposedService.value = service
                PortalPrefs.attachXposedService(service)
            }

            override fun onServiceDied(service: XposedService) {
                if (_xposedService.value === service) {
                    _xposedService.value = null
                }
            }
        })
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.cancel(4096)
            nm?.deleteNotificationChannel("hyper_halo_overlay")
        }
    }

    companion object {
        private val _xposedService = MutableStateFlow<XposedService?>(null)
        val xposedService: StateFlow<XposedService?> = _xposedService.asStateFlow()

        fun isModuleActivated(): Boolean = _xposedService.value != null
    }
}
