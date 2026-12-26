package com.hyperhalo.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.min

/**
 * Pure-Kotlin muxer and detector for Google / HyperOS Motion Photo (`MVIMG_*.jpg`) files:
 * a standard cover JPEG with an XMP APP1 header referencing a trailing raw MP4 payload.
 */
object MotionPhotoMuxer {

    private const val XMP_NAMESPACE = "http://ns.adobe.com/xap/1.0/\u0000"
    private val XMP_HEADER_BYTES = XMP_NAMESPACE.toByteArray(Charsets.US_ASCII)
    private const val MAX_HEADER_SCAN_BYTES = 64 * 1024
    private const val MIN_MOTION_PHOTO_FILE_BYTES = 8192L
    private const val MAX_APP1_LENGTH = 65535

    private val ITEM_LENGTH_REGEX = Regex(
        """Item:Mime\s*=\s*"video/mp4"[^>]*Item:Length\s*=\s*"(\d+)"|Item:Length\s*=\s*"(\d+)"[^>]*Item:Mime\s*=\s*"video/mp4""""
    )
    private val MICRO_VIDEO_OFFSET_REGEX = Regex("""GCamera:MicroVideoOffset\s*=\s*"(\d+)"""")
    private val GENERIC_ITEM_LENGTH_REGEX = Regex("""Item:Length\s*=\s*"(\d+)"""")
    private const val MAX_MOOV_PARSE_BYTES = 2 * 1024 * 1024
    private const val MDAT_TAIL_CHECK_BYTES = 512
    private const val MDAT_TAIL_MIN_PAYLOAD = 2048L

    /**
     * Video sample-entry fourccs natively playable by Android MediaCodec & HyperOS Gallery
     * inside a Motion Photo container. Excludes proprietary/unsupported codecs such as
     * ByteDance ByteVC2 (`bvc2`), VVC (`vvc1`/`vvi1`), `rvc1`, and AV1 (`av01`).
     */
    private val PLAYABLE_VIDEO_CODECS = setOf("avc1", "avc3", "hvc1", "hev1", "mp4v")

    data class Mp4Inspection(
        val hasFtyp: Boolean = false,
        val hasMoov: Boolean = false,
        val hasMdat: Boolean = false,
        val hasVideoTrack: Boolean = false,
        val videoCodecFourcc: String? = null,
        val isGalleryPlayableCodec: Boolean = false,
        val isFragmented: Boolean = false,
        val videoSampleCount: Int = 0,
        val validByteLength: Long = 0L,
        val isTruncated: Boolean = false
    ) {
        val isPlayableMotionPhotoMp4: Boolean
            get() = hasFtyp &&
                hasMoov &&
                hasMdat &&
                hasVideoTrack &&
                isGalleryPlayableCodec &&
                !isFragmented &&
                !isTruncated &&
                videoSampleCount > 0 &&
                validByteLength >= 16L
    }

    /**
     * Checks whether [fourcc] is a standard gallery-playable MP4 video codec (H.264 / H.265 / MPEG-4).
     */
    fun isGalleryPlayableVideoCodec(fourcc: String?): Boolean {
        if (fourcc.isNullOrBlank()) return false
        return fourcc.lowercase() in PLAYABLE_VIDEO_CODECS
    }

    /**
     * Inspects top-level ISO BMFF boxes and the `moov` video track codec in memory.
     * Detects proprietary/unplayable codecs (e.g. `bvc2`, `vvc1`, `rvc1`), audio-only MP4s,
     * truncated downloads, sparse zero-filled `mdat`, and pre-allocated trailing zero padding.
     */
    fun inspectMp4(bytes: ByteArray): Mp4Inspection {
        if (!hasValidMp4Header(bytes)) return Mp4Inspection()
        return inspectMp4Source(
            totalLen = bytes.size.toLong(),
            readAt = { offset, dst, len ->
                val start = offset.toInt()
                if (start < 0 || start + len > bytes.size) return@inspectMp4Source false
                System.arraycopy(bytes, start, dst, 0, len)
                true
            }
        )
    }

    /**
     * Fast O(1)-memory disk inspection: seeks over `mdat` without loading video payload into RAM,
     * parses `moov` for video codec fourcc & sample count, verifies `mdat` tail is non-zero,
     * and computes the exact trimmed byte length excluding trailing pre-allocated zero padding.
     */
    fun inspectMp4File(file: File): Mp4Inspection {
        if (!file.isFile) return Mp4Inspection()
        val totalLen = file.length()
        if (totalLen < 16L) return Mp4Inspection()
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val peek = ByteArray(16)
                raf.readFully(peek, 0, 16)
                if (!hasValidMp4Header(peek)) return@use Mp4Inspection()
                inspectMp4Source(
                    totalLen = totalLen,
                    readAt = { offset, dst, len ->
                        if (offset < 0L || offset + len > totalLen) return@inspectMp4Source false
                        raf.seek(offset)
                        raf.readFully(dst, 0, len)
                        true
                    }
                )
            }
        }.getOrDefault(Mp4Inspection())
    }

    /**
     * Strips trailing zero padding (e.g. from pre-allocated `.mdl` or XHS `preload` caches)
     * when valid top-level `ftyp` + `moov` + `mdat` boxes end before the end of [mp4Bytes].
     */
    fun trimMp4TrailingPadding(mp4Bytes: ByteArray): ByteArray {
        val info = inspectMp4(mp4Bytes)
        if (!info.hasFtyp || !info.hasMoov || !info.hasMdat || info.isTruncated) {
            return mp4Bytes
        }
        val valid = info.validByteLength
        return if (valid in 16L until mp4Bytes.size.toLong()) {
            mp4Bytes.copyOf(valid.toInt())
        } else {
            mp4Bytes
        }
    }

    /**
     * Checks whether [bytes] starts with a valid ISO BMFF `ftyp` header (and is not an MP3 `ID3`).
     */
    fun hasValidMp4Header(bytes: ByteArray): Boolean {
        if (bytes.size < 16) return false
        if (bytes[0] == 'I'.code.toByte() &&
            bytes[1] == 'D'.code.toByte() &&
            bytes[2] == '3'.code.toByte()
        ) {
            return false
        }
        return bytes[4] == 'f'.code.toByte() &&
            bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() &&
            bytes[7] == 'p'.code.toByte()
    }

    /**
     * Muxes a cover JPEG and raw MP4 video bytes into a HyperOS/Google Motion Photo JPEG.
     * Strips any stale XMP APP1 marker right after SOI and trims trailing bytes after the final EOI.
     */
    fun mux(
        coverJpegBytes: ByteArray,
        mp4Bytes: ByteArray,
        presentationTimestampUs: Long = 0L
    ): ByteArray? {
        if (!isJpegSoi(coverJpegBytes) || !hasValidMp4Header(mp4Bytes)) {
            return null
        }
        val trimmedJpeg = trimAfterLastEoi(coverJpegBytes)
        if (trimmedJpeg.size < 4 || !isJpegSoi(trimmedJpeg)) {
            return null
        }
        val strippedBody = stripStaleXmpAfterSoi(trimmedJpeg)
        val xmpXml = buildMotionPhotoXmp(
            videoLengthBytes = mp4Bytes.size.toLong(),
            presentationTimestampUs = presentationTimestampUs
        )
        val xmpBytes = xmpXml.toByteArray(Charsets.UTF_8)
        val app1PayloadLen = XMP_HEADER_BYTES.size + xmpBytes.size
        val app1LenField = app1PayloadLen + 2
        if (app1LenField > MAX_APP1_LENGTH) return null

        val out = ByteArrayOutputStream(2 + 2 + app1LenField + strippedBody.size + mp4Bytes.size)
        // SOI
        out.write(0xFF)
        out.write(0xD8)
        // XMP APP1
        out.write(0xFF)
        out.write(0xE1)
        out.write((app1LenField ushr 8) and 0xFF)
        out.write(app1LenField and 0xFF)
        out.write(XMP_HEADER_BYTES)
        out.write(xmpBytes)
        // Remaining cover JPEG (without SOI)
        out.write(strippedBody)
        // Trailing raw MP4
        out.write(mp4Bytes)
        return out.toByteArray()
    }

    /**
     * Verifies in memory that [bytes] is a valid Motion Photo (JPEG SOI + XMP metadata + trailing `ftyp` MP4).
     */
    fun isMotionPhotoBytes(bytes: ByteArray): Boolean {
        if (!isJpegSoi(bytes) || bytes.size < 64) return false
        val headerLen = min(bytes.size, MAX_HEADER_SCAN_BYTES)
        val headerText = String(bytes, 0, headerLen, Charsets.ISO_8859_1)
        if (!hasMotionPhotoXmpFlag(headerText)) return false
        val videoLen = parseVideoLengthFromXmp(headerText) ?: return false
        if (videoLen < 16L || videoLen >= bytes.size.toLong()) return false
        val videoStart = (bytes.size.toLong() - videoLen).toInt()
        if (videoStart < 2 || videoStart + 16 > bytes.size) return false
        return bytes[videoStart + 4] == 'f'.code.toByte() &&
            bytes[videoStart + 5] == 't'.code.toByte() &&
            bytes[videoStart + 6] == 'y'.code.toByte() &&
            bytes[videoStart + 7] == 'p'.code.toByte()
    }

    /**
     * Fast O(1) disk check: reads at most the first 64 KB for JPEG SOI & XMP metadata,
     * checks file length > 8192, then seeks directly to `file.length() - videoLen` to verify `ftyp`.
     */
    fun isMotionPhotoFile(file: File): Boolean {
        if (!file.isFile) return false
        val totalLen = file.length()
        if (totalLen <= MIN_MOTION_PHOTO_FILE_BYTES) return false
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val headerSize = min(totalLen.toInt(), MAX_HEADER_SCAN_BYTES)
                val header = ByteArray(headerSize)
                raf.readFully(header, 0, headerSize)
                if (!isJpegSoi(header)) return@use false
                val headerText = String(header, 0, headerSize, Charsets.ISO_8859_1)
                if (!hasMotionPhotoXmpFlag(headerText)) return@use false
                val videoLen = parseVideoLengthFromXmp(headerText) ?: return@use false
                if (videoLen < 16L || videoLen >= totalLen) return@use false
                val videoStart = totalLen - videoLen
                if (videoStart < 2L || videoStart + 16L > totalLen) return@use false
                val ftypPeek = ByteArray(16)
                raf.seek(videoStart)
                raf.readFully(ftypPeek, 0, 16)
                hasValidMp4Header(ftypPeek)
            }
        }.getOrDefault(false)
    }

    internal fun buildMotionPhotoXmp(
        videoLengthBytes: Long,
        presentationTimestampUs: Long
    ): String {
        return """<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="Adobe XMP Core 5.1.0-jc003">
  <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
    <rdf:Description rdf:about=""
        xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
        xmlns:Container="http://ns.google.com/photos/1.0/container/"
        xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
        GCamera:MotionPhoto="1"
        GCamera:MotionPhotoVersion="1"
        GCamera:MotionPhotoPresentationTimestampUs="$presentationTimestampUs"
        GCamera:MicroVideo="1"
        GCamera:MicroVideoVersion="1"
        GCamera:MicroVideoOffset="$videoLengthBytes"
        GCamera:MicroVideoPresentationTimestampUs="$presentationTimestampUs">
      <Container:Directory>
        <rdf:Seq>
          <rdf:li rdf:parseType="Resource">
            <Container:Item
                Item:Mime="image/jpeg"
                Item:Semantic="Primary"
                Item:Length="0"
                Item:Padding="0"/>
          </rdf:li>
          <rdf:li rdf:parseType="Resource">
            <Container:Item
                Item:Mime="video/mp4"
                Item:Semantic="MotionPhoto"
                Item:Length="$videoLengthBytes"
                Item:Padding="0"/>
          </rdf:li>
        </rdf:Seq>
      </Container:Directory>
    </rdf:Description>
  </rdf:RDF>
</x:xmpmeta>"""
    }

    private fun isJpegSoi(bytes: ByteArray): Boolean =
        bytes.size >= 2 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte()

    private fun hasMotionPhotoXmpFlag(headerText: String): Boolean =
        headerText.contains("""GCamera:MotionPhoto="1"""") ||
            headerText.contains("""GCamera:MicroVideo="1"""")

    internal fun parseVideoLengthFromXmp(headerText: String): Long? {
        ITEM_LENGTH_REGEX.find(headerText)?.let { m ->
            val raw = m.groupValues[1].ifEmpty { m.groupValues[2] }
            raw.toLongOrNull()?.takeIf { it > 0L }?.let { return it }
        }
        MICRO_VIDEO_OFFSET_REGEX.find(headerText)?.let { m ->
            m.groupValues[1].toLongOrNull()?.takeIf { it > 0L }?.let { return it }
        }
        val allLengths = GENERIC_ITEM_LENGTH_REGEX.findAll(headerText)
            .mapNotNull { it.groupValues[1].toLongOrNull() }
            .filter { it > 0L }
            .toList()
        return allLengths.lastOrNull()
    }

    private fun trimAfterLastEoi(jpeg: ByteArray): ByteArray {
        var i = jpeg.size - 2
        while (i >= 2) {
            if (jpeg[i] == 0xFF.toByte() && jpeg[i + 1] == 0xD9.toByte()) {
                return if (i + 2 == jpeg.size) jpeg else jpeg.copyOf(i + 2)
            }
            i--
        }
        return jpeg
    }

    private fun stripStaleXmpAfterSoi(jpeg: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(jpeg.size - 2)
        var pos = 2
        while (pos + 1 < jpeg.size) {
            if (jpeg[pos] != 0xFF.toByte()) {
                out.write(jpeg, pos, jpeg.size - pos)
                return out.toByteArray()
            }
            val marker = jpeg[pos + 1].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) {
                // Start of Scan / EOI — copy the remainder verbatim.
                out.write(jpeg, pos, jpeg.size - pos)
                return out.toByteArray()
            }
            if (marker == 0x00 || marker == 0xFF || marker in 0xD0..0xD7 || marker == 0x01) {
                out.write(jpeg, pos, 2)
                pos += 2
                continue
            }
            if (pos + 4 > jpeg.size) {
                out.write(jpeg, pos, jpeg.size - pos)
                return out.toByteArray()
            }
            val segLen = ((jpeg[pos + 2].toInt() and 0xFF) shl 8) or (jpeg[pos + 3].toInt() and 0xFF)
            val totalSegLen = segLen + 2
            if (segLen < 2 || pos + totalSegLen > jpeg.size) {
                out.write(jpeg, pos, jpeg.size - pos)
                return out.toByteArray()
            }
            val isStaleXmpApp1 = marker == 0xE1 &&
                segLen >= 2 + XMP_HEADER_BYTES.size &&
                XMP_HEADER_BYTES.indices.all { idx ->
                    jpeg[pos + 4 + idx] == XMP_HEADER_BYTES[idx]
                }
            if (!isStaleXmpApp1) {
                out.write(jpeg, pos, totalSegLen)
            }
            pos += totalSegLen
        }
        if (pos < jpeg.size) {
            out.write(jpeg, pos, jpeg.size - pos)
        }
        return out.toByteArray()
    }

    private fun inspectMp4Source(
        totalLen: Long,
        readAt: (offset: Long, dst: ByteArray, len: Int) -> Boolean
    ): Mp4Inspection {
        var pos = 0L
        var hasFtyp = false
        var hasMoov = false
        var hasMdat = false
        var hasMoof = false
        var hasMvex = false
        var hasVideoTrack = false
        var videoCodec: String? = null
        var videoSampleCount = 0
        var isTruncated = false
        var validEnd = 0L
        var mdatPayloadStart = -1L
        var mdatPayloadEnd = -1L

        val hdr16 = ByteArray(16)
        var boxes = 0
        while (pos + 8L <= totalLen && boxes++ < 256) {
            if (!readAt(pos, hdr16, 8)) break
            val size32 = readU32Be(hdr16, 0)
            val b4 = hdr16[4].toInt() and 0xFF
            val b5 = hdr16[5].toInt() and 0xFF
            val b6 = hdr16[6].toInt() and 0xFF
            val b7 = hdr16[7].toInt() and 0xFF

            // Pre-allocated cache tail (all zero bytes after final box).
            if (size32 == 0L && b4 == 0 && b5 == 0 && b6 == 0 && b7 == 0) {
                if (hasFtyp && hasMoov && hasMdat) {
                    validEnd = pos
                } else {
                    isTruncated = true
                }
                break
            }

            if (!isPrintableFourcc(b4, b5, b6, b7)) {
                if (hasFtyp && hasMoov && hasMdat) {
                    validEnd = pos
                } else {
                    isTruncated = true
                }
                break
            }

            val boxType = fourccString(b4, b5, b6, b7)
            val headerLen: Long
            val boxSize: Long
            when (size32) {
                0L -> {
                    headerLen = 8L
                    boxSize = totalLen - pos
                }
                1L -> {
                    if (pos + 16L > totalLen || !readAt(pos + 8L, hdr16, 8)) {
                        isTruncated = true
                        break
                    }
                    headerLen = 16L
                    boxSize = readU64Be(hdr16, 0)
                }
                else -> {
                    headerLen = 8L
                    boxSize = size32
                }
            }

            if (boxSize < headerLen || boxSize > totalLen - pos) {
                isTruncated = true
                break
            }

            when (boxType) {
                "ftyp" -> hasFtyp = true
                "moof" -> hasMoof = true
                "mdat" -> {
                    hasMdat = true
                    val payloadLen = boxSize - headerLen
                    if (payloadLen > (mdatPayloadEnd - mdatPayloadStart)) {
                        mdatPayloadStart = pos + headerLen
                        mdatPayloadEnd = pos + boxSize
                    }
                }
                "moov" -> {
                    hasMoov = true
                    val payloadLen = boxSize - headerLen
                    if (payloadLen in 8L..MAX_MOOV_PARSE_BYTES.toLong()) {
                        val moovBuf = ByteArray(payloadLen.toInt())
                        if (readAt(pos + headerLen, moovBuf, moovBuf.size)) {
                            val parsed = parseMoovBox(moovBuf)
                            if (parsed.hasMvex) hasMvex = true
                            if (parsed.hasVideoTrack) {
                                hasVideoTrack = true
                                if (videoCodec == null && parsed.videoCodecFourcc != null) {
                                    videoCodec = parsed.videoCodecFourcc
                                }
                                if (parsed.videoSampleCount > videoSampleCount) {
                                    videoSampleCount = parsed.videoSampleCount
                                }
                            }
                        }
                    }
                }
            }

            pos += boxSize
            validEnd = pos
        }

        // Detect sparse / partially written pre-allocated cache files where mdat tail is all zero.
        if (!isTruncated && hasMdat && mdatPayloadStart >= 0L && (mdatPayloadEnd - mdatPayloadStart) >= MDAT_TAIL_MIN_PAYLOAD) {
            val tailBuf = ByteArray(MDAT_TAIL_CHECK_BYTES)
            val tailOffset = mdatPayloadEnd - MDAT_TAIL_CHECK_BYTES
            if (readAt(tailOffset, tailBuf, tailBuf.size)) {
                var anyNonZero = false
                for (b in tailBuf) {
                    if (b != 0.toByte()) {
                        anyNonZero = true
                        break
                    }
                }
                if (!anyNonZero) {
                    isTruncated = true
                }
            }
        }

        return Mp4Inspection(
            hasFtyp = hasFtyp,
            hasMoov = hasMoov,
            hasMdat = hasMdat,
            hasVideoTrack = hasVideoTrack,
            videoCodecFourcc = videoCodec,
            isGalleryPlayableCodec = isGalleryPlayableVideoCodec(videoCodec),
            isFragmented = hasMoof || hasMvex,
            videoSampleCount = videoSampleCount,
            validByteLength = validEnd,
            isTruncated = isTruncated
        )
    }

    private data class MoovParseResult(
        val hasMvex: Boolean = false,
        val hasVideoTrack: Boolean = false,
        val videoCodecFourcc: String? = null,
        val videoSampleCount: Int = 0
    )

    private fun parseMoovBox(moovPayload: ByteArray): MoovParseResult {
        var hasMvex = false
        var hasVideoTrack = false
        var videoCodec: String? = null
        var videoSamples = 0

        forEachChildBox(moovPayload, 0, moovPayload.size) { type, payloadStart, payloadEnd ->
            when (type) {
                "mvex" -> hasMvex = true
                "trak" -> {
                    val trak = parseTrakBox(moovPayload, payloadStart, payloadEnd)
                    if (trak.isVideo) {
                        hasVideoTrack = true
                        if (videoCodec == null && trak.codecFourcc != null) {
                            videoCodec = trak.codecFourcc
                        }
                        if (trak.sampleCount > videoSamples) {
                            videoSamples = trak.sampleCount
                        }
                    }
                }
            }
        }
        return MoovParseResult(
            hasMvex = hasMvex,
            hasVideoTrack = hasVideoTrack,
            videoCodecFourcc = videoCodec,
            videoSampleCount = videoSamples
        )
    }

    private data class TrakParseResult(
        val isVideo: Boolean = false,
        val codecFourcc: String? = null,
        val sampleCount: Int = 0
    )

    private fun parseTrakBox(buf: ByteArray, start: Int, end: Int): TrakParseResult {
        var isVideo = false
        var codecFourcc: String? = null
        var sampleCount = 0

        forEachChildBox(buf, start, end) { type, pStart, pEnd ->
            if (type != "mdia") return@forEachChildBox
            forEachChildBox(buf, pStart, pEnd) { mType, mpStart, mpEnd ->
                when (mType) {
                    "hdlr" -> {
                        // FullBox: version(1)+flags(3)+pre_defined(4)+handler_type(4)
                        if (mpStart + 12 <= mpEnd) {
                            val handler = fourccString(
                                buf[mpStart + 8].toInt() and 0xFF,
                                buf[mpStart + 9].toInt() and 0xFF,
                                buf[mpStart + 10].toInt() and 0xFF,
                                buf[mpStart + 11].toInt() and 0xFF
                            )
                            if (handler == "vide") {
                                isVideo = true
                            }
                        }
                    }
                    "minf" -> {
                        forEachChildBox(buf, mpStart, mpEnd) { minfType, stStart, stEnd ->
                            if (minfType != "stbl") return@forEachChildBox
                            forEachChildBox(buf, stStart, stEnd) { stType, sStart, sEnd ->
                                when (stType) {
                                    "stsd" -> {
                                        // FullBox: version(1)+flags(3)+entry_count(4) + SampleEntry[size(4)+fourcc(4)]
                                        if (sStart + 16 <= sEnd) {
                                            val entryCount = readU32Be(buf, sStart + 4)
                                            if (entryCount >= 1L) {
                                                val b0 = buf[sStart + 12].toInt() and 0xFF
                                                val b1 = buf[sStart + 13].toInt() and 0xFF
                                                val b2 = buf[sStart + 14].toInt() and 0xFF
                                                val b3 = buf[sStart + 15].toInt() and 0xFF
                                                if (isPrintableFourcc(b0, b1, b2, b3)) {
                                                    codecFourcc = fourccString(b0, b1, b2, b3)
                                                }
                                            }
                                        }
                                    }
                                    "stsz" -> {
                                        // FullBox: version(1)+flags(3)+sample_size(4)+sample_count(4)
                                        if (sStart + 12 <= sEnd) {
                                            val cnt = readU32Be(buf, sStart + 8)
                                            if (cnt > 0L && cnt <= Int.MAX_VALUE) {
                                                sampleCount = cnt.toInt()
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return TrakParseResult(isVideo = isVideo, codecFourcc = codecFourcc, sampleCount = sampleCount)
    }

    private inline fun forEachChildBox(
        buf: ByteArray,
        start: Int,
        end: Int,
        onBox: (type: String, payloadStart: Int, payloadEnd: Int) -> Unit
    ) {
        var pos = start
        var count = 0
        while (pos + 8 <= end && count++ < 128) {
            val size32 = readU32Be(buf, pos)
            val b4 = buf[pos + 4].toInt() and 0xFF
            val b5 = buf[pos + 5].toInt() and 0xFF
            val b6 = buf[pos + 6].toInt() and 0xFF
            val b7 = buf[pos + 7].toInt() and 0xFF
            if (!isPrintableFourcc(b4, b5, b6, b7)) break
            val headerLen: Int
            val boxSize: Long
            when (size32) {
                0L -> {
                    headerLen = 8
                    boxSize = (end - pos).toLong()
                }
                1L -> {
                    if (pos + 16 > end) break
                    headerLen = 16
                    boxSize = readU64Be(buf, pos + 8)
                }
                else -> {
                    headerLen = 8
                    boxSize = size32
                }
            }
            if (boxSize < headerLen || boxSize > (end - pos).toLong()) break
            val nextPos = pos + boxSize.toInt()
            onBox(fourccString(b4, b5, b6, b7), pos + headerLen, nextPos)
            pos = nextPos
        }
    }

    private fun readU32Be(buf: ByteArray, off: Int): Long =
        ((buf[off].toLong() and 0xFFL) shl 24) or
            ((buf[off + 1].toLong() and 0xFFL) shl 16) or
            ((buf[off + 2].toLong() and 0xFFL) shl 8) or
            (buf[off + 3].toLong() and 0xFFL)

    private fun readU64Be(buf: ByteArray, off: Int): Long =
        (readU32Be(buf, off) shl 32) or readU32Be(buf, off + 4)

    private fun isPrintableFourcc(b0: Int, b1: Int, b2: Int, b3: Int): Boolean =
        b0 in 0x20..0x7E && b1 in 0x20..0x7E && b2 in 0x20..0x7E && b3 in 0x20..0x7E

    private fun fourccString(b0: Int, b1: Int, b2: Int, b3: Int): String =
        charArrayOf(b0.toChar(), b1.toChar(), b2.toChar(), b3.toChar()).concatToString()
}
