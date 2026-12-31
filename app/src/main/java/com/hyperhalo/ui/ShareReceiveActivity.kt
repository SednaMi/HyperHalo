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
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val appCtx = applicationContext
        PortalPrefs.init(appCtx)
        val settings = PortalPrefs.settings.value
        val incoming = intent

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

            when (action) {
                Intent.ACTION_SEND -> {
                    val streamUri = readSingleStreamUri(incoming)
                    val sharedText = incoming.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim().orEmpty()
                    if (streamUri != null && (mimeType.startsWith("image/") || mimeType == "*/*" || mimeType.isBlank())) {
                        ioScope.launch {
                            val copied = copyUriToCaptureFile(appCtx, streamUri)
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
                        }
                    } else if (sharedText.isNotBlank()) {
                        PortalOverlayService.openFromBridge(
                            appCtx,
                            PortalPayload(
                                type = PayloadType.TEXT,
                                text = sharedText.take(8192),
                                sourcePackage = callerPkg,
                                preferredSide = preferredSide,
                                requireCharge = false
                            )
                        )
                    }
                }

                Intent.ACTION_SEND_MULTIPLE -> {
                    val uris = readMultipleStreamUris(incoming)
                    if (uris.isNotEmpty()) {
                        ioScope.launch {
                            var addedCount = 0
                            var dupCount = 0
                            for (uri in uris.take(20)) {
                                val copied = copyUriToCaptureFile(appCtx, uri) ?: continue
                                val (file, payloadType) = copied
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
                            withContext(Dispatchers.Main) {
                                when {
                                    addedCount > 0 -> SystemToastHelper.show(appCtx, "已存入中转站（新增 $addedCount 项）")
                                    dupCount > 0 -> SystemToastHelper.show(appCtx, "已在缓存中")
                                    else -> SystemToastHelper.show(appCtx, "无法读取分享的图片")
                                }
                            }
                        }
                    }
                }
            }
        }

        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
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

    private fun copyUriToCaptureFile(appCtx: android.content.Context, uri: Uri): Pair<File, PayloadType>? {
        return runCatching {
            val dir = PortalBridgeProvider.captureDir(appCtx)
            PortalBridgeProvider.pruneOldCaptures(dir)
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
