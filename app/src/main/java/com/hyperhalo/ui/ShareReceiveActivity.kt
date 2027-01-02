package com.hyperhalo.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import com.hyperhalo.core.GallerySaver
import com.hyperhalo.core.PayloadType
import com.hyperhalo.core.PortalBridgeProvider
import com.hyperhalo.core.PortalPayload
import com.hyperhalo.core.PortalPrefs
import com.hyperhalo.core.PortalSide
import com.hyperhalo.core.TransferStationStore
import com.hyperhalo.core.SystemToastHelper
import com.hyperhalo.core.UrlExtractor
import com.hyperhalo.overlay.PortalOverlayService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Transparent system share target ("HyperHalo 中转站") so users can forward original GIFs/images/text
 * directly from QQ, WeChat, or any app when zero-hook lossless transfer is desired.
 */
class ShareReceiveActivity : Activity() {

    companion object {
        private const val MAX_SHARED_FILE_BYTES = 32L * 1024L * 1024L
        private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        internal fun resolveSharedText(
            extraText: String?,
            extraSubject: String?,
            clipText: String?
        ): String {
            val primary = extraText?.trim().orEmpty()
            if (primary.isNotEmpty()) return primary
            val fromClip = clipText?.trim().orEmpty()
            if (fromClip.isNotEmpty()) return fromClip
            return extraSubject?.trim().orEmpty()
        }

        internal fun resolveTextPayloadType(text: String): PayloadType {
            val clean = text.trim()
            if (clean.isEmpty()) return PayloadType.TEXT
            return if (UrlExtractor.resolveDirectUrl(clean) != null) PayloadType.LINK else PayloadType.TEXT
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val appCtx = applicationContext
        PortalPrefs.init(appCtx)
        val settings = PortalPrefs.settings.value
        val incoming = intent

        var keepAliveForAsyncRead = false
        if (incoming != null && settings.moduleEnabled) {
            val action = incoming.action
            val mimeType = incoming.type.orEmpty().lowercase()
            val callerPkg = callingPackage
                ?: runCatching { referrer?.takeIf { it.scheme == "android-app" }?.host }.getOrNull()
                ?: ""
            val preferredSide = when (settings.defaultDockSide) {
                "LEFT" -> PortalSide.LEFT
                else -> PortalSide.RIGHT
            }
            val clipText = runCatching {
                incoming.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
            }.getOrNull()
            val sharedText = resolveSharedText(
                extraText = incoming.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(),
                extraSubject = incoming.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString(),
                clipText = clipText
            )

            when (action) {
                Intent.ACTION_SEND -> {
                    val streamUri = readSingleStreamUri(incoming)
                    if (streamUri != null && (mimeType.startsWith("image/") || mimeType == "*/*" || mimeType.isBlank())) {
                        // Hold the Activity alive until URI stream copy completes so Android 14+
                        // does not revoke temporary FLAG_GRANT_READ_URI_PERMISSION mid-read.
                        keepAliveForAsyncRead = true
                        ioScope.launch {
                            try {
                                val copied = copyUriToCaptureFile(appCtx, streamUri, deferPrune = false)
                                withContext(Dispatchers.Main) {
                                    if (copied != null) {
                                        val (file, payloadType) = copied
                                        PortalOverlayService.openFromBridge(
                                            appCtx,
                                            PortalPayload(
                                                type = payloadType,
                                                text = sharedText.take(8192),
                                                imagePath = file.absolutePath,
                                                sourcePackage = callerPkg,
                                                preferredSide = preferredSide,
                                                requireCharge = false
                                            )
                                        )
                                    } else {
                                        SystemToastHelper.show(appCtx, "无法读取分享的图片")
                                    }
                                }
                            } finally {
                                withContext(Dispatchers.Main) { finishSilently() }
                            }
                        }
                    } else if (sharedText.isNotBlank()) {
                        val trimmedText = sharedText.take(8192)
                        PortalOverlayService.openFromBridge(
                            appCtx,
                            PortalPayload(
                                type = resolveTextPayloadType(trimmedText),
                                text = trimmedText,
                                sourcePackage = callerPkg,
                                preferredSide = preferredSide,
                                requireCharge = false
                            )
                        )
                    }
                }

                Intent.ACTION_SEND_MULTIPLE -> {
                    val uris = readMultipleStreamUris(incoming)
                    val extraTexts = readMultipleTexts(incoming)
                    if (uris.isNotEmpty()) {
                        keepAliveForAsyncRead = true
                        ioScope.launch {
                            val pinnedPaths = ArrayList<String>(uris.size.coerceAtMost(20))
                            try {
                                val limited = uris.take(20)
                                if (limited.size == 1) {
                                    val copied = copyUriToCaptureFile(appCtx, limited[0], deferPrune = false)
                                    withContext(Dispatchers.Main) {
                                        if (copied != null) {
                                            val (file, payloadType) = copied
                                            PortalOverlayService.openFromBridge(
                                                appCtx,
                                                PortalPayload(
                                                    type = payloadType,
                                                    text = sharedText.take(8192),
                                                    imagePath = file.absolutePath,
                                                    sourcePackage = callerPkg,
                                                    preferredSide = preferredSide,
                                                    requireCharge = false
                                                )
                                            )
                                        } else {
                                            SystemToastHelper.show(appCtx, "无法读取分享的图片")
                                        }
                                    }
                                } else {
                                    var addedCount = 0
                                    var dupCount = 0
                                    for (uri in limited) {
                                        val copied = copyUriToCaptureFile(appCtx, uri, deferPrune = true) ?: continue
                                        val (file, payloadType) = copied
                                        pinnedPaths += file.absolutePath
                                        PortalBridgeProvider.retainActiveCapturePaths(listOf(file.absolutePath))
                                        val (item, isDup) = TransferStationStore.addFromPayloadWithStatus(
                                            appCtx,
                                            PortalPayload(
                                                type = payloadType,
                                                text = "",
                                                imagePath = file.absolutePath,
                                                sourcePackage = callerPkg,
                                                preferredSide = preferredSide
                                            )
                                        )
                                        if (isDup) {
                                            dupCount++
                                        } else if (item != null) {
                                            addedCount++
                                        }
                                    }
                                    if (sharedText.isNotBlank()) {
                                        val trimmedText = sharedText.take(8192)
                                        val (textItem, textDup) = TransferStationStore.addTextWithStatus(
                                            text = trimmedText,
                                            sourcePackage = callerPkg,
                                            payloadType = resolveTextPayloadType(trimmedText)
                                        )
                                        if (textDup) dupCount++ else if (textItem != null) addedCount++
                                    }
                                    PortalBridgeProvider.pruneOldCapturesAsync(PortalBridgeProvider.captureDir(appCtx))
                                    withContext(Dispatchers.Main) {
                                        when {
                                            addedCount > 0 -> SystemToastHelper.show(appCtx, "已存入中转站（新增 $addedCount 项）")
                                            dupCount > 0 -> SystemToastHelper.show(appCtx, "中转站已存在相同内容")
                                            else -> SystemToastHelper.show(appCtx, "无法读取分享的图片")
                                        }
                                    }
                                }
                            } finally {
                                if (pinnedPaths.isNotEmpty()) {
                                    PortalBridgeProvider.releaseActiveCapturePaths(pinnedPaths)
                                }
                                withContext(Dispatchers.Main) { finishSilently() }
                            }
                        }
                    } else if (extraTexts.isNotEmpty()) {
                        var addedCount = 0
                        for (entry in extraTexts.take(20)) {
                            val trimmed = entry.trim().take(8192)
                            if (trimmed.isEmpty()) continue
                            val (item, isDup) = TransferStationStore.addTextWithStatus(
                                text = trimmed,
                                sourcePackage = callerPkg,
                                payloadType = resolveTextPayloadType(trimmed)
                            )
                            if (item != null && !isDup) addedCount++
                        }
                        if (addedCount > 0) {
                            SystemToastHelper.show(appCtx, "已存入中转站（新增 $addedCount 项）")
                        }
                    }
                }
            }
        }

        if (!keepAliveForAsyncRead) {
            finishSilently()
        }
    }

    private fun finishSilently() {
        if (isFinishing || isDestroyed) return
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun readMultipleTexts(intent: Intent): List<String> {
        val list = intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT)
            ?.mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }
        if (!list.isNullOrEmpty()) return list
        val clip = intent.clipData ?: return emptyList()
        return buildList {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.text?.toString()?.trim()?.takeIf(String::isNotEmpty)?.let { add(it) }
            }
        }
    }

    private fun readSingleStreamUri(intent: Intent): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
        } ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
    }

    private fun readMultipleStreamUris(intent: Intent): List<Uri> {
        val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
        }
        if (!list.isNullOrEmpty()) return list
        val clip = intent.clipData ?: return emptyList()
        return buildList {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { add(it) }
            }
        }
    }

    private fun copyUriToCaptureFile(
        appCtx: android.content.Context,
        uri: Uri,
        deferPrune: Boolean = false
    ): Pair<File, PayloadType>? {
        return runCatching {
            val dir = PortalBridgeProvider.captureDir(appCtx)
            if (!deferPrune) {
                PortalBridgeProvider.pruneOldCaptures(dir)
            }
            val stamp = System.currentTimeMillis()
            val tempFile = File(dir, "share_tmp_${stamp}_${System.nanoTime()}.bin")
            var total = 0L
            appCtx.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_SHARED_FILE_BYTES) {
                            tempFile.delete()
                            return null
                        }
                        out.write(buf, 0, n)
                    }
                }
            } ?: return null

            if (total <= 0L || !tempFile.isFile) {
                tempFile.delete()
                return null
            }

            val format = GallerySaver.detectFileFormat(tempFile)
            val targetExt = format.ext.ifBlank { "jpg" }
            val prefix = when {
                format.isAnimated -> "share_gif"
                format.isLivePhoto -> "MVIMG_share"
                else -> "share_img"
            }
            val finalFile = File(dir, "${prefix}_${stamp}_${System.nanoTime() and 0xFFFF}.$targetExt")
            val moved = tempFile.renameTo(finalFile)
            val resolved = if (moved) finalFile else tempFile.copyTo(finalFile, overwrite = true).also { tempFile.delete() }

            val payloadType = when {
                format.isAnimated -> PayloadType.GIF
                format.isLivePhoto -> PayloadType.LIVE_PHOTO
                else -> PayloadType.IMAGE
            }
            resolved to payloadType
        }.getOrNull()
    }
}
