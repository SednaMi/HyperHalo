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
import com.hyperhalo.overlay.PortalOverlayController
import com.hyperhalo.overlay.PortalOverlayService
import com.hyperhalo.xposed.ContentCaptureHook
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
        val timestampMs: Long,
        /** Binder uid of the writer; [OWNER_BY_PACKAGE] = bound to [sourcePkg] instead. */
        val ownerUid: Int = OWNER_BY_PACKAGE
    )

    private data class PendingMediaEntry(
        val sourcePkg: String,
        val touchX: Float,
        val touchY: Float,
        val token: String,
        val timestampMs: Long,
        val ownerUid: Int = OWNER_BY_PACKAGE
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
                val requested = arg?.lowercase()
                val isMvimg = requested == "mvimg"
                val ext = when (requested) {
                    "jpg", "png", "gif", "webp", "heic", "heif", "avif" -> requested
                    "mvimg" -> "jpg"
                    else -> "jpg"
                }
                val dir = captureDir(ctx)
                pruneOldCaptures(dir)
                val prefix = if (isMvimg) "MVIMG" else "cap"
                val filename = "${prefix}_${System.currentTimeMillis()}_${captureSeq.incrementAndGet()}.$ext"
                val targetFile = File(dir, filename)
                registerCaptureOwner(filename, Binder.getCallingUid())
                Bundle().apply {
                    putString(KEY_FILENAME, filename)
                    putString(KEY_IMAGE_PATH, targetFile.absolutePath)
                    putString(KEY_WRITE_URI, "content://$AUTHORITY/file/$filename")
                }
            }

            METHOD_GESTURE_BAR_CHARGE_START -> {
                if (!isPrivilegedUid()) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                val appCtx = ctx.applicationContext ?: ctx
                PortalPrefs.init(appCtx)
                val settings = PortalPrefs.settings.value
                val allowed = settings.moduleEnabled &&
                    settings.gestureBarScreenCapture &&
                    !PortalOverlayController.isAnyOverlayActiveNonCreating()
                if (allowed) {
                    val durationMs = extras?.getLong(KEY_CHARGE_DURATION_MS, 340L) ?: 340L
                    PortalOverlayService.startGestureBarChargeFromBridge(appCtx, durationMs)
                }
                Bundle().apply {
                    putBoolean("ok", true)
                    putBoolean(KEY_ALLOWED, allowed)
                }
            }

            METHOD_GESTURE_BAR_CHARGE_CANCEL -> {
                if (!isPrivilegedUid()) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                val appCtx = ctx.applicationContext ?: ctx
                PortalOverlayService.cancelGestureBarChargeFromBridge(appCtx)
                Bundle().apply { putBoolean("ok", true) }
            }

            METHOD_BAROMETER_PRESS_FEEDBACK -> {
                if (!isPrivilegedUid()) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                val appCtx = ctx.applicationContext ?: ctx
                PortalPrefs.init(appCtx)
                val settings = PortalPrefs.settings.value
                val sourcePkg = extras?.getString(PortalOverlayService.EXTRA_SOURCE_PKG).orEmpty()
                val isRepress = extras?.getBoolean(KEY_IS_REPRESS, false) ?: false
                val allowed = settings.moduleEnabled &&
                    settings.barometerPressScreenCapture &&
                    (sourcePkg.isBlank() || sourcePkg !in settings.blacklistedPackages) &&
                    (isRepress || !PortalOverlayController.isAnyOverlayActiveNonCreating())
                if (allowed) {
                    val progress = (extras?.getFloat(KEY_PRESS_PROGRESS, 0f) ?: 0f).coerceIn(0f, 1f)
                    val touchX = extras?.getFloat(PortalOverlayService.EXTRA_TOUCH_X, -1f) ?: -1f
                    val touchY = extras?.getFloat(PortalOverlayService.EXTRA_TOUCH_Y, -1f) ?: -1f
                    val generation = extras?.getInt(KEY_PRESS_GENERATION, 0) ?: 0
                    PortalOverlayService.updateBarometerPressFeedbackFromBridge(
                        appCtx,
                        progress = progress,
                        touchX = touchX,
                        touchY = touchY,
                        generation = generation,
                        isRepress = isRepress
                    )
                }
                Bundle().apply {
                    putBoolean("ok", true)
                    putBoolean(KEY_ALLOWED, allowed)
                }
            }

            METHOD_BAROMETER_PRESS_CANCEL -> {
                if (!isPrivilegedUid()) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                val appCtx = ctx.applicationContext ?: ctx
                val generation = extras?.getInt(KEY_PRESS_GENERATION, -1) ?: -1
                val animate = extras?.getBoolean(KEY_ANIMATE, true) ?: true
                PortalOverlayService.cancelBarometerPressFeedbackFromBridge(
                    appCtx,
                    generation = generation,
                    animate = animate
                )
                Bundle().apply { putBoolean("ok", true) }
            }

            METHOD_BAROMETER_DIRECT_CAPTURE -> {
                if (!isTrustedBridgeCaller(ctx)) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                val appCtx = ctx.applicationContext ?: ctx
                PortalPrefs.init(appCtx)
                val settings = PortalPrefs.settings.value
                val sourcePkg = extras?.getString(PortalOverlayService.EXTRA_SOURCE_PKG).orEmpty()
                val allowed = settings.moduleEnabled &&
                    settings.barometerPressScreenCapture &&
                    (sourcePkg.isBlank() || sourcePkg !in settings.blacklistedPackages) &&
                    !PortalOverlayController.isAnyOverlayActiveNonCreating()
                if (allowed) {
                    val touchX = extras?.getFloat(PortalOverlayService.EXTRA_TOUCH_X, -1f) ?: -1f
                    val touchY = extras?.getFloat(PortalOverlayService.EXTRA_TOUCH_Y, -1f) ?: -1f
                    PortalOverlayService.triggerBarometerDirectCaptureFromBridge(appCtx, sourcePkg, touchX, touchY)
                }
                Bundle().apply {
                    putBoolean("ok", true)
                    putBoolean(KEY_ALLOWED, allowed)
                }
            }

            METHOD_BAROMETER_DIRECT_CAPTURE_MISS -> {
                val appCtx = ctx.applicationContext ?: ctx
                val sourcePkg = extras?.getString(PortalOverlayService.EXTRA_SOURCE_PKG).orEmpty()
                if (!isTrustedBridgeCaller(ctx) &&
                    (sourcePkg.isBlank() || sourcePkg !in getCallingPackages(ctx))
                ) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                val touchX = extras?.getFloat(PortalOverlayService.EXTRA_TOUCH_X, -1f) ?: -1f
                val touchY = extras?.getFloat(PortalOverlayService.EXTRA_TOUCH_Y, -1f) ?: -1f
                PortalOverlayService.notifyBarometerDirectCaptureMissFromBridge(
                    appCtx,
                    sourcePkg = sourcePkg,
                    touchX = touchX,
                    touchY = touchY
                )
                Bundle().apply { putBoolean("ok", true) }
            }

            METHOD_ALLOC_SCREEN_CAPTURE -> {
                if (!isPrivilegedUid()) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                val appCtx = ctx.applicationContext ?: ctx
                PortalPrefs.init(appCtx)
                val settings = PortalPrefs.settings.value
                val allowed = settings.moduleEnabled &&
                    settings.gestureBarScreenCapture &&
                    !PortalOverlayController.isAnyOverlayActiveNonCreating()
                if (!allowed) {
                    return Bundle().apply {
                        putBoolean("ok", true)
                        putBoolean(KEY_ALLOWED, false)
                    }
                }
                PortalOverlayController.hideChargingHaloForCaptureIfInitialized()
                val dir = captureDir(appCtx)
                pruneOldCaptures(dir)
                val filename = "capture_${System.currentTimeMillis()}_${captureSeq.incrementAndGet()}.jpg"
                val targetFile = File(dir, filename)
                registerCaptureOwner(filename, Binder.getCallingUid())
                Bundle().apply {
                    putBoolean("ok", true)
                    putBoolean(KEY_ALLOWED, true)
                    putString(KEY_FILENAME, filename)
                    putString(KEY_PATH, targetFile.absolutePath)
                    putString(KEY_WRITE_URI, "content://$AUTHORITY/file/$filename")
                }
            }

            METHOD_OPEN_SCREEN_CAPTURE -> {
                if (!isPrivilegedUid()) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                val appCtx = ctx.applicationContext ?: ctx
                val path = extras?.getString(PortalOverlayService.EXTRA_IMAGE_PATH)
                    ?: extras?.getString(KEY_PATH)
                val sourcePkg = extras?.getString(PortalOverlayService.EXTRA_SOURCE_PKG).orEmpty()
                val captured = extras?.getBoolean(KEY_CAPTURED, false) ?: false
                PortalOverlayService.openScreenCaptureFromBridge(
                    appCtx,
                    path,
                    sourcePkg,
                    captured
                )
                Bundle().apply { putBoolean("ok", true) }
            }

            METHOD_OPEN_PORTAL -> {
                val settings = PortalPrefs.settings.value
                if (!settings.moduleEnabled) {
                    return policyRejected()
                }
                val bundle = extras ?: return Bundle().apply { putBoolean("ok", false) }
                val sourcePkg = bundle.getString(PortalOverlayService.EXTRA_SOURCE_PKG).orEmpty()
                if (sourcePkg.isNotBlank() && sourcePkg in settings.blacklistedPackages) {
                    return policyRejected()
                }
                if (!isTrustedBridgeCaller(ctx) && getCallingPackages(ctx).any { it in settings.blacklistedPackages }) {
                    return policyRejected()
                }
                val rawImagePath = bundle.getString(PortalOverlayService.EXTRA_IMAGE_PATH)
                val safeImagePath = rawImagePath?.takeIf {
                    isAllowedImagePath(ctx, it) && isCaptureImageReadableByCaller(ctx, it)
                }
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
                val callerUid = Binder.getCallingUid()
                val privileged = isPrivilegedUid()
                val callerPkgs = getCallingPackages(ctx)
                mediaLock.withLock {
                    if (!privileged && isMediaSlotHeldByOther(callerUid, callerPkgs)) {
                        return Bundle().apply { putBoolean("ok", false) }
                    }
                    recentMediaEntry = null
                    pendingMediaEntry = PendingMediaEntry(
                        sourcePkg = sourcePkg,
                        touchX = touchX,
                        touchY = touchY,
                        token = token,
                        timestampMs = SystemClock.uptimeMillis(),
                        ownerUid = callerUid
                    )
                    mediaCondition.signalAll()
                }
                Bundle().apply { putBoolean("ok", true) }
            }

            METHOD_CACHE_RECENT_MEDIA -> {
                val bundle = extras ?: return Bundle().apply { putBoolean("ok", false) }
                val imagePath = bundle.getString(PortalOverlayService.EXTRA_IMAGE_PATH).orEmpty()
                if (imagePath.isBlank() || !isAllowedImagePath(ctx, imagePath) || !isCaptureImageReadableByCaller(ctx, imagePath)) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                val sourcePkg = bundle.getString(PortalOverlayService.EXTRA_SOURCE_PKG).orEmpty()
                val token = bundle.getString(KEY_TOKEN)?.takeIf { it.isNotBlank() } ?: arg.orEmpty()
                val callerUid = Binder.getCallingUid()
                val privileged = isPrivilegedUid()
                val callerPkgs = getCallingPackages(ctx)
                mediaLock.withLock {
                    val pending = pendingMediaEntry
                    if (!shouldAcceptCacheRecentMedia(pending?.token, token)) {
                        return Bundle().apply { putBoolean("ok", false) }
                    }
                    if (!privileged) {
                        val blocked = if (pending != null && token.isNotBlank()) {
                            !isMediaOwnerAllowed(pending.ownerUid, pending.sourcePkg, callerUid, callerPkgs, false)
                        } else {
                            isMediaSlotHeldByOther(callerUid, callerPkgs)
                        }
                        if (blocked) {
                            return Bundle().apply { putBoolean("ok", false) }
                        }
                    }
                    recentMediaEntry = RecentMediaEntry(
                        sourcePkg = sourcePkg,
                        touchX = bundle.getFloat(PortalOverlayService.EXTRA_TOUCH_X, -1f),
                        touchY = bundle.getFloat(PortalOverlayService.EXTRA_TOUCH_Y, -1f),
                        imagePath = imagePath,
                        payloadType = bundle.getString(PortalOverlayService.EXTRA_TYPE) ?: PayloadType.GIF.name,
                        timestampMs = SystemClock.uptimeMillis(),
                        ownerUid = callerUid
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
                val callerUid = Binder.getCallingUid()
                val privileged = isPrivilegedUid()
                val callerPkgs = getCallingPackages(ctx)
                mediaLock.withLock {
                    val pending = pendingMediaEntry
                    if (pending != null && isMatchingPending(pending, token, sourcePkg) &&
                        isMediaOwnerAllowed(pending.ownerUid, pending.sourcePkg, callerUid, callerPkgs, privileged)
                    ) {
                        pendingMediaEntry = null
                    }
                    mediaCondition.signalAll()
                }
                Bundle().apply { putBoolean("ok", true) }
            }

            METHOD_CLEAR_RECENT_MEDIA -> {
                val callerUid = Binder.getCallingUid()
                val privileged = isPrivilegedUid()
                val callerPkgs = getCallingPackages(ctx)
                mediaLock.withLock {
                    recentMediaEntry?.let {
                        if (isMediaOwnerAllowed(it.ownerUid, it.sourcePkg, callerUid, callerPkgs, privileged)) {
                            recentMediaEntry = null
                        }
                    }
                    pendingMediaEntry?.let {
                        if (isMediaOwnerAllowed(it.ownerUid, it.sourcePkg, callerUid, callerPkgs, privileged)) {
                            pendingMediaEntry = null
                        }
                    }
                    mediaCondition.signalAll()
                }
                Bundle().apply { putBoolean("ok", true) }
            }

            METHOD_CONSUME_RECENT_MEDIA -> {
                // Only HyperHalo itself / system / trusted MIUI consumers may read cached host media paths.
                if (!isTrustedBridgeCaller(ctx)) {
                    return Bundle().apply { putBoolean("hit", false) }
                }
                val reqPkg = extras?.getString(PortalOverlayService.EXTRA_SOURCE_PKG).orEmpty()
                val reqX = extras?.getFloat(PortalOverlayService.EXTRA_TOUCH_X, -1f) ?: -1f
                val reqY = extras?.getFloat(PortalOverlayService.EXTRA_TOUCH_Y, -1f) ?: -1f
                val callerOnMainThread = extras?.getBoolean(KEY_CALLER_MAIN_THREAD, false) ?: false
                val maxDistPx = 64f * ctx.resources.displayMetrics.density
                val waitStartMs = SystemClock.uptimeMillis()

                var triggeredOnDemand = false
                if (reqPkg in ON_DEMAND_ANIMATED_PKGS && reqX >= 0f && reqY >= 0f) {
                    val hostMessenger = getHostMessenger(reqPkg)
                    if (hostMessenger != null) {
                        var onDemandToken: String? = null
                        mediaLock.withLock {
                            val nowCheck = SystemClock.uptimeMillis()
                            recentMediaEntry?.let { entry ->
                                if (nowCheck - entry.timestampMs > RECENT_MEDIA_TTL_MS || !File(entry.imagePath).exists()) {
                                    recentMediaEntry = null
                                }
                            }
                            pendingMediaEntry?.let { pending ->
                                if (nowCheck - pending.timestampMs > PENDING_MEDIA_MAX_AGE_MS) {
                                    pendingMediaEntry = null
                                }
                            }
                            val hasMatchingRecent = recentMediaEntry?.let { entry ->
                                matchesMediaRequest(
                                    entry.sourcePkg,
                                    entry.touchX,
                                    entry.touchY,
                                    reqPkg,
                                    reqX,
                                    reqY,
                                    maxDistPx,
                                    nowCheck - entry.timestampMs
                                )
                            } == true
                            val hasMatchingPending = pendingMediaEntry?.let { pending ->
                                matchesMediaRequest(
                                    pending.sourcePkg,
                                    pending.touchX,
                                    pending.touchY,
                                    reqPkg,
                                    reqX,
                                    reqY,
                                    maxDistPx,
                                    nowCheck - pending.timestampMs
                                )
                            } == true
                            if (!hasMatchingRecent && !hasMatchingPending) {
                                val tok = "ondemand:${captureSeq.incrementAndGet()}"
                                pendingMediaEntry = PendingMediaEntry(
                                    sourcePkg = reqPkg,
                                    touchX = reqX,
                                    touchY = reqY,
                                    token = tok,
                                    timestampMs = nowCheck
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
                val waitTimeoutMs = resolveConsumeWaitTimeoutMs(
                    triggeredOnDemand = triggeredOnDemand,
                    callerOnMainThread = callerOnMainThread
                )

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
                    topAppPackage = bundle.getString("top_app_pkg").orEmpty(),
                    wmsNarrow = bundle.getBoolean("wms_narrow", false)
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
                    return policyRejected()
                }
                val bundle = extras ?: return Bundle().apply { putBoolean("ok", false) }
                val sourcePkg = bundle.getString(PortalOverlayService.EXTRA_SOURCE_PKG).orEmpty()
                if (sourcePkg.isNotBlank() && sourcePkg in settings.blacklistedPackages) {
                    return policyRejected()
                }
                if (!isTrustedBridgeCaller(ctx) && getCallingPackages(ctx).any { it in settings.blacklistedPackages }) {
                    return policyRejected()
                }
                val rawImagePath = bundle.getString(PortalOverlayService.EXTRA_IMAGE_PATH)
                val safeImagePath = rawImagePath?.takeIf {
                    isAllowedImagePath(ctx, it) && isCaptureImageReadableByCaller(ctx, it)
                }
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
                DiagnosticLogger.i(
                    "PortalBridgeProvider",
                    "collect_item src=${payload.sourcePackage} type=${payload.type} rect=(${payload.contentLeft},${payload.contentTop}-${payload.contentRight},${payload.contentBottom})"
                )
                Bundle().apply { putBoolean("ok", true) }
            }

            METHOD_DISMISS_ACTIVE_OVERLAY -> {
                if (!isPrivilegedUid()) {
                    return Bundle().apply { putBoolean("ok", false) }
                }
                val appCtx = ctx.applicationContext ?: ctx
                val latch = java.util.concurrent.CountDownLatch(1)
                var handled = false
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    handled = runCatching {
                        com.hyperhalo.overlay.PortalOverlayController.getInstance(appCtx)
                            .handleSystemBackPress()
                    }.getOrDefault(false)
                    latch.countDown()
                }
                runCatching { latch.await(300L, java.util.concurrent.TimeUnit.MILLISECONDS) }
                Bundle().apply {
                    putBoolean("ok", true)
                    putBoolean("handled", handled)
                }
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

        if (!filename.startsWith("cap_") &&
            !filename.startsWith("MVIMG_") &&
            !filename.startsWith("mvimg_") &&
            !isPrivilegedUid()
        ) {
            throw SecurityException("Rejected non-capture filename: $filename")
        }
        val dir = captureDir(ctx)
        val file = File(dir, filename)
        if (!canAccessCapture(
                captureOwners[filename]?.uid,
                Binder.getCallingUid(),
                isPrivilegedUid(),
                file.exists() && file.length() > 0L
            )
        ) {
            throw SecurityException("Capture file owned by another caller: $filename")
        }
        if (!file.exists()) {
            pruneOldCaptures(dir)
            // Bind first writer when allocation record was lost (e.g. provider process restart).
            if (captureOwners[filename] == null) registerCaptureOwner(filename, Binder.getCallingUid())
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
        const val METHOD_GESTURE_BAR_CHARGE_START = "gesture_bar_charge_start"
        const val METHOD_BAROMETER_PRESS_FEEDBACK = "barometer_press_feedback"
        const val METHOD_BAROMETER_PRESS_CANCEL = "barometer_press_cancel"
        const val METHOD_BAROMETER_DIRECT_CAPTURE = "barometer_direct_capture"
        const val METHOD_BAROMETER_DIRECT_CAPTURE_MISS = "barometer_direct_capture_miss"
        const val METHOD_GESTURE_BAR_CHARGE_CANCEL = "gesture_bar_charge_cancel"
        const val METHOD_ALLOC_SCREEN_CAPTURE = "alloc_screen_capture"
        const val METHOD_OPEN_SCREEN_CAPTURE = "open_screen_capture"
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
        const val METHOD_DISMISS_ACTIVE_OVERLAY = "dismiss_active_overlay"
        const val ACTION_OVERLAY_BACK_STATE = "com.hyperhalo.INTERNAL_OVERLAY_BACK_STATE"

        const val KEY_FILENAME = "filename"
        const val KEY_IMAGE_PATH = "image_path"
        const val KEY_PATH = KEY_IMAGE_PATH
        const val KEY_WRITE_URI = "write_uri"
        const val KEY_ALLOWED = "allowed"
        const val KEY_CHARGE_DURATION_MS = "charge_duration_ms"
        const val KEY_CAPTURED = "captured"
        const val KEY_TOKEN = "token"
        const val KEY_HAS_STASH = "has_stash"
        const val KEY_HOST_PKG = "host_pkg"
        const val KEY_HOST_MESSENGER = "host_messenger"
        const val KEY_RESUMED = "resumed"
        const val KEY_REJECTED_BY_POLICY = "rejected_by_policy"
        const val KEY_CALLER_MAIN_THREAD = "caller_main_thread"
        const val KEY_PRESS_PROGRESS = "press_progress"
        const val KEY_PRESS_GENERATION = "press_generation"
        const val KEY_IS_REPRESS = "is_repress"
        const val KEY_IS_SECONDARY = "is_secondary"
        const val KEY_ANIMATE = "animate"

        internal const val OWNER_BY_PACKAGE = -1
        private const val MAX_CAPTURE_OWNERS = 128
        private const val CAPTURE_OWNER_TTL_MS = 120_000L
        internal const val RECENT_MEDIA_TTL_MS = 5500L
        internal const val PENDING_MEDIA_MAX_AGE_MS = 5500L
        internal const val PENDING_WAIT_TIMEOUT_MS = 3000L
        internal const val ON_DEMAND_WAIT_TIMEOUT_MS = 3000L
        internal const val MAIN_THREAD_MAX_WAIT_TIMEOUT_MS = 350L
        private const val MISSING_COORD_MAX_AGE_MS = 1200L
        internal const val PRUNE_MIN_INTERVAL_MS = 30_000L
        internal const val PRUNE_CALL_STRIDE = 8
        private data class ResumedHost(val pkg: String, val uptimeMs: Long)
        private data class CaptureOwner(val uid: Int, val allocatedAtMs: Long)

        internal val ON_DEMAND_ANIMATED_PKGS = setOf(
            "com.xingin.xhs",
            "com.ss.android.ugc.aweme",
            "com.ss.android.ugc.aweme.lite",
            "com.coolapk.market",
            "com.tencent.mm",
            "com.tencent.tim",
            "com.twitter.android"
        )

        internal fun isOnDemandAnimatedPackage(pkg: String): Boolean = pkg in ON_DEMAND_ANIMATED_PKGS

        internal fun shouldAcceptCacheRecentMedia(
            pendingToken: String?,
            incomingToken: String
        ): Boolean = !(pendingToken != null && incomingToken.isNotBlank() && pendingToken != incomingToken)
        private val TRUSTED_BRIDGE_PKGS = setOf("com.miui.contentextension", NativeSidebarGeometry.SECURITY_CENTER_PKG)
        private val CAPTURE_NAME_REGEX = Regex("""^(cap|scr|capture|crop|mvimg|MVIMG)_\d+(?:_\d+)?\.(jpg|png|gif|webp|heic|heif|avif)$""")
        private val ALLOWED_WRITE_MODES = setOf("w", "wt")
        private val ALLOWED_IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heif", "heic", "avif")
        private val SHARED_MEDIA_PATH_REGEX = Regex(
            """^/storage/emulated/\d+/(?:DCIM|Pictures|Download|Downloads|Movies|Documents|MIUI|Tencent|Android/media)/.+""",
            RegexOption.IGNORE_CASE
        )
        private val captureSeq = AtomicLong(0L)
        private val pruneLock = Any()
        private val pruneInFlight = AtomicBoolean(false)
        private val pruneCallsSinceLast = AtomicInteger(0)
        @Volatile
        private var lastPruneUptimeMs: Long = 0L
        private val pruneExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "HyperHalo-PruneCaptures").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
        private val captureOwners = ConcurrentHashMap<String, CaptureOwner>()
        private val pinnedCaptureNames = ConcurrentHashMap<String, AtomicInteger>()

        fun retainActiveCapturePaths(paths: Collection<String>) {
            for (raw in paths) {
                val name = raw.trim().takeIf { it.isNotEmpty() }?.let { File(it).name } ?: continue
                if (name.isEmpty()) continue
                pinnedCaptureNames.compute(name) { _, prev ->
                    (prev ?: AtomicInteger(0)).apply { incrementAndGet() }
                }
            }
        }

        fun releaseActiveCapturePaths(paths: Collection<String>) {
            for (raw in paths) {
                val name = raw.trim().takeIf { it.isNotEmpty() }?.let { File(it).name } ?: continue
                if (name.isEmpty()) continue
                pinnedCaptureNames.computeIfPresent(name) { _, count ->
                    if (count.decrementAndGet() <= 0) null else count
                }
            }
        }

        internal fun isCaptureFilePinned(filename: String): Boolean =
            (pinnedCaptureNames[filename]?.get() ?: 0) > 0

        internal fun clearPinnedCapturePathsForTest() {
            pinnedCaptureNames.clear()
        }

        private val hostMessengers = ConcurrentHashMap<String, Messenger>()
        @Volatile
        private var latestResumedHost = ResumedHost("", 0L)

        private fun policyRejected(): Bundle = Bundle().apply {
            putBoolean("ok", false)
            putBoolean(KEY_REJECTED_BY_POLICY, true)
        }

        private fun registerCaptureOwner(filename: String, uid: Int) {
            if (captureOwners.size >= MAX_CAPTURE_OWNERS) {
                val cutoff = SystemClock.uptimeMillis() - CAPTURE_OWNER_TTL_MS
                captureOwners.entries.removeIf { it.value.allocatedAtMs < cutoff }
                if (captureOwners.size >= MAX_CAPTURE_OWNERS) {
                    val oldest = captureOwners.entries.minByOrNull { it.value.allocatedAtMs }?.key
                    if (oldest != null) captureOwners.remove(oldest)
                }
            }
            captureOwners[filename] = CaptureOwner(uid, SystemClock.uptimeMillis())
        }

        internal fun canAccessCapture(
            ownerUid: Int?,
            callerUid: Int,
            callerIsPrivileged: Boolean,
            fileHasContent: Boolean
        ): Boolean {
            if (callerIsPrivileged) return true
            if (ownerUid != null) return ownerUid == callerUid
            // If ownership record is missing (e.g. after provider process restart),
            // never let an unknown caller overwrite/truncate an already-populated capture file.
            return !fileHasContent
        }

        private fun isCaptureImageReadableByCaller(context: Context, rawPath: String): Boolean {
            if (isTrustedBridgeCaller(context)) return true
            val appCtx = context.applicationContext ?: context
            val portalDir = runCatching {
                File(appCtx.cacheDir, "portal_images").canonicalPath.trimEnd(File.separatorChar) + File.separator
            }.getOrNull() ?: return false
            val stashDir = runCatching {
                File(appCtx.cacheDir, TransferStationStore.STASH_DIR_NAME).canonicalPath.trimEnd(File.separatorChar) + File.separator
            }.getOrNull() ?: return false
            val canonical = runCatching { File(rawPath.trim()).canonicalPath }.getOrNull() ?: return false
            // Never let untrusted third-party apps reference HyperHalo's transfer_stash items.
            if (canonical.startsWith(stashDir)) return false
            if (!canonical.startsWith(portalDir)) return true
            val filename = File(canonical).name
            // Fail closed when no ownership record exists (protects scr_*.jpg, share_*, qr_scan_*).
            val owner = captureOwners[filename] ?: return false
            return owner.uid == Binder.getCallingUid()
        }

        internal fun isMediaOwnerAllowed(
            ownerUid: Int,
            ownerPkg: String,
            callerUid: Int,
            callerPkgs: Set<String>,
            callerIsPrivileged: Boolean
        ): Boolean {
            if (callerIsPrivileged) return true
            if (ownerUid != OWNER_BY_PACKAGE) {
                return ownerUid == callerUid
            }
            return ownerPkg.isNotBlank() && ownerPkg in callerPkgs
        }

        private fun isMediaSlotHeldByOther(callerUid: Int, callerPkgs: Set<String>): Boolean {
            val now = SystemClock.uptimeMillis()
            pendingMediaEntry?.let { pending ->
                if (now - pending.timestampMs > PENDING_MEDIA_MAX_AGE_MS) {
                    pendingMediaEntry = null
                } else if (!isMediaOwnerAllowed(pending.ownerUid, pending.sourcePkg, callerUid, callerPkgs, false)) {
                    return true
                }
            }
            recentMediaEntry?.let { recent ->
                if (now - recent.timestampMs > RECENT_MEDIA_TTL_MS) {
                    recentMediaEntry = null
                } else if (!isMediaOwnerAllowed(recent.ownerUid, recent.sourcePkg, callerUid, callerPkgs, false)) {
                    return true
                }
            }
            return false
        }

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
         * Allowlist-only check for image paths passed across IPC or exposed via share/gallery.
         * Explicitly rejects `/data/user_de/...`, other app private directories, `shared_prefs`,
         * `databases`, `files`, `cache/logs`, `session_index*`, non-image extensions, and
         * directory-traversal / symlink escapes.
         */
        fun isAllowedImagePath(context: Context, rawPath: String?): Boolean {
            val appCtx = context.applicationContext ?: context
            val cacheDir = appCtx.cacheDir ?: return false
            val portalDir = File(cacheDir, "portal_images")
            val stashDir = File(cacheDir, TransferStationStore.STASH_DIR_NAME)
            return isAllowedImagePathForRoots(rawPath, portalDir, stashDir)
        }

        internal fun isAllowedImagePathForRoots(
            rawPath: String?,
            portalDir: File,
            stashDir: File,
            checkFileExists: Boolean = true
        ): Boolean {
            val path = rawPath?.trim().orEmpty()
            if (path.isEmpty() || '\u0000' in path) return false
            return runCatching {
                val file = File(path)
                if (checkFileExists && (!file.exists() || !file.isFile)) return@runCatching false
                val canonical = file.canonicalPath
                val canonicalFile = File(canonical)
                val ext = canonicalFile.extension.lowercase()
                if (ext !in ALLOWED_IMAGE_EXTENSIONS) return@runCatching false

                val portalPrefix = portalDir.canonicalPath.trimEnd(File.separatorChar) + File.separator
                if (canonical.startsWith(portalPrefix)) return@runCatching true

                val stashPrefix = stashDir.canonicalPath.trimEnd(File.separatorChar) + File.separator
                if (canonical.startsWith(stashPrefix)) {
                    val name = canonicalFile.name
                    return@runCatching !name.startsWith("session_index")
                }

                // Only controlled public shared-media roots are allowed outside HyperHalo's
                // own cache/portal_images and cache/transfer_stash directories.
                val normalizedUnix = canonical.replace('\\', '/')
                isAllowedSharedMediaPath(normalizedUnix)
            }.getOrDefault(false)
        }

        internal fun isAllowedSharedMediaPath(normalizedUnixPath: String): Boolean {
            if (normalizedUnixPath.isBlank() || "/.." in normalizedUnixPath || "../" in normalizedUnixPath) {
                return false
            }
            val ext = normalizedUnixPath.substringAfterLast('/', "").substringAfterLast('.', "").lowercase()
            if (ext !in ALLOWED_IMAGE_EXTENSIONS) return false
            return SHARED_MEDIA_PATH_REGEX.matches(normalizedUnixPath)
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

        internal fun resolveConsumeWaitTimeoutMs(
            triggeredOnDemand: Boolean,
            callerOnMainThread: Boolean
        ): Long {
            val base = if (triggeredOnDemand) ON_DEMAND_WAIT_TIMEOUT_MS else PENDING_WAIT_TIMEOUT_MS
            return if (callerOnMainThread) minOf(base, MAIN_THREAD_MAX_WAIT_TIMEOUT_MS) else base
        }

        internal fun shouldTriggerPrune(
            nowMs: Long,
            lastPruneMs: Long,
            callsSinceLastPrune: Int,
            minIntervalMs: Long = PRUNE_MIN_INTERVAL_MS,
            callStride: Int = PRUNE_CALL_STRIDE
        ): Boolean {
            if (lastPruneMs <= 0L) return true
            if (nowMs - lastPruneMs >= minIntervalMs) return true
            return callsSinceLastPrune >= callStride
        }

        internal fun resetPruneThrottleForTest() {
            lastPruneUptimeMs = 0L
            pruneCallsSinceLast.set(0)
            pruneInFlight.set(false)
        }

        fun captureDir(context: android.content.Context): File =
            File(context.cacheDir, "portal_images").apply { mkdirs() }

        fun pruneOldCaptures(dir: File, maxFiles: Int = 28) {
            pruneOldCapturesAsync(dir, maxFiles)
        }

        fun pruneOldCapturesAsync(dir: File, maxFiles: Int = 28) {
            val now = runCatching { SystemClock.uptimeMillis() }.getOrElse { System.currentTimeMillis() }
            val calls = pruneCallsSinceLast.incrementAndGet()
            if (!shouldTriggerPrune(now, lastPruneUptimeMs, calls)) return
            if (!pruneInFlight.compareAndSet(false, true)) return
            lastPruneUptimeMs = now
            pruneCallsSinceLast.set(0)
            runCatching {
                pruneExecutor.execute {
                    try {
                        pruneOldCapturesSync(dir, maxFiles)
                    } finally {
                        pruneInFlight.set(false)
                    }
                }
            }.onFailure {
                pruneInFlight.set(false)
            }
        }

        internal fun pruneOldCapturesSync(dir: File, maxFiles: Int = 28) {
            synchronized(pruneLock) {
                val files = dir.listFiles()?.sortedByDescending { it.lastModified() } ?: return
                if (files.size > maxFiles) {
                    val now = System.currentTimeMillis()
                    files.drop(maxFiles).forEach { file ->
                        if (isCaptureFilePinned(file.name)) return@forEach
                        if (now - file.lastModified() >= 10_000L) {
                            if (runCatching { file.delete() }.getOrDefault(false)) {
                                captureOwners.remove(file.name)
                            }
                        }
                    }
                }
            }
        }
    }
}
