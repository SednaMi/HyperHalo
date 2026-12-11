package com.hyperportal.core

import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.WindowManager
import com.hyperportal.BuildConfig

/**
 * Integrates Android 12+ public Window.setBackgroundBlurRadius() hardware blur
 * with HyperLight SFG API (`content://com.kiminonawa.HyperLight.provider.softglass`).
 */
object HyperMaterialHelper {

    private const val TAG = "HyperMaterialHelper"
    private val HYPERLIGHT_SFG_URI = Uri.parse("content://com.kiminonawa.HyperLight.provider.softglass")
    private const val SNAPSHOT_TTL_MS = 5000L

    data class SfgSnapshot(
        val active: Boolean = false,
        val glassBlurPercent: Int = 35,
        val backgroundBlurPercent: Int = 25,
        val sidebarBrightness: Float = 0.0f,
        val shadeBlendColor: Int = 0
    )

    @Volatile
    private var cachedSnapshot: SfgSnapshot = SfgSnapshot()

    @Volatile
    private var lastFetchMs: Long = 0L

    fun getSfgSnapshot(context: Context): SfgSnapshot {
        val now = SystemClock.uptimeMillis()
        if (now - lastFetchMs < SNAPSHOT_TTL_MS && lastFetchMs > 0L) {
            return cachedSnapshot
        }
        val fetched = runCatching {
            val extras = Bundle().apply {
                putString("client_package", context.packageName)
                putString("client_name", "HyperPortal")
                putString("client_version", BuildConfig.VERSION_NAME)
                putBoolean("include_json", false)
            }
            val res = context.contentResolver.call(
                HYPERLIGHT_SFG_URI,
                "get_snapshot",
                null,
                extras
            ) ?: return@runCatching SfgSnapshot()

            val softGlass = res.getBoolean("soft_glass_enabled", false)
            val materialActive = res.getBoolean("material_active", false)
            val glassPercent = res.getInt("glass_blur_percent", 35)
            val bgPercent = res.getInt("background_blur_percent", 25)
            val shadeColor = res.getInt("shade_blend_bionics_color", 0)
            val sceneBundle = res.getBundle("scene_brightness")
            val sidebarBright = sceneBundle?.getFloat("bgBrightnessSidebar", 0f) ?: 0f

            SfgSnapshot(
                active = softGlass || materialActive,
                glassBlurPercent = glassPercent,
                backgroundBlurPercent = bgPercent,
                sidebarBrightness = sidebarBright,
                shadeBlendColor = shadeColor
            )
        }.onFailure { err ->
            Log.d(TAG, "HyperLight SFG unavailable: ${err.message}")
        }.getOrDefault(SfgSnapshot())

        cachedSnapshot = fetched
        lastFetchMs = now
        return fetched
    }

    fun applyWindowGlassBlur(
        context: Context,
        window: Window,
        cornerRadiusPx: Float,
        isDark: Boolean
    ): Int {
        val sfg = getSfgSnapshot(context)
        val blurRadius = if (sfg.active) {
            (sfg.glassBlurPercent * 3.0f).toInt().coerceIn(72, 160)
        } else {
            105
        }

        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)

        val density = context.resources.displayMetrics.density
        val strokeWidth = (1f * density).toInt().coerceAtLeast(1)
        val bgColor = Color.parseColor(if (isDark) "#661C2029" else "#80F4F7FC")
        val strokeColor = Color.parseColor(if (isDark) "#4DFFFFFF" else "#E0FFFFFF")

        val glassDrawable = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = cornerRadiusPx
            setStroke(strokeWidth, strokeColor)
        }
        window.setBackgroundDrawable(glassDrawable)
        window.decorView.clipToOutline = true
        window.decorView.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                window.setBackgroundBlurRadius(blurRadius)
            }
        }

        val crossBlur = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                context.getSystemService(WindowManager::class.java)?.isCrossWindowBlurEnabled == true
            }.getOrDefault(false)
        } else {
            false
        }

        Log.i(TAG, "applyWindowGlassBlur: radius=$blurRadius sfg=${sfg.active} crossBlur=$crossBlur")
        return blurRadius
    }
}
