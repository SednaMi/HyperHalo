package com.hyperhalo.ui.theme

import android.content.Context
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

/**
 * App-wide reduced-motion preference derived from system `ANIMATOR_DURATION_SCALE == 0f`
 * and refreshed on lifecycle resume so accessibility toggles take effect immediately.
 */
val LocalReducedMotion = staticCompositionLocalOf { false }

private fun readReducedMotion(context: Context): Boolean =
    runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        ) == 0f
    }.getOrDefault(false)

@Composable
fun HyperHaloTheme(
    content: @Composable () -> Unit
) {
    val controller = remember {
        ThemeController(colorSchemeMode = ColorSchemeMode.System)
    }
    val context = LocalContext.current
    val isInspection = LocalInspectionMode.current
    var reducedMotion by remember(context, isInspection) {
        mutableStateOf(if (isInspection) false else readReducedMotion(context))
    }
    if (!isInspection) {
        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner, context) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    reducedMotion = readReducedMotion(context)
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
    }

    CompositionLocalProvider(LocalReducedMotion provides reducedMotion) {
        MiuixTheme(
            controller = controller,
            content = content
        )
    }
}
