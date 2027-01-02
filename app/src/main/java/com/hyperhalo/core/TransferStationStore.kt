package com.hyperhalo.core

import android.content.Context
import android.os.Looper
import android.os.UserManager
import android.provider.Settings
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class StashItemKind {
    TEXT,
    IMAGE
}

data class StashItem(
    val id: Long,
    val kind: StashItemKind,
    val text: String = "",
    val imagePath: String? = null,
    val payloadType: PayloadType = PayloadType.TEXT,
    val mimeType: String = "text/plain",
    val sourcePackage: String = "",
    val createdAtMs: Long = System.currentTimeMillis()
)

/**
 * Ephemeral in-memory Transfer Station store with private temporary image cache.
 * Never writes to MediaStore/Gallery or persists history to SharedPreferences.
 */
object TransferStationStore {

    const val MAX_ITEMS = 20
    private const val DEDUP_WINDOW_MS = 800L
    const val STASH_DIR_NAME = "transfer_stash"
    private const val SESSION_INDEX_FILE = "session_index.tsv"
    private const val SESSION_HEADER_PREFIX = "v1\t"

    private val lock = Any()
    private val seq = AtomicLong(1L)
    private val persistVersion = AtomicLong(0L)
    private val backing = mutableListOf<StashItem>()
    private val initialized = AtomicBoolean(false)
    @Volatile
    private var appContextRef: Context? = null
    private val listeners = CopyOnWriteArrayList<(List<StashItem>) -> Unit>()
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HyperHalo-StashIO").apply { isDaemon = true }
    }

    private fun runIoAsync(block: () -> Unit) {
        runCatching { ioExecutor.execute { runCatching(block) } }
    }

    private fun isMainThread(): Boolean =
        runCatching { Looper.myLooper() == Looper.getMainLooper() }.getOrDefault(false)

    internal fun buildStashImageFileName(
        id: Long,
        nowMs: Long,
        ext: String,
        isLivePhoto: Boolean
    ): String {
        return if (isLivePhoto) {
            "MVIMG_stash_${id}_${nowMs}.jpg"
        } else {
            val safeExt = ext.lowercase(Locale.ROOT).ifBlank { "jpg" }
            "stash_${id}_${nowMs}.$safeExt"
        }
    }

    internal fun inferInitialImageFormat(
        payloadType: PayloadType,
        fileName: String,
        ext: String
    ): GallerySaver.ImageFormat {
        val lowerExt = ext.lowercase(Locale.ROOT)
        val isMvimg = payloadType == PayloadType.LIVE_PHOTO ||
            fileName.startsWith("MVIMG_", ignoreCase = true)
        if (isMvimg) {
            return GallerySaver.ImageFormat(
                ext = "jpg",
                mimeType = "image/jpeg",
                isAnimated = false,
                isLivePhoto = true
            )
        }
        if (payloadType == PayloadType.GIF || lowerExt == "gif") {
            return GallerySaver.ImageFormat(
                ext = "gif",
                mimeType = "image/gif",
                isAnimated = true
            )
        }
        return when (lowerExt) {
            "png" -> GallerySaver.ImageFormat(ext = "png", mimeType = "image/png", isAnimated = false)
            "webp" -> GallerySaver.ImageFormat(ext = "webp", mimeType = "image/webp", isAnimated = false)
            else -> GallerySaver.ImageFormat(ext = "jpg", mimeType = "image/jpeg", isAnimated = false)
        }
    }

    /**
     * Links [src] to [dst] via a zero-copy filesystem hardlink when possible, falling back
     * to buffered stream copy across filesystems or on restricted environments.
     */
    internal fun linkOrCopyFile(
        src: File,
        dst: File,
        preferHardLink: Boolean = true
    ): Boolean {
        if (!src.isFile || src.length() <= 0L) return false
        val sameFile = runCatching {
            dst.exists() && src.canonicalPath == dst.canonicalPath
        }.getOrDefault(false)
        if (sameFile) {
            runCatching { dst.setLastModified(System.currentTimeMillis()) }
            return true
        }
        dst.parentFile?.mkdirs()
        if (dst.exists()) {
            runCatching { dst.delete() }
        }
        if (preferHardLink) {
            val linkedAndFresh = runCatching {
                Files.createLink(dst.toPath(), src.toPath())
                if (!dst.exists() || dst.length() <= 0L) return@runCatching false
                // Refresh mtime so downstream LRU/10s orphan pruners never delete a newly linked
                // file that inherited an old source inode timestamp. Fall back to copy if denied.
                val touched = dst.setLastModified(System.currentTimeMillis())
                if (!touched) {
                    runCatching { dst.delete() }
                }
                touched
            }.getOrDefault(false)
            if (linkedAndFresh) return true
        }
        return runCatching {
            src.inputStream().use { input ->
                dst.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            dst.exists() && dst.length() > 0L
        }.onFailure {
            runCatching { dst.delete() }
        }.getOrDefault(false)
    }

    internal data class DecodedSession(
        val bootCount: Int,
        val nextSeq: Long,
        val items: List<StashItem>
    )

    internal fun encodeSessionIndex(
        bootCount: Int,
        nextSeq: Long,
        items: List<StashItem>
    ): String {
        val encoder = Base64.getEncoder().withoutPadding()
        fun b64(value: String): String = encoder.encodeToString(value.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder()
        sb.append("v1\t").append(bootCount).append('\t').append(nextSeq).append('\n')
        for (item in items) {
            sb.append(item.id).append('\t')
                .append(item.kind.name).append('\t')
                .append(item.payloadType.name).append('\t')
                .append(item.createdAtMs).append('\t')
                .append(b64(item.mimeType)).append('\t')
                .append(b64(item.sourcePackage)).append('\t')
                .append(b64(item.imagePath.orEmpty())).append('\t')
                .append(b64(item.text))
                .append('\n')
        }
        return sb.toString()
    }

    internal fun decodeSessionIndex(raw: String): DecodedSession? {
        if (raw.isBlank()) return null
        val lines = raw.lineSequence().filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return null
        val header = lines[0]
        if (!header.startsWith(SESSION_HEADER_PREFIX)) return null
        val headerParts = header.split('\t')
        if (headerParts.size != 3) return null
        val bootCount = headerParts[1].toIntOrNull() ?: return null
        val nextSeq = headerParts[2].toLongOrNull()?.coerceAtLeast(1L) ?: return null
        val decoder = Base64.getDecoder()
        fun unb64(value: String): String? =
            if (value.isEmpty()) "" else runCatching {
                String(decoder.decode(value), Charsets.UTF_8)
            }.getOrNull()

        val items = mutableListOf<StashItem>()
        for (i in 1 until lines.size) {
            val cols = lines[i].split('\t')
            if (cols.size != 8) return null
            val id = cols[0].toLongOrNull() ?: return null
            val kind = runCatching { StashItemKind.valueOf(cols[1]) }.getOrNull() ?: return null
            val payloadType = runCatching { PayloadType.valueOf(cols[2]) }.getOrNull() ?: return null
            val createdAtMs = cols[3].toLongOrNull() ?: return null
            val mimeType = unb64(cols[4]) ?: return null
            val sourcePkg = unb64(cols[5]) ?: return null
            val imagePathRaw = unb64(cols[6]) ?: return null
            val text = unb64(cols[7]) ?: return null
            items.add(
                StashItem(
                    id = id,
                    kind = kind,
                    text = text,
                    imagePath = imagePathRaw.ifEmpty { null },
                    payloadType = payloadType,
                    mimeType = mimeType,
                    sourcePackage = sourcePkg,
                    createdAtMs = createdAtMs
                )
            )
        }
        return DecodedSession(bootCount = bootCount, nextSeq = nextSeq, items = items)
    }

    fun init(context: Context) {
        val appCtx = context.applicationContext ?: context
        appContextRef = appCtx
        val unlocked = runCatching {
            appCtx.getSystemService(UserManager::class.java)?.isUserUnlocked ?: true
        }.getOrDefault(true)
        if (!unlocked) return
        if (!initialized.compareAndSet(false, true)) return

        runCatching {
            val currentBoot = readBootCount(appCtx)
            val indexFile = sessionIndexFile(appCtx)
            if (!indexFile.exists() || !indexFile.isFile) {
                runIoAsync { cleanOrphanFiles(appCtx) }
                return@runCatching
            }
            val raw = runCatching { indexFile.readText(Charsets.UTF_8) }.getOrNull()
            val decoded = raw?.let { decodeSessionIndex(it) }
            if (decoded == null || decoded.bootCount != currentBoot) {
                runIoAsync { cleanOrphanFiles(appCtx) }
                return@runCatching
            }

            val validItems = decoded.items.filter { item ->
                when (item.kind) {
                    StashItemKind.TEXT -> item.text.isNotBlank()
                    StashItemKind.IMAGE -> {
                        val p = item.imagePath
                        !p.isNullOrBlank() && File(p).let { it.exists() && it.length() > 0L }
                    }
                }
            }
            val dropped = if (validItems.size > MAX_ITEMS) {
                validItems.dropLast(MAX_ITEMS)
            } else {
                emptyList()
            }
            val trimmed = if (validItems.size > MAX_ITEMS) {
                validItems.takeLast(MAX_ITEMS)
            } else {
                validItems
            }
            val maxId = trimmed.maxOfOrNull { it.id } ?: 0L
            val nextSeqVal = maxOf(decoded.nextSeq, maxId + 1L, 1L)
            var snapshot: List<StashItem> = emptyList()
            var restoredAny = false
            synchronized(lock) {
                if (backing.isEmpty() && trimmed.isNotEmpty()) {
                    backing.addAll(trimmed)
                    snapshot = backing.toList()
                    restoredAny = true
                } else {
                    snapshot = backing.toList()
                }
                if (seq.get() < nextSeqVal) {
                    seq.set(nextSeqVal)
                }
                if (trimmed.size != decoded.items.size && (restoredAny || snapshot.isNotEmpty())) {
                    enqueuePersistLocked(appCtx, snapshot)
                }
            }
            if (dropped.isNotEmpty()) {
                runIoAsync { dropped.forEach { deleteTempFile(it) } }
            }
            if (restoredAny) {
                notifyListeners(snapshot)
            }
        }
    }

    private fun readBootCount(context: Context): Int = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
    }.getOrDefault(0)

    private fun sessionIndexFile(context: Context): File =
        File(File(context.cacheDir, STASH_DIR_NAME), SESSION_INDEX_FILE)

    private fun persistSession(context: Context?, snapshot: List<StashItem>, expectedVersion: Long = Long.MAX_VALUE) {
        if (expectedVersion != Long.MAX_VALUE && expectedVersion < persistVersion.get()) {
            return
        }
        val ctx = context?.applicationContext ?: context ?: appContextRef ?: return
        runCatching {
            val indexFile = sessionIndexFile(ctx)
            if (snapshot.isEmpty()) {
                if (indexFile.exists()) indexFile.delete()
                val tmp = File(indexFile.parentFile, "$SESSION_INDEX_FILE.tmp")
                if (tmp.exists()) tmp.delete()
                return
            }
            val dir = stashDir(ctx)
            val tmp = File(dir, "$SESSION_INDEX_FILE.tmp")
            val content = encodeSessionIndex(
                bootCount = readBootCount(ctx),
                nextSeq = seq.get(),
                items = snapshot
            )
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(indexFile)) {
                indexFile.writeText(content, Charsets.UTF_8)
                runCatching { tmp.delete() }
            }
        }
    }

    fun stashDir(context: Context): File =
        File(context.cacheDir, STASH_DIR_NAME).apply { mkdirs() }

    fun addListener(listener: (List<StashItem>) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (List<StashItem>) -> Unit) {
        listeners.remove(listener)
    }

    fun items(): List<StashItem> = synchronized(lock) { backing.toList() }

    fun count(): Int = synchronized(lock) { backing.size }

    fun isEmpty(): Boolean = synchronized(lock) { backing.isEmpty() }

    private fun enqueuePersistLocked(
        context: Context?,
        snapshot: List<StashItem>,
        evicted: List<StashItem> = emptyList(),
        cleanIfEmpty: Boolean = false
    ) {
        val version = persistVersion.incrementAndGet()
        val appCtx = context?.applicationContext ?: context ?: appContextRef
        runIoAsync {
            evicted.forEach { deleteTempFile(it) }
            if (cleanIfEmpty && snapshot.isEmpty() && appCtx != null) {
                if (version >= persistVersion.get()) {
                    cleanOrphanFiles(appCtx)
                }
            } else {
                persistSession(appCtx, snapshot, expectedVersion = version)
            }
        }
    }

    internal enum class ImageDedupDecision {
        DISTINCT,
        DUPLICATE,
        UPGRADE_EXISTING
    }

    private fun mediaRichnessRank(type: PayloadType): Int = when (type) {
        PayloadType.LIVE_PHOTO -> 3
        PayloadType.GIF -> 2
        else -> 1
    }

    internal fun decideImageDedup(
        existingType: PayloadType,
        incomingType: PayloadType,
        existingFp: ImageDeduplicator.ImageFingerprint,
        incomingFp: ImageDeduplicator.ImageFingerprint,
        existingBytes: Long = 0L,
        incomingBytes: Long = 0L
    ): ImageDedupDecision {
        if (!existingFp.byteHashHex.isNullOrBlank() && existingFp.byteHashHex == incomingFp.byteHashHex) {
            return ImageDedupDecision.DUPLICATE
        }
        val ha = existingFp.dHash
        val hb = incomingFp.dHash
        if (ha == null || hb == null || ImageDeduplicator.hammingDistance(ha, hb) > ImageDeduplicator.DEFAULT_MAX_HAMMING_DISTANCE) {
            return ImageDedupDecision.DISTINCT
        }
        val existingRank = mediaRichnessRank(existingType)
        val incomingRank = mediaRichnessRank(incomingType)
        // Two different GIFs or Live Photos that happen to share an identical first frame must not collapse.
        if (existingRank >= 2 && incomingRank >= 2) {
            return ImageDedupDecision.DISTINCT
        }
        if (incomingRank > existingRank) {
            return ImageDedupDecision.UPGRADE_EXISTING
        }
        // Static thumbnail -> much sharper original upgrade.
        if (existingRank == 1 && incomingRank == 1 &&
            existingBytes > 0L && incomingBytes > 0L &&
            incomingBytes >= (existingBytes * 1.35).toLong()
        ) {
            return ImageDedupDecision.UPGRADE_EXISTING
        }
        return ImageDedupDecision.DUPLICATE
    }

    internal fun findMatchingImage(
        imagePath: String,
        incomingType: PayloadType
    ): Pair<StashItem, ImageDedupDecision>? {
        val src = File(imagePath)
        if (!src.isFile || src.length() <= 0L) return null
        val incomingFp = ImageDeduplicator.computeForFile(src)
        if (incomingFp.byteHashHex == null && incomingFp.dHash == null) return null
        val incomingLen = src.length()
        val snapshot = synchronized(lock) { backing.filter { it.kind == StashItemKind.IMAGE && !it.imagePath.isNullOrBlank() } }
        for (existing in snapshot) {
            val existingFile = File(existing.imagePath ?: continue)
            if (!existingFile.isFile || existingFile.length() <= 0L) continue
            val existingFp = ImageDeduplicator.computeForFile(existingFile)
            val decision = decideImageDedup(
                existingType = existing.payloadType,
                incomingType = incomingType,
                existingFp = existingFp,
                incomingFp = incomingFp,
                existingBytes = existingFile.length(),
                incomingBytes = incomingLen
            )
            if (decision != ImageDedupDecision.DISTINCT) {
                return existing to decision
            }
        }
        return null
    }

    fun findDuplicateImage(imagePath: String): StashItem? {
        val match = findMatchingImage(imagePath, PayloadType.IMAGE) ?: return null
        return if (match.second == ImageDedupDecision.DUPLICATE) match.first else null
    }

    fun addFromPayload(context: Context, payload: PortalPayload): StashItem? =
        addFromPayloadWithStatus(context, payload).first

    fun addFromPayloadWithStatus(context: Context, payload: PortalPayload): Pair<StashItem?, Boolean> {
        init(context)
        val isImage = payload.hasImage && (
            payload.type in setOf(
                PayloadType.IMAGE,
                PayloadType.SCREENSHOT,
                PayloadType.GIF,
                PayloadType.LIVE_PHOTO
            ) || payload.isMixed
        )

        if (isImage) {
            val src = File(payload.imagePath!!)
            if (!src.exists() || src.length() <= 0L) return null to false
            val onMainThread = isMainThread()
            val format = if (onMainThread) {
                inferInitialImageFormat(payload.type, src.name, src.extension)
            } else {
                GallerySaver.detectFileFormat(src)
            }
            val effectiveType = when {
                format.isAnimated -> PayloadType.GIF
                format.isLivePhoto -> PayloadType.LIVE_PHOTO
                else -> payload.type
            }
            val incomingCaption = payload.text.trim()
            val appCtx = context.applicationContext ?: context
            findMatchingImage(src.absolutePath, effectiveType)?.let { (existing, decision) ->
                if (decision == ImageDedupDecision.DUPLICATE) {
                    if (incomingCaption.isNotBlank() && existing.text.isBlank()) {
                        var updatedItem = existing
                        var updatedSnapshot: List<StashItem>? = null
                        synchronized(lock) {
                            val idx = backing.indexOfFirst { it.id == existing.id }
                            if (idx >= 0) {
                                updatedItem = backing[idx].copy(text = incomingCaption)
                                backing[idx] = updatedItem
                                val nextSnapshot = backing.toList()
                                updatedSnapshot = nextSnapshot
                                enqueuePersistLocked(appCtx, nextSnapshot)
                            }
                        }
                        updatedSnapshot?.let { notifyListeners(it) }
                        return updatedItem to true
                    }
                    return existing to true
                }
                // Upgrade existing lower-quality / static stash item in-place.
                val nowMs = System.currentTimeMillis()
                val oldPath = existing.imagePath
                val mergedCaption = incomingCaption.ifBlank { existing.text }
                var upgradedItem = existing.copy(
                    text = mergedCaption,
                    imagePath = src.absolutePath,
                    payloadType = effectiveType,
                    mimeType = format.mimeType,
                    sourcePackage = payload.sourcePackage.ifBlank { existing.sourcePackage }
                )
                var immediateSnapshot: List<StashItem>? = null
                synchronized(lock) {
                    val idx = backing.indexOfFirst { it.id == existing.id }
                    if (idx >= 0) {
                        backing[idx] = upgradedItem
                        val nextSnapshot = backing.toList()
                        immediateSnapshot = nextSnapshot
                        enqueuePersistLocked(appCtx, nextSnapshot)
                    }
                }
                val alreadyUnaliasedInStash = src.absolutePath.contains(STASH_DIR_NAME) &&
                    synchronized(lock) { backing.count { it.imagePath == src.absolutePath } <= 1 }
                if (!alreadyUnaliasedInStash) {
                    runIoAsync {
                        val detectedFormat = if (onMainThread) GallerySaver.detectFileFormat(src) else format
                        val refinedType = when {
                            detectedFormat.isAnimated -> PayloadType.GIF
                            detectedFormat.isLivePhoto -> PayloadType.LIVE_PHOTO
                            else -> effectiveType
                        }
                        val isLive = refinedType == PayloadType.LIVE_PHOTO ||
                            detectedFormat.isLivePhoto ||
                            src.name.startsWith("MVIMG_", ignoreCase = true)
                        val dir = stashDir(appCtx)
                        val dest = File(dir, buildStashImageFileName(existing.id, nowMs, detectedFormat.ext, isLive))
                        if (!linkOrCopyFile(src, dest)) {
                            runCatching { dest.delete() }
                            return@runIoAsync
                        }
                        var updatedSnapshot: List<StashItem>? = null
                        var keepDest = false
                        synchronized(lock) {
                            val idx = backing.indexOfFirst { it.id == existing.id }
                            if (idx >= 0) {
                                backing[idx] = backing[idx].copy(
                                    imagePath = dest.absolutePath,
                                    payloadType = refinedType,
                                    mimeType = detectedFormat.mimeType
                                )
                                val nextSnapshot = backing.toList()
                                updatedSnapshot = nextSnapshot
                                enqueuePersistLocked(appCtx, nextSnapshot)
                                keepDest = true
                            }
                        }
                        if (!keepDest) {
                            runCatching { dest.delete() }
                        } else {
                            if (!oldPath.isNullOrBlank() && oldPath != dest.absolutePath && oldPath.contains(STASH_DIR_NAME)) {
                                runCatching { File(oldPath).delete() }
                            }
                            updatedSnapshot?.let { notifyListeners(it) }
                        }
                    }
                } else if (!oldPath.isNullOrBlank() && oldPath != src.absolutePath && oldPath.contains(STASH_DIR_NAME)) {
                    runIoAsync { runCatching { File(oldPath).delete() } }
                }
                immediateSnapshot?.let { notifyListeners(it) }
                return upgradedItem to false
            }

            val id = seq.getAndIncrement()
            val nowMs = System.currentTimeMillis()
            val alreadyInStash = src.absolutePath.contains(STASH_DIR_NAME) &&
                synchronized(lock) { backing.none { it.imagePath == src.absolutePath } }
            val item = StashItem(
                id = id,
                kind = StashItemKind.IMAGE,
                text = incomingCaption,
                imagePath = src.absolutePath,
                payloadType = effectiveType,
                mimeType = format.mimeType,
                sourcePackage = payload.sourcePackage,
                createdAtMs = nowMs
            )
            val snapshot: List<StashItem>
            synchronized(lock) {
                backing.add(item)
                val evicted = mutableListOf<StashItem>()
                while (backing.size > MAX_ITEMS) {
                    evicted.add(backing.removeAt(0))
                }
                snapshot = backing.toList()
                enqueuePersistLocked(appCtx, snapshot, evicted)
            }
            if (!alreadyInStash) {
                runIoAsync {
                    val detectedFormat = if (onMainThread) GallerySaver.detectFileFormat(src) else format
                    val refinedType = when {
                        detectedFormat.isAnimated -> PayloadType.GIF
                        detectedFormat.isLivePhoto -> PayloadType.LIVE_PHOTO
                        else -> effectiveType
                    }
                    val isLive = refinedType == PayloadType.LIVE_PHOTO ||
                        detectedFormat.isLivePhoto ||
                        src.name.startsWith("MVIMG_", ignoreCase = true)
                    val dir = stashDir(appCtx)
                    val dest = File(dir, buildStashImageFileName(id, nowMs, detectedFormat.ext, isLive))
                    val staged = linkOrCopyFile(src, dest)
                    if (!staged) {
                        runCatching { dest.delete() }
                        return@runIoAsync
                    }
                    var updatedSnapshot: List<StashItem>? = null
                    var keepDest = false
                    synchronized(lock) {
                        val idx = backing.indexOfFirst { it.id == id }
                        if (idx >= 0) {
                            backing[idx] = backing[idx].copy(
                                imagePath = dest.absolutePath,
                                payloadType = refinedType,
                                mimeType = detectedFormat.mimeType
                            )
                            val nextSnapshot = backing.toList()
                            updatedSnapshot = nextSnapshot
                            enqueuePersistLocked(appCtx, nextSnapshot)
                            keepDest = true
                        }
                    }
                    if (!keepDest) {
                        runCatching { dest.delete() }
                    } else {
                        updatedSnapshot?.let { notifyListeners(it) }
                    }
                }
            } else if (onMainThread && payload.type == PayloadType.IMAGE) {
                runIoAsync {
                    val detectedFormat = GallerySaver.detectFileFormat(src)
                    val refinedType = when {
                        detectedFormat.isAnimated -> PayloadType.GIF
                        detectedFormat.isLivePhoto -> PayloadType.LIVE_PHOTO
                        else -> effectiveType
                    }
                    if (refinedType == effectiveType && detectedFormat.mimeType == format.mimeType) {
                        return@runIoAsync
                    }
                    var updatedSnapshot: List<StashItem>? = null
                    synchronized(lock) {
                        val idx = backing.indexOfFirst { it.id == id }
                        if (idx >= 0) {
                            backing[idx] = backing[idx].copy(
                                payloadType = refinedType,
                                mimeType = detectedFormat.mimeType
                            )
                            val nextSnapshot = backing.toList()
                            updatedSnapshot = nextSnapshot
                            enqueuePersistLocked(appCtx, nextSnapshot)
                        }
                    }
                    updatedSnapshot?.let { notifyListeners(it) }
                }
            }
            notifyListeners(snapshot)
            return item to false
        }

        val textType = if (payload.type == PayloadType.LINK) PayloadType.LINK else PayloadType.TEXT
        return addTextWithStatus(
            text = payload.text,
            sourcePackage = payload.sourcePackage,
            payloadType = textType
        )
    }

    fun addText(
        text: String,
        sourcePackage: String = "",
        nowMs: Long = System.currentTimeMillis(),
        payloadType: PayloadType = PayloadType.TEXT
    ): StashItem? {
        val (item, isDup) = addTextWithStatus(
            text = text,
            sourcePackage = sourcePackage,
            nowMs = nowMs,
            payloadType = payloadType
        )
        return if (isDup) null else item
    }

    fun addTextWithStatus(
        text: String,
        sourcePackage: String = "",
        nowMs: Long = System.currentTimeMillis(),
        payloadType: PayloadType = PayloadType.TEXT
    ): Pair<StashItem?, Boolean> {
        val clean = text.trim()
        if (clean.isEmpty()) return null to false

        val added: StashItem
        val snapshot: List<StashItem>
        synchronized(lock) {
            val last = backing.lastOrNull()
            if (last != null &&
                last.kind == StashItemKind.TEXT &&
                last.text == clean &&
                (nowMs - last.createdAtMs) in 0L..DEDUP_WINDOW_MS
            ) {
                return last to true
            }
            val effectiveType = if (payloadType == PayloadType.LINK) PayloadType.LINK else PayloadType.TEXT
            added = StashItem(
                id = seq.getAndIncrement(),
                kind = StashItemKind.TEXT,
                text = clean,
                imagePath = null,
                payloadType = effectiveType,
                mimeType = "text/plain",
                sourcePackage = sourcePackage,
                createdAtMs = nowMs
            )
            backing.add(added)
            val evicted = mutableListOf<StashItem>()
            while (backing.size > MAX_ITEMS) {
                evicted.add(backing.removeAt(0))
            }
            snapshot = backing.toList()
            enqueuePersistLocked(appContextRef, snapshot, evicted)
        }
        notifyListeners(snapshot)
        return added to false
    }

    fun removeByIds(context: Context?, ids: Set<Long>) {
        if (ids.isEmpty()) return
        val removed = mutableListOf<StashItem>()
        val snapshot: List<StashItem>
        synchronized(lock) {
            val it = backing.iterator()
            while (it.hasNext()) {
                val item = it.next()
                if (item.id in ids) {
                    removed.add(item)
                    it.remove()
                }
            }
            if (removed.isEmpty()) return
            snapshot = backing.toList()
            enqueuePersistLocked(context, snapshot, removed, cleanIfEmpty = true)
        }
        notifyListeners(snapshot)
    }

    fun clearAll(context: Context?) {
        val removed: List<StashItem>
        synchronized(lock) {
            removed = backing.toList()
            backing.clear()
            enqueuePersistLocked(context, emptyList(), removed, cleanIfEmpty = true)
        }
        notifyListeners(emptyList())
    }

    fun mergeTexts(items: List<StashItem>, separator: String = "\n"): String {
        return items
            .mapNotNull { it.text.trim().takeIf(String::isNotEmpty) }
            .joinToString(separator)
    }

    private fun deleteTempFile(item: StashItem) {
        val path = item.imagePath ?: return
        if (path.contains(STASH_DIR_NAME)) {
            runCatching { File(path).delete() }
        }
    }

    private fun cleanOrphanFiles(context: Context) {
        val activeNames: Set<String>
        val keepIndex: Boolean
        synchronized(lock) {
            activeNames = backing.mapNotNull { it.imagePath?.let { p -> File(p).name } }.toHashSet()
            keepIndex = backing.isNotEmpty()
        }
        val now = System.currentTimeMillis()
        runCatching {
            val dir = File(context.cacheDir, STASH_DIR_NAME)
            if (dir.exists()) {
                dir.listFiles()?.forEach { file ->
                    val name = file.name
                    if (name in activeNames) return@forEach
                    if (keepIndex && name.startsWith(SESSION_INDEX_FILE)) return@forEach
                    // Guard against racing with an in-progress addFromPayload file link/copy.
                    if ((name.startsWith("stash_") || name.startsWith("MVIMG_stash_")) && now - file.lastModified() < 10_000L) return@forEach
                    runCatching { file.delete() }
                }
            }
        }
    }

    private fun notifyListeners(snapshot: List<StashItem>) {
        for (listener in listeners) {
            runCatching { listener(snapshot) }
        }
    }
}
