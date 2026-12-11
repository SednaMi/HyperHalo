package com.hyperportal.core

import android.app.ActivityOptions
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File

/**
 * Launches target apps via DeepLink / ACTION_SEND inside HyperOS 4 Freeform (小窗).
 *
 * Strategy:
 * 1. Stamp EXTRA_HYPER_PORTAL_FREEFORM = true so our system_server LSPosed hook intercepts
 *    and injects native MiuiMultiWindowUtils.getActivityOptions(...) + bypasses BAL.
 * 2. Also attach standard AOSP WINDOWING_MODE_FREEFORM (5) ActivityOptions as a direct fallback.
 */
object HyperFreeformLauncher {
    private const val TAG = "HyperFreeformLauncher"
    const val EXTRA_HYPER_PORTAL_FREEFORM = "com.hyperportal.EXTRA_FREEFORM"
    private const val WINDOWING_MODE_FREEFORM = 5

    fun launchMatch(context: Context, match: RouteMatch, payload: PortalPayload): Boolean {
        val freeform = PortalPrefs.settings.value.openInFreeform

        // Copy Tao/JD code to clipboard when jumping to Taobao/JD so their native popup also triggers
        if (match.rule.id in setOf("taobao", "jd") && payload.text.isNotBlank()) {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("HyperPortal", payload.text))
        }

        val intent = buildIntent(context, match, payload) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (freeform) {
            intent.putExtra(EXTRA_HYPER_PORTAL_FREEFORM, true)
        }

        return runCatching {
            val options = if (freeform) createFreeformOptions(context) else null
            if (options != null) {
                context.startActivity(intent, options.toBundle())
            } else {
                context.startActivity(intent)
            }
            true
        }.onFailure { err ->
            Log.w(TAG, "Primary launch failed for ${match.rule.id}: ${err.message}")
            // Fallback to generic web search if target app is not installed
            runCatching {
                val fallback = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://www.bing.com/search?q=${Uri.encode(match.queryText)}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(fallback)
            }
        }.getOrDefault(false)
    }

    private fun buildIntent(context: Context, match: RouteMatch, payload: PortalPayload): Intent? {
        val isImage = payload.imagePath != null && payload.type in setOf(
            PayloadType.IMAGE, PayloadType.SCREENSHOT, PayloadType.GIF, PayloadType.LIVE_PHOTO
        )

        if (isImage && match.rule.supportsImage) {
            val file = File(payload.imagePath!!)
            if (file.exists()) {
                val uri = FileProvider.getUriForFile(context, "com.hyperportal.fileprovider", file)
                return Intent(Intent.ACTION_SEND).apply {
                    type = if (payload.type == PayloadType.GIF) "image/gif" else "image/*"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    if (match.rule.packageName.isNotBlank() && match.rule.packageName != context.packageName) {
                        setPackage(match.rule.packageName)
                    }
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
        }

        if (match.rule.schemeTemplate == "action://share") {
            return Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, match.queryText)
                if (match.rule.packageName.isNotBlank()) {
                    setPackage(match.rule.packageName)
                }
            }
        }

        val targetUri = IntentRouter.buildTargetUri(match.rule, match.queryText)
        return Intent(Intent.ACTION_VIEW, Uri.parse(targetUri)).apply {
            if (match.rule.id != "browser" && match.rule.packageName.isNotBlank()) {
                setPackage(match.rule.packageName)
            }
        }
    }

    private fun createFreeformOptions(context: Context): ActivityOptions? {
        // 1. Try HyperOS / MIUI native MiuiMultiWindowUtils first
        runCatching {
            val clazz = Class.forName("android.util.MiuiMultiWindowUtils")
            val method = clazz.methods.firstOrNull {
                it.name == "getActivityOptions" && it.parameterTypes.size >= 2
            }
            if (method != null) {
                val args = arrayOfNulls<Any>(method.parameterTypes.size)
                args[0] = context
                args[1] = context.packageName
                for (i in 2 until args.size) {
                    args[i] = when (method.parameterTypes[i]) {
                        Boolean::class.javaPrimitiveType -> true
                        Int::class.javaPrimitiveType -> 0
                        else -> null
                    }
                }
                (method.invoke(null, *args) as? ActivityOptions)?.let { return it }
            }
        }

        // 2. Fallback to AOSP standard ActivityOptions + WINDOWING_MODE_FREEFORM (5)
        return runCatching {
            val options = ActivityOptions.makeBasic()
            val setMode = ActivityOptions::class.java.getMethod(
                "setLaunchWindowingMode",
                Int::class.javaPrimitiveType
            )
            setMode.invoke(options, WINDOWING_MODE_FREEFORM)

            val dm = context.resources.displayMetrics
            val w = (dm.widthPixels * 0.78f).toInt()
            val h = (dm.heightPixels * 0.56f).toInt()
            val left = (dm.widthPixels - w) / 2
            val top = (dm.heightPixels * 0.14f).toInt()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                options.launchBounds = Rect(left, top, left + w, top + h)
            }
            options
        }.getOrNull()
    }
}
