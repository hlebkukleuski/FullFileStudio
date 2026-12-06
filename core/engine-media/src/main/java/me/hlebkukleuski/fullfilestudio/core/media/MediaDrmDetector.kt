/*
 * Copyright (C) 2026 Hleb Kukleuski <hlebkukleuskiprojectssupport@gmail.com>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://gnu.org>.
 */

package me.hlebkukleuski.fullfilestudio.core.media

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import me.hlebkukleuski.fullfilestudio.core.security.ZeroCacheReadableSource

object MediaDrmDetector {
    const val MEDIA_DRM_ERROR =
        "DRM_PROTECTED: This media file is protected by cryptographic DRM. Circumventing DRM protection is prohibited under DMCA § 1201 and international copyright law."

    private val ISO_DRM_BOXES = setOf("pssh", "sinf", "schm", "encv", "enca", "drmi", "drms", "senc", "saiz", "saio")
    private val ISO_CONTAINERS = setOf("moov", "trak", "mdia", "minf", "stbl", "udta", "meta", "edts", "moof", "traf", "dinf")
    private val ISO_ROOT_BOXES = setOf("ftyp", "moov", "wide", "free", "mdat", "skip", "pnot", "pdin", "uuid", "moof", "styp")

    private val ASF_HEADER_GUID = byteArrayOf(
        0x30, 0x26, 0xB2.toByte(), 0x75, 0x8E.toByte(), 0x66, 0xCF.toByte(), 0x11,
        0xA6.toByte(), 0xD9.toByte(), 0x00, 0xAA.toByte(), 0x00, 0x62, 0xCE.toByte(), 0x6C
    )
    private val ASF_CONTENT_ENCRYPTION_GUID = byteArrayOf(
        0xFB.toByte(), 0xB3.toByte(), 0x11, 0x22, 0x23, 0xBD.toByte(), 0xD2.toByte(), 0x11,
        0xB4.toByte(), 0xB7.toByte(), 0x00, 0xA0.toByte(), 0xC9.toByte(), 0x55, 0xFC.toByte(), 0x6E
    )
    private val ASF_EXT_CONTENT_ENCRYPTION_GUID = byteArrayOf(
        0x14, 0xE6.toByte(), 0x8A.toByte(), 0x29, 0x22, 0x26, 0x17, 0x4C,
        0xB9.toByte(), 0x35, 0xDA.toByte(), 0xE0.toByte(), 0x7E, 0xE9.toByte(), 0x28, 0x9C.toByte()
    )
    private val ASF_ADV_CONTENT_ENCRYPTION_GUID = byteArrayOf(
        0x33, 0x85.toByte(), 0x05, 0x43, 0x81.toByte(), 0x69, 0xE6.toByte(), 0x49,
        0x9B.toByte(), 0x74, 0xAD.toByte(), 0x12, 0xCB.toByte(), 0x86.toByte(), 0xD5.toByte(), 0x8C.toByte()
    )

    fun isDrmProtected(bytes: ByteArray): Boolean =
        isDrmProtected(bytes.size.toLong()) { offset, buf ->
            val pos = offset.toInt()
            if (pos < 0 || pos >= bytes.size) 0 else {
                val len = minOf(buf.remaining(), bytes.size - pos)
                buf.put(bytes, pos, len)
                len
            }
        }

    fun isDrmProtected(source: ZeroCacheReadableSource): Boolean =
        isDrmProtected(source.size) { offset, buf -> source.readAt(offset, buf) }

    fun isDrmProtected(size: Long, readAt: (Long, ByteBuffer) -> Int): Boolean {
        if (size < 12L) return false
        return try {
            val head = readSlice(0L, minOf(size, 64L).toInt(), readAt) ?: return false
            if (head.size >= 8) {
                val rootType = String(head, 4, 4, StandardCharsets.ISO_8859_1)
                if (rootType in ISO_ROOT_BOXES) {
                    return scanIsoBmffBoxes(0L, size, 0, intArrayOf(0), readAt)
                }
            }
            if (head.size >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
                head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte()
            ) {
                val probeSize = minOf(size, 2L * 1024L * 1024L).toInt()
                val data = readSlice(0L, probeSize, readAt) ?: return false
                return scanMatroskaEncryption(data)
            }
            if (head.size >= 16 && matchesGuidAt(head, 0, ASF_HEADER_GUID)) {
                val probeSize = minOf(size, 65536L).toInt()
                val data = readSlice(0L, probeSize, readAt) ?: return false
                return containsGuid(data, ASF_CONTENT_ENCRYPTION_GUID) ||
                    containsGuid(data, ASF_EXT_CONTENT_ENCRYPTION_GUID) ||
                    containsGuid(data, ASF_ADV_CONTENT_ENCRYPTION_GUID)
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun matchesGuidAt(data: ByteArray, offset: Int, guid: ByteArray): Boolean {
        if (offset < 0 || offset + 16 > data.size) return false
        for (i in 0 until 16) {
            if (data[offset + i] != guid[i]) return false
        }
        return true
    }

    private fun containsGuid(data: ByteArray, guid: ByteArray): Boolean {
        val limit = data.size - 16
        var i = 0
        while (i <= limit) {
            if (data[i] == guid[0] && data[i + 1] == guid[1] && matchesGuidAt(data, i, guid)) return true
            i++
        }
        return false
    }

    private fun readSlice(offset: Long, len: Int, readAt: (Long, ByteBuffer) -> Int): ByteArray? {
        if (len <= 0) return null
        val buf = ByteBuffer.allocate(len)
        val r = readAt(offset, buf)
        if (r <= 0) return null
        return if (r == len) buf.array() else buf.array().copyOf(r)
    }

    private fun be32(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xFF) shl 24) or ((b[o + 1].toLong() and 0xFF) shl 16) or
            ((b[o + 2].toLong() and 0xFF) shl 8) or (b[o + 3].toLong() and 0xFF)

    private fun be64(b: ByteArray, o: Int): Long = (be32(b, o) shl 32) or be32(b, o + 4)

    private fun scanIsoBmffBoxes(
        start: Long,
        end: Long,
        depth: Int,
        visited: IntArray,
        readAt: (Long, ByteBuffer) -> Int
    ): Boolean {
        if (depth > 8 || visited[0] > 4096) return false
        var pos = start
        while (pos + 8L <= end && visited[0] < 4096) {
            visited[0]++
            val hdr = readSlice(pos, minOf(16L, end - pos).toInt(), readAt) ?: return false
            if (hdr.size < 8) return false
            var boxSize = be32(hdr, 0)
            val boxType = String(hdr, 4, 4, StandardCharsets.ISO_8859_1)
            var headerLen = 8L
            if (boxSize == 1L) {
                if (hdr.size < 16) return false
                boxSize = be64(hdr, 8)
                headerLen = 16L
            } else if (boxSize == 0L) {
                boxSize = end - pos
            }
            if (boxSize < headerLen || pos + boxSize > end) return false
            if (boxType in ISO_DRM_BOXES) return true
            val contentStart = pos + headerLen
            val boxEnd = pos + boxSize
            if (boxType == "stsd" && contentStart + 8L <= boxEnd) {
                if (scanIsoBmffBoxes(contentStart + 8L, boxEnd, depth + 1, visited, readAt)) return true
            } else if (boxType in ISO_CONTAINERS) {
                val childStart = if (boxType == "meta") {
                    val probe = readSlice(contentStart, minOf(8L, boxEnd - contentStart).toInt(), readAt)
                    if (probe != null && probe.size >= 4 && probe[0].toInt() == 0 && probe[1].toInt() == 0 && probe[2].toInt() == 0 && probe[3].toInt() == 0) {
                        contentStart + 4L
                    } else {
                        contentStart
                    }
                } else contentStart
                if (childStart < boxEnd && scanIsoBmffBoxes(childStart, boxEnd, depth + 1, visited, readAt)) return true
            }
            pos = boxEnd
        }
        return false
    }

    private fun readEbmlVint(b: ByteArray, pos: Int, maskMarker: Boolean): Pair<Long, Int>? {
        if (pos >= b.size) return null
        val first = b[pos].toInt() and 0xFF
        if (first == 0) return null
        var len = 1
        var mask = 0x80
        while (len <= 8 && (first and mask) == 0) {
            mask = mask ushr 1
            len++
        }
        if (len > 8 || pos + len > b.size) return null
        var value = (if (maskMarker) first and (mask - 1) else first).toLong()
        for (i in 1 until len) {
            value = (value shl 8) or (b[pos + i].toLong() and 0xFF)
        }
        return value to len
    }

    private fun scanMatroskaEncryption(data: ByteArray): Boolean =
        scanEbmlRange(data, 0, data.size, 0, intArrayOf(0))

    private fun scanEbmlRange(data: ByteArray, start: Int, end: Int, depth: Int, visited: IntArray): Boolean {
        if (depth > 8 || visited[0] > 8192) return false
        var pos = start
        while (pos < end && visited[0] < 8192) {
            visited[0]++
            val idPair = readEbmlVint(data, pos, false) ?: return false
            pos += idPair.second
            val sizePair = readEbmlVint(data, pos, true) ?: return false
            pos += sizePair.second
            val id = idPair.first
            val elemSize = sizePair.first
            val isUnknown = elemSize == ((1L shl (7 * sizePair.second)) - 1L)
            val elemEnd = if (isUnknown || elemSize < 0L || pos + elemSize > end) end else (pos + elemSize).toInt()
            if (id == 0x5035L) return true
            if (id == 0x5033L && elemSize in 1L..4L && pos + elemSize <= end) {
                var encType = 0L
                for (i in 0 until elemSize.toInt()) {
                    encType = (encType shl 8) or (data[pos + i].toLong() and 0xFF)
                }
                if (encType == 1L) return true
            }
            if (id == 0x18538067L || id == 0x1654AE6BL || id == 0xAEL || id == 0x6D80L || id == 0x6240L) {
                if (scanEbmlRange(data, pos, elemEnd, depth + 1, visited)) return true
            }
            if (isUnknown) break
            pos = elemEnd
        }
        return false
    }
}
