package com.hyperhalo.core

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.hyperhalo.BuildConfig
import com.hyperhalo.xposed.SystemServerHook

/**
 * Displays native HyperOS system Toasts reliably even when HyperHalo has no foreground Activity.
 * Prefers direct system-rendered text Toast when POST_NOTIFICATIONS is enabled, and falls back
 * to the LSPosed system_server broadcast hook when notifications are disabled.
 */
object SystemToastHelper {

    private const val TAG = "HyperHalo.Toast"
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var activeToast: Toast? = null

    fun show(context: Context, message: String, duration: Int = Toast.LENGTH_SHORT) {
        val clean = message.trim()
        if (clean.isEmpty()) return
        val appCtx = context.applicationContext ?: context
        val dispatch = Runnable {
            runCatching { activeToast?.cancel() }
            activeToast = null

            val hasPostNotifPerm = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                appCtx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            val canShowDirectToast = hasPostNotifPerm && runCatching {
                appCtx.getSystemService(NotificationManager::class.java)
                    ?.areNotificationsEnabled() == true
            }.getOrDefault(false)

            if (canShowDirectToast) {
                val shown = runCatching {
                    val toast = Toast.makeText(appCtx, clean, duration)
                    activeToast = toast
                    toast.show()
                    if (BuildConfig.DEBUG) Log.i(TAG, "direct text toast shown")
                    true
                }.getOrDefault(false)
                if (shown) return@Runnable
            }

            // Broadcast is harmless when the hook is absent (nobody receives it), so do not gate on
            // isModuleActivated(): that flag can be stale/false right after process start.
            val sent = runCatching {
                val intent = Intent(SystemServerHook.ACTION_SYSTEM_TOAST).apply {
                    setPackage(appCtx.packageName)
                    putExtra("message", clean)
                    putExtra("duration", duration)
                }
                appCtx.sendBroadcast(intent)
                if (BuildConfig.DEBUG) Log.i(TAG, "system_server toast broadcast sent")
                true
            }.getOrDefault(false)
            if (sent && com.hyperhalo.HyperHaloApp.isModuleActivated()) return@Runnable

            runCatching {
                val toast = Toast.makeText(appCtx, clean, duration)
                activeToast = toast
                toast.show()
                if (BuildConfig.DEBUG) Log.i(TAG, "fallback text toast shown")
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            dispatch.run()
        } else {
            mainHandler.post(dispatch)
        }
    }
}
