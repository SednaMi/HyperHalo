package com.hyperhalo.core

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.hyperhalo.overlay.PortalOverlayService
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.hypot

/**
 * Cross-process IPC bridge hosted inside HyperHalo:
 * 1. Allocates & exposes writable capture URIs in HyperHalo's own cacheDir/portal_images/
 *    so hooked apps never trigger Scoped Storage / FileProvider path-isolation crashes.
 * 2. Accepts "open_portal" calls directly from hooked processes, avoiding background FGS restrictions.
 */
class PortalBridgeProvider : ContentProvider() {

    private data class RecentMediaEntry(
        val sourcePkg: String,
        val touchX: Float,
        val touchY: Float,
        val imagePath: String,
        val payloadType: String,
        val timestampMs: Long
    )

    private data class PendingMediaEntry(
        val sourcePkg: String,
        val touchX: Float,
        val touchY: Float,
        val token: String,
        val timestampMs: Long
    )

    override fun onCreate(): Boolean {
        context?.applicationContext?.let {
            PortalPrefs.init(it)
            HyperMaterialHelper.init(it)
        }
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        PortalPrefs.init(ctx)

        return when (method) {
            METHOD_ALLOC_CAPTURE -> {
                val ext = when (arg?.lowercase()) {
                    "jpg", "png", "gif", "webp" -> arg.lowercase()
                    else -> "jpg"
                }
                val dir = captureDir(ctx)
                pruneOldCaptures(dir)
                val filename = "cap_${System.currentTimeMillis()}_${captureSeq.incrementAndGet()}.$ext"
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
                    requireCharge = bundle.getBoolean(PortalOverlayService.EXTRA_REQUIRE_CHARGE, false),
                    anchorCharOffset = bundle.getInt(PortalOverlayService.EXTRA_ANCHOR_OFFSET, -1),
                    anchorParagraphRatio = bundle.getFloat(PortalOverlayService.EXTRA_ANCHOR_RATIO, -1f)
                )
                PortalOverlayService.openFromBridge(ctx.applicationContext ?: ctx, payload)
                Bundle().apply { putBoolean("ok", true) }
            }

            METHOD_BEGIN_RECENT_MEDIA -> {
                val sourcePkg = extras?.getString(PortalOverlayService.EXTRA_SOURCE_PKG).orEmpty()
                val touchX = extras?.getFloat(PortalOverlayService.EXTRA_TOUCH_X, -1f) ?: -1f
                val touchY = extras?.getFloat(PortalOverlayService.EXTRA_TOUCH_Y, -1f) ?: -1f
                val token = extras?.getString(KEY_TOKEN)?.takeIf { it.isNotBlank() } ?: arg.orEmpty()
                mediaLock.withLock {
                    recentMediaEntry = null
                    pendingMediaEntry = PendingMediaEntry(
                        sourcePkg = sourcePkg,
                        touchX = touchX,
                        touchY = touchY,
                        token = token,
                        timestampMs = SystemClock.uptimeMillis()
                    )
                }
                Bundle().apply { putBoolean("ok", true) }
            }

            METHOD_CACHE_RECENT_MEDIA -> {
                val bundle = extras ?: return Bundle().apply { putBoolean("ok", false) }
                val imagePath = bundle.getString(PortalOverlayService.EXTRA_IMAGE_PATH).orEmpty()
                if (imagePath.isBlank() || !File(imagePath).exists()) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                val sourcePkg = bundle.getString(PortalOverlayService.EXTRA_SOURCE_PKG).orEmpty()
                val token = bundle.getString(KEY_TOKEN)?.takeIf { it.isNotBlank() } ?: arg.orEmpty()
                mediaLock.withLock {
                    val pending = pendingMediaEntry
                    if (token.isNotBlank() && (pending == null || pending.token != token)) {
                        return Bundle().apply { putBoolean("ok", false) }
                    }
                    recentMediaEntry = RecentMediaEntry(
                        sourcePkg = sourcePkg,
                        touchX = bundle.getFloat(PortalOverlayService.EXTRA_TOUCH_X, -1f),
                        touchY = bundle.getFloat(PortalOverlayService.EXTRA_TOUCH_Y, -1f),
                        imagePath = imagePath,
                        payloadType = bundle.getString(PortalOverlayService.EXTRA_TYPE) ?: PayloadType.GIF.name,
                        timestampMs = SystemClock.uptimeMillis()
                    )
                    if (pending != null && isMatchingPending(pending, token, sourcePkg)) {
                        pendingMediaEntry = null
                    }
                    mediaCondition.signalAll()
                }
                Bundle().apply { putBoolean("ok", true) }
            }

            METHOD_ABORT_RECENT_MEDIA -> {
                val sourcePkg = extras?.getString(PortalOverlayService.EXTRA_SOURCE_PKG).orEmpty()
                val token = extras?.getString(KEY_TOKEN)?.takeIf { it.isNotBlank() } ?: arg.orEmpty()
                mediaLock.withLock {
                    val pending = pendingMediaEntry
                    if (pending != null && isMatchingPending(pending, token, sourcePkg)) {
                        pendingMediaEntry = null
                    }
                    mediaCondition.signalAll()
                }
                Bundle().apply { putBoolean("ok", true) }
            }

            METHOD_CLEAR_RECENT_MEDIA -> {
                mediaLock.withLock {
                    recentMediaEntry = null
                    pendingMediaEntry = null
                    mediaCondition.signalAll()
                }
                Bundle().apply { putBoolean("ok", true) }
            }

            METHOD_CONSUME_RECENT_MEDIA -> {
                val reqPkg = extras?.getString(PortalOverlayService.EXTRA_SOURCE_PKG).orEmpty()
                val reqX = extras?.getFloat(PortalOverlayService.EXTRA_TOUCH_X, -1f) ?: -1f
                val reqY = extras?.getFloat(PortalOverlayService.EXTRA_TOUCH_Y, -1f) ?: -1f
                val maxDistPx = 64f * ctx.resources.displayMetrics.density
                val waitStartMs = SystemClock.uptimeMillis()

                mediaLock.withLock {
                    while (true) {
                        val now = SystemClock.uptimeMillis()
                        val entry = recentMediaEntry
                        if (entry != null) {
                            val ageMs = now - entry.timestampMs
                            if (ageMs > RECENT_MEDIA_TTL_MS || !File(entry.imagePath).exists()) {
                                recentMediaEntry = null
                            } else if (matchesMediaRequest(entry.sourcePkg, entry.touchX, entry.touchY, reqPkg, reqX, reqY, maxDistPx, ageMs)) {
                                recentMediaEntry = null
                                return Bundle().apply {
                                    putBoolean("hit", true)
                                    putString(PortalOverlayService.EXTRA_IMAGE_PATH, entry.imagePath)
                                    putString(PortalOverlayService.EXTRA_TYPE, entry.payloadType)
                                }
                            }
                        }

                        val pending = pendingMediaEntry ?: break
                        val pendingAgeMs = now - pending.timestampMs
                        if (pendingAgeMs > PENDING_MEDIA_MAX_AGE_MS) {
                            pendingMediaEntry = null
                            break
                        }
                        if (!matchesMediaRequest(pending.sourcePkg, pending.touchX, pending.touchY, reqPkg, reqX, reqY, maxDistPx, pendingAgeMs)) {
                            break
                        }

                        val elapsedMs = now - waitStartMs
                        val remainingMs = PENDING_WAIT_TIMEOUT_MS - elapsedMs
                        if (remainingMs <= 0L) {
                            if (pendingMediaEntry === pending) {
                                pendingMediaEntry = null
                            }
                            break
                        }

                        try {
                            mediaCondition.await(remainingMs, TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                    }
                }
                Bundle().apply { putBoolean("hit", false) }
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
        const val AUTHORITY = "io.github.sednami.hyperhalo.bridge"
        val CONTENT_URI: Uri by lazy { Uri.parse("content://$AUTHORITY") }

        const val METHOD_ALLOC_CAPTURE = "alloc_capture"
        const val METHOD_OPEN_PORTAL = "open_portal"
        const val METHOD_BEGIN_RECENT_MEDIA = "begin_recent_media"
        const val METHOD_CACHE_RECENT_MEDIA = "cache_recent_media"
        const val METHOD_ABORT_RECENT_MEDIA = "abort_recent_media"
        const val METHOD_CLEAR_RECENT_MEDIA = "clear_recent_media"
        const val METHOD_CONSUME_RECENT_MEDIA = "consume_recent_media"

        const val KEY_FILENAME = "filename"
        const val KEY_IMAGE_PATH = "image_path"
        const val KEY_WRITE_URI = "write_uri"
        const val KEY_TOKEN = "token"

        private const val RECENT_MEDIA_TTL_MS = 2200L
        private const val PENDING_MEDIA_MAX_AGE_MS = 3500L
        private const val PENDING_WAIT_TIMEOUT_MS = 2200L
        private const val MISSING_COORD_MAX_AGE_MS = 1200L
        private val CAPTURE_NAME_REGEX = Regex("""^(cap|scr)_\d+(?:_\d+)?\.(jpg|png|gif|webp)$""")
        private val ALLOWED_WRITE_MODES = setOf("w", "wt", "rw", "rwt")
        private val captureSeq = AtomicLong(0L)

        private val mediaLock = ReentrantLock()
        private val mediaCondition = mediaLock.newCondition()
        private var recentMediaEntry: RecentMediaEntry? = null
        private var pendingMediaEntry: PendingMediaEntry? = null

        private fun isMatchingPending(
            pending: PendingMediaEntry,
            token: String,
            sourcePkg: String
        ): Boolean {
            if (token.isNotBlank() && pending.token.isNotBlank()) {
                return pending.token == token
            }
            return sourcePkg.isBlank() || pending.sourcePkg.isBlank() || pending.sourcePkg == sourcePkg
        }

        internal fun matchesMediaRequest(
            entryPkg: String,
            entryX: Float,
            entryY: Float,
            reqPkg: String,
            reqX: Float,
            reqY: Float,
            maxDistPx: Float,
            ageMs: Long = 0L
        ): Boolean {
            if (reqPkg.isNotBlank() && entryPkg.isNotBlank() && reqPkg != entryPkg) {
                return false
            }
            if (reqX >= 0f && reqY >= 0f && entryX >= 0f && entryY >= 0f) {
                return hypot(reqX - entryX, reqY - entryY) <= maxDistPx
            }
            return ageMs <= MISSING_COORD_MAX_AGE_MS && reqPkg.isNotBlank() && reqPkg == entryPkg
        }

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
