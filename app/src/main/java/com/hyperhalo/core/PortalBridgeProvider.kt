package com.hyperhalo.core

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import com.hyperhalo.overlay.PortalOverlayService
import com.hyperhalo.xposed.ContentCaptureHook
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.hypot
import kotlin.math.roundToInt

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
            TransferStationStore.init(it)
            HyperMaterialHelper.init(it)
            HyperFreeformLauncher.scheduleStartupTempMediaSweep(it)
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
                if (!isTrustedBridgeCaller(ctx) && getCallingPackages(ctx).any { it in settings.blacklistedPackages }) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                val rawImagePath = bundle.getString(PortalOverlayService.EXTRA_IMAGE_PATH)
                val safeImagePath = rawImagePath?.takeIf { isAllowedImagePath(ctx, it) }
                if (!rawImagePath.isNullOrBlank() && safeImagePath == null) {
                    DiagnosticLogger.w("PortalBridgeProvider", "open_portal rejected disallowed image path")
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
                    imagePath = safeImagePath,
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
                DiagnosticLogger.i("PortalBridgeProvider", "open_portal src=${payload.sourcePackage} type=${payload.type}")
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
                    mediaCondition.signalAll()
                }
                Bundle().apply { putBoolean("ok", true) }
            }

            METHOD_CACHE_RECENT_MEDIA -> {
                val bundle = extras ?: return Bundle().apply { putBoolean("ok", false) }
                val imagePath = bundle.getString(PortalOverlayService.EXTRA_IMAGE_PATH).orEmpty()
                if (imagePath.isBlank() || !isAllowedImagePath(ctx, imagePath)) {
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

                var triggeredOnDemand = false
                if (reqPkg in ON_DEMAND_ANIMATED_PKGS && reqX >= 0f && reqY >= 0f) {
                    val hostMessenger = getHostMessenger(reqPkg)
                    if (hostMessenger != null) {
                        var onDemandToken: String? = null
                        mediaLock.withLock {
                            if (recentMediaEntry == null && pendingMediaEntry == null) {
                                val tok = "ondemand:${captureSeq.incrementAndGet()}"
                                pendingMediaEntry = PendingMediaEntry(
                                    sourcePkg = reqPkg,
                                    touchX = reqX,
                                    touchY = reqY,
                                    token = tok,
                                    timestampMs = SystemClock.uptimeMillis()
                                )
                                onDemandToken = tok
                            }
                        }
                        val tokenToSend = onDemandToken
                        if (tokenToSend != null) {
                            val msg = Message.obtain(
                                null,
                                ContentCaptureHook.MSG_HOST_EXTRACT_ANIMATED_AT_POINT,
                                reqX.roundToInt(),
                                reqY.roundToInt()
                            ).apply {
                                data = Bundle().apply { putString(KEY_TOKEN, tokenToSend) }
                            }
                            val sent = runCatching {
                                hostMessenger.send(msg)
                                true
                            }.getOrDefault(false)
                            if (sent) {
                                triggeredOnDemand = true
                            } else {
                                hostMessengers.remove(reqPkg, hostMessenger)
                                mediaLock.withLock {
                                    if (pendingMediaEntry?.token == tokenToSend) {
                                        pendingMediaEntry = null
                                    }
                                    mediaCondition.signalAll()
                                }
                            }
                        }
                    }
                }
                val waitTimeoutMs = if (triggeredOnDemand) ON_DEMAND_WAIT_TIMEOUT_MS else PENDING_WAIT_TIMEOUT_MS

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
                        val remainingMs = waitTimeoutMs - elapsedMs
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

            METHOD_NATIVE_SIDEBAR_SHOWN -> {
                if (!isSidebarCallerAllowed(ctx)) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                val appCtx = ctx.applicationContext ?: ctx
                TransferStationStore.init(appCtx)
                if (TransferStationStore.isEmpty()) {
                    return Bundle().apply {
                        putBoolean("ok", false)
                        putBoolean(KEY_HAS_STASH, false)
                    }
                }
                val bundle = extras ?: return Bundle().apply {
                    putBoolean("ok", false)
                    putBoolean(KEY_HAS_STASH, true)
                }
                val left = bundle.getInt("left", 0)
                val top = bundle.getInt("top", 0)
                val right = bundle.getInt("right", 0)
                val bottom = bundle.getInt("bottom", 0)
                if (right <= left || bottom <= top) {
                    return Bundle().apply {
                        putBoolean("ok", false)
                        putBoolean(KEY_HAS_STASH, true)
                    }
                }
                PortalOverlayService.notifyNativeSidebarShown(
                    appCtx,
                    NativeSidebarGeometry.ScreenRect(left, top, right, bottom),
                    exact = bundle.getBoolean("exact", false),
                    topAppPackage = bundle.getString("top_app_pkg").orEmpty()
                )
                Bundle().apply {
                    putBoolean("ok", true)
                    putBoolean(KEY_HAS_STASH, true)
                }
            }

            METHOD_NATIVE_SIDEBAR_HIDDEN -> {
                if (!isSidebarCallerAllowed(ctx)) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                val appCtx = ctx.applicationContext ?: ctx
                PortalOverlayService.notifyNativeSidebarHidden(appCtx)
                Bundle().apply {
                    putBoolean("ok", true)
                    putBoolean(KEY_HAS_STASH, !TransferStationStore.isEmpty())
                }
            }

            METHOD_OPEN_TRANSFER_STATION -> {
                if (!isSidebarCallerAllowed(ctx)) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                val appCtx = ctx.applicationContext ?: ctx
                TransferStationStore.init(appCtx)
                PortalOverlayService.openTransferStationFromBridge(appCtx)
                Bundle().apply {
                    putBoolean("ok", true)
                    putBoolean(KEY_HAS_STASH, !TransferStationStore.isEmpty())
                }
            }

            METHOD_CLEANUP_TEMP_MEDIA -> {
                if (!isPrivilegedUid()) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                val appCtx = ctx.applicationContext ?: ctx
                HyperFreeformLauncher.cleanupTempMediaUri(appCtx, arg, force = false)
                Bundle().apply { putBoolean("ok", true) }
            }

            METHOD_REGISTER_HOST_MESSENGER -> {
                val bundle = extras ?: return Bundle().apply { putBoolean("ok", false) }
                val hostPkg = bundle.getString(KEY_HOST_PKG).orEmpty().trim()
                if (!isPrivilegedUid() && hostPkg !in getCallingPackages(ctx)) {
                    DiagnosticLogger.w("PortalBridgeProvider", "register_host_messenger rejected spoofed pkg=$hostPkg")
                    return Bundle().apply { putBoolean("ok", false) }
                }
                @Suppress("DEPRECATION")
                val messenger = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    bundle.getParcelable(KEY_HOST_MESSENGER, Messenger::class.java)
                } else {
                    bundle.getParcelable(KEY_HOST_MESSENGER) as? Messenger
                }
                val ok = if (hostPkg.isNotBlank() && messenger != null && messenger.binder?.isBinderAlive == true) {
                    val prev = hostMessengers.put(hostPkg, messenger)
                    val isResumed = bundle.getBoolean(KEY_RESUMED, false)
                    val prevResumedPkg = latestResumedHost.pkg
                    if (isResumed) {
                        latestResumedHost = ResumedHost(hostPkg, SystemClock.uptimeMillis())
                    }
                    if (prev == null || (isResumed && prevResumedPkg != hostPkg)) {
                        DiagnosticLogger.i("PortalBridgeProvider", "register_host_messenger pkg=$hostPkg resumed=$isResumed")
                    }
                    true
                } else {
                    false
                }
                Bundle().apply { putBoolean("ok", ok) }
            }

            METHOD_COLLECT_ITEM -> {
                val settings = PortalPrefs.settings.value
                if (!settings.moduleEnabled) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                val bundle = extras ?: return Bundle().apply { putBoolean("ok", false) }
                val sourcePkg = bundle.getString(PortalOverlayService.EXTRA_SOURCE_PKG).orEmpty()
                if (sourcePkg.isNotBlank() && sourcePkg in settings.blacklistedPackages) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                if (!isTrustedBridgeCaller(ctx) && getCallingPackages(ctx).any { it in settings.blacklistedPackages }) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                val rawImagePath = bundle.getString(PortalOverlayService.EXTRA_IMAGE_PATH)
                val safeImagePath = rawImagePath?.takeIf { isAllowedImagePath(ctx, it) }
                if (!rawImagePath.isNullOrBlank() && safeImagePath == null) {
                    DiagnosticLogger.w("PortalBridgeProvider", "collect_item rejected disallowed image path")
                    return Bundle().apply { putBoolean("ok", false) }
                }
                val type = runCatching {
                    PayloadType.valueOf(
                        bundle.getString(PortalOverlayService.EXTRA_TYPE) ?: PayloadType.TEXT.name
                    )
                }.getOrDefault(PayloadType.TEXT)
                val payload = PortalPayload(
                    type = type,
                    text = bundle.getString(PortalOverlayService.EXTRA_TEXT).orEmpty(),
                    imagePath = safeImagePath,
                    sourcePackage = sourcePkg,
                    touchX = bundle.getFloat(PortalOverlayService.EXTRA_TOUCH_X, -1f),
                    touchY = bundle.getFloat(PortalOverlayService.EXTRA_TOUCH_Y, -1f),
                    contentLeft = bundle.getInt(PortalOverlayService.EXTRA_CONTENT_LEFT, -1),
                    contentTop = bundle.getInt(PortalOverlayService.EXTRA_CONTENT_TOP, -1),
                    contentRight = bundle.getInt(PortalOverlayService.EXTRA_CONTENT_RIGHT, -1),
                    contentBottom = bundle.getInt(PortalOverlayService.EXTRA_CONTENT_BOTTOM, -1)
                )
                PortalOverlayService.appendCollectItemFromBridge(ctx.applicationContext ?: ctx, payload)
                DiagnosticLogger.i("PortalBridgeProvider", "collect_item src=${payload.sourcePackage} type=${payload.type}")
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
        const val AUTHORITY = "io.github.sednami.hyperhalo.bridge"
        val CONTENT_URI: Uri by lazy { Uri.parse("content://$AUTHORITY") }

        const val METHOD_ALLOC_CAPTURE = "alloc_capture"
        const val METHOD_OPEN_PORTAL = "open_portal"
        const val METHOD_BEGIN_RECENT_MEDIA = "begin_recent_media"
        const val METHOD_CACHE_RECENT_MEDIA = "cache_recent_media"
        const val METHOD_ABORT_RECENT_MEDIA = "abort_recent_media"
        const val METHOD_CLEAR_RECENT_MEDIA = "clear_recent_media"
        const val METHOD_CONSUME_RECENT_MEDIA = "consume_recent_media"
        const val METHOD_NATIVE_SIDEBAR_SHOWN = "native_sidebar_shown"
        const val METHOD_NATIVE_SIDEBAR_HIDDEN = "native_sidebar_hidden"
        const val METHOD_OPEN_TRANSFER_STATION = "open_transfer_station"
        const val METHOD_CLEANUP_TEMP_MEDIA = "cleanup_temp_media"
        const val METHOD_COLLECT_ITEM = "collect_item"
        const val METHOD_REGISTER_HOST_MESSENGER = "register_host_messenger"

        const val KEY_FILENAME = "filename"
        const val KEY_IMAGE_PATH = "image_path"
        const val KEY_WRITE_URI = "write_uri"
        const val KEY_TOKEN = "token"
        const val KEY_HAS_STASH = "has_stash"
        const val KEY_HOST_PKG = "host_pkg"
        const val KEY_HOST_MESSENGER = "host_messenger"
        const val KEY_RESUMED = "resumed"

        private const val RECENT_MEDIA_TTL_MS = 2200L
        private const val PENDING_MEDIA_MAX_AGE_MS = 3500L
        private const val PENDING_WAIT_TIMEOUT_MS = 2200L
        private const val ON_DEMAND_WAIT_TIMEOUT_MS = 450L
        private const val MISSING_COORD_MAX_AGE_MS = 1200L
        private data class ResumedHost(val pkg: String, val uptimeMs: Long)

        private val ON_DEMAND_ANIMATED_PKGS = setOf("com.tencent.mobileqq", "com.tencent.tim")
        private val TRUSTED_BRIDGE_PKGS = setOf("com.miui.contentextension", NativeSidebarGeometry.SECURITY_CENTER_PKG)
        private val CAPTURE_NAME_REGEX = Regex("""^(cap|scr)_\d+(?:_\d+)?\.(jpg|png|gif|webp)$""")
        private val ALLOWED_WRITE_MODES = setOf("w", "wt")
        private val captureSeq = AtomicLong(0L)
        private val pruneLock = Any()

        private val hostMessengers = ConcurrentHashMap<String, Messenger>()
        @Volatile
        private var latestResumedHost = ResumedHost("", 0L)

        private fun isPrivilegedUid(): Boolean {
            val uid = Binder.getCallingUid()
            return uid == Process.myUid() || uid == Process.SYSTEM_UID || uid == 0
        }

        private fun getCallingPackages(context: Context): Set<String> {
            val uid = Binder.getCallingUid()
            if (uid < 0) return emptySet()
            return runCatching {
                context.packageManager.getPackagesForUid(uid)?.toSet().orEmpty()
            }.getOrDefault(emptySet())
        }

        private fun isTrustedBridgeCaller(context: Context): Boolean {
            if (isPrivilegedUid()) return true
            return getCallingPackages(context).any { it in TRUSTED_BRIDGE_PKGS }
        }

        private fun isSidebarCallerAllowed(context: Context): Boolean {
            if (isPrivilegedUid()) return true
            return NativeSidebarGeometry.SECURITY_CENTER_PKG in getCallingPackages(context)
        }

        /**
         * Rejects paths pointing into HyperHalo's private internal directories other than
         * `cache/portal_images/` and `cache/transfer_stash/` image files (never `session_index.tsv`,
         * `shared_prefs`, `databases`, `files`, or `cache/logs`).
         */
        fun isAllowedImagePath(context: Context, rawPath: String?): Boolean {
            val path = rawPath?.trim().orEmpty()
            if (path.isEmpty()) return false
            return runCatching {
                val file = File(path)
                if (!file.exists() || !file.isFile) return@runCatching false
                val canonical = file.canonicalPath
                val appCtx = context.applicationContext ?: context
                val dataRoot = appCtx.dataDir?.canonicalPath?.trimEnd(File.separatorChar)
                    ?: appCtx.cacheDir?.parentFile?.canonicalPath?.trimEnd(File.separatorChar)
                    ?: return@runCatching true
                val dataPrefix = dataRoot + File.separator
                if (!canonical.startsWith(dataPrefix)) {
                    return@runCatching true
                }
                val portalDir = File(appCtx.cacheDir, "portal_images").canonicalPath.trimEnd(File.separatorChar) + File.separator
                val stashDir = File(appCtx.cacheDir, TransferStationStore.STASH_DIR_NAME).canonicalPath.trimEnd(File.separatorChar) + File.separator
                if (canonical.startsWith(portalDir)) return@runCatching true
                if (canonical.startsWith(stashDir)) {
                    val name = file.name
                    return@runCatching !name.startsWith("session_index")
                }
                false
            }.getOrDefault(false)
        }

        fun getHostMessenger(pkg: String): Messenger? {
            if (pkg.isBlank()) return null
            val m = hostMessengers[pkg] ?: return null
            if (m.binder?.isBinderAlive == true) return m
            hostMessengers.remove(pkg, m)
            return null
        }

        fun getLatestResumedHost(): Pair<String, Long> {
            val h = latestResumedHost
            return h.pkg to h.uptimeMs
        }

        fun snapshotDiagnosticInfo(): String {
            val now = SystemClock.uptimeMillis()
            val h = latestResumedHost
            val ageMs = if (h.uptimeMs > 0L) (now - h.uptimeMs).coerceAtLeast(0L) else -1L
            val hosts = hostMessengers.entries
                .sortedBy { it.key }
                .joinToString(", ") { (pkg, m) ->
                    val alive = runCatching { m.binder?.isBinderAlive == true }.getOrDefault(false)
                    "$pkg(alive=$alive)"
                }
                .ifBlank { "(none)" }
            return buildString {
                appendLine("latestResumedHost: ${h.pkg.ifBlank { "(none)" }} (ageMs=$ageMs)")
                append("hostMessengers: $hosts")
            }
        }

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

        fun pruneOldCaptures(dir: File, maxFiles: Int = 28) {
            synchronized(pruneLock) {
                val files = dir.listFiles()?.sortedByDescending { it.lastModified() } ?: return
                if (files.size > maxFiles) {
                    val now = System.currentTimeMillis()
                    files.drop(maxFiles).forEach { file ->
                        if (now - file.lastModified() >= 10_000L) {
                            runCatching { file.delete() }
                        }
                    }
                }
            }
        }
    }
}
