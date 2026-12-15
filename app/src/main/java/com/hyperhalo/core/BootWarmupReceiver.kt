package com.hyperhalo.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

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
        PortalPrefs.init(appCtx)
        HyperMaterialHelper.init(appCtx)
    }
}
