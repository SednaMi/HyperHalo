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
}
