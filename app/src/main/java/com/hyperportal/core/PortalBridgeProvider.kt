package com.hyperportal.core

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import com.hyperportal.overlay.PortalOverlayService
import java.io.File
import java.io.FileNotFoundException

/**
 * Cross-process IPC bridge hosted inside HyperPortal:
 * 1. Allocates & exposes writable capture URIs in HyperPortal's own cacheDir/portal_images/
 *    so hooked apps never trigger Scoped Storage / FileProvider path-isolation crashes.
 * 2. Accepts "open_portal" calls directly from hooked processes, avoiding background FGS restrictions.
 */
class PortalBridgeProvider : ContentProvider() {

    override fun onCreate(): Boolean {
        context?.applicationContext?.let { PortalPrefs.init(it) }
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        PortalPrefs.init(ctx)

        return when (method) {
            METHOD_ALLOC_CAPTURE -> {
                val ext = when (arg?.lowercase()) {
                    "jpg", "png", "gif" -> arg.lowercase()
                    else -> "jpg"
                }
                val dir = captureDir(ctx)
                pruneOldCaptures(dir)
                val filename = "cap_${System.currentTimeMillis()}.$ext"
                val targetFile = File(dir, filename)
                Bundle().apply {
                    putString(KEY_FILENAME, filename)
                    putString(KEY_IMAGE_PATH, targetFile.absolutePath)
                    putString(KEY_WRITE_URI, "content://$AUTHORITY/file/$filename")
                }
            }

            METHOD_OPEN_PORTAL -> {
                val settings = PortalPrefs.settings.value
                if (!settings.moduleEnabled) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                val bundle = extras ?: return Bundle().apply { putBoolean("ok", false) }
                val sourcePkg = bundle.getString(PortalOverlayService.EXTRA_SOURCE_PKG).orEmpty()
                if (sourcePkg.isNotBlank() && sourcePkg in settings.blacklistedPackages) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                val type = runCatching {
                    PayloadType.valueOf(
                        bundle.getString(PortalOverlayService.EXTRA_TYPE) ?: PayloadType.TEXT.name
                    )
                }.getOrDefault(PayloadType.TEXT)
                val side = runCatching {
                    PortalSide.valueOf(
                        bundle.getString(PortalOverlayService.EXTRA_SIDE) ?: PortalSide.RIGHT.name
                    )
                }.getOrDefault(PortalSide.RIGHT)

                val payload = PortalPayload(
                    type = type,
                    text = bundle.getString(PortalOverlayService.EXTRA_TEXT).orEmpty(),
                    imagePath = bundle.getString(PortalOverlayService.EXTRA_IMAGE_PATH),
                    sourcePackage = bundle.getString(PortalOverlayService.EXTRA_SOURCE_PKG).orEmpty(),
                    preferredSide = side,
                    touchX = bundle.getFloat(PortalOverlayService.EXTRA_TOUCH_X, -1f),
                    touchY = bundle.getFloat(PortalOverlayService.EXTRA_TOUCH_Y, -1f),
                    contentLeft = bundle.getInt(PortalOverlayService.EXTRA_CONTENT_LEFT, -1),
                    contentTop = bundle.getInt(PortalOverlayService.EXTRA_CONTENT_TOP, -1),
                    contentRight = bundle.getInt(PortalOverlayService.EXTRA_CONTENT_RIGHT, -1),
                    contentBottom = bundle.getInt(PortalOverlayService.EXTRA_CONTENT_BOTTOM, -1),
                    requireCharge = bundle.getBoolean(PortalOverlayService.EXTRA_REQUIRE_CHARGE, false)
                )
                PortalOverlayService.openFromBridge(ctx.applicationContext ?: ctx, payload)
                Bundle().apply { putBoolean("ok", true) }
            }

            else -> super.call(method, arg, extras)
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context ?: throw FileNotFoundException("No context")
        val segments = uri.pathSegments
        if (segments.size != 2 || segments[0] != "file") {
            throw FileNotFoundException("Invalid bridge URI: $uri")
        }
        val filename = segments[1]
        if (!CAPTURE_NAME_REGEX.matches(filename)) {
            throw SecurityException("Rejected filename: $filename")
        }
        if (mode !in ALLOWED_WRITE_MODES) {
            throw SecurityException("Unsupported mode: $mode")
        }

        val dir = captureDir(ctx)
        val file = File(dir, filename)
        if (!file.exists()) {
            file.createNewFile()
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    companion object {
        const val AUTHORITY = "com.hyperportal.bridge"
        val CONTENT_URI: Uri = Uri.parse("content://$AUTHORITY")

        const val METHOD_ALLOC_CAPTURE = "alloc_capture"
        const val METHOD_OPEN_PORTAL = "open_portal"

        const val KEY_FILENAME = "filename"
        const val KEY_IMAGE_PATH = "image_path"
        const val KEY_WRITE_URI = "write_uri"

        private val CAPTURE_NAME_REGEX = Regex("""^(cap|scr)_\d+\.(jpg|png|gif)$""")
        private val ALLOWED_WRITE_MODES = setOf("w", "wt", "rw", "rwt")

        fun captureDir(context: android.content.Context): File =
            File(context.cacheDir, "portal_images").apply { mkdirs() }

        fun pruneOldCaptures(dir: File, maxFiles: Int = 12) {
            val files = dir.listFiles()?.sortedByDescending { it.lastModified() } ?: return
            if (files.size > maxFiles) {
                files.drop(maxFiles).forEach { runCatching { it.delete() } }
            }
        }
    }
}
