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
 *
 * Implements the open [MS-ONESTORE] (OneNote Revision Store File Format) and [MS-ONE]
 * (OneNote File Format) specifications under the Microsoft Open Specifications Promise (OSP).
 */

package me.hlebkukleuski.fullfilestudio.core.document

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.os.ParcelFileDescriptor
import android.text.TextPaint
import android.util.Base64
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Locale
import me.hlebkukleuski.fullfilestudio.core.engine.DetectedFormat
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.core.security.ZeroCacheReadableSource

object OneNoteEncryptionDetector {
    /* [MS-ONESTORE] EncryptionKey ObjectSpace GUID {4A3717F8-1C14-49E7-9526-81D942DE1741} in mixed-endian GUID layout */
    val ENCRYPTION_KEY_ROOT_GUID = byteArrayOf(
        0xF8.toByte(), 0x17, 0x37, 0x4A, 0x14, 0x1C, 0xE7.toByte(), 0x49,
        0x95.toByte(), 0x26, 0x81.toByte(), 0xD9.toByte(), 0x42, 0xDE.toByte(), 0x17, 0x41
    )

    fun isEncrypted(bytes: ByteArray): Boolean = containsEncryptionGuid(bytes)

    fun containsEncryptionGuid(bytes: ByteArray): Boolean {
        if (bytes.size < ENCRYPTION_KEY_ROOT_GUID.size) return false
        val limit = bytes.size - ENCRYPTION_KEY_ROOT_GUID.size
        val first = ENCRYPTION_KEY_ROOT_GUID[0]
        var i = 0
        while (i <= limit) {
            if (bytes[i] == first) {
                var ok = true
                for (k in 1 until ENCRYPTION_KEY_ROOT_GUID.size) {
                    if (bytes[i + k] != ENCRYPTION_KEY_ROOT_GUID[k]) {
                        ok = false
                        break
                    }
                }
                if (ok) return true
            }
            i++
        }
        return false
    }
}

/**
 * Spec-compliant `[MS-ONESTORE]` Revision Store and `[MS-ONE]` property-set reader.
 *
 * Parses:
 * 1. `[MS-ONESTORE]` §2.3.1 1024-byte `Header` (`guidFileType`, `ffvLastCodeThatWroteToThisFile`,
 *    `fcrFileNodeListRoot` at `0x0AC` and legacy `fcrLegacyFileNodeListRoot` at `0x070`).
 * 2. `[MS-ONESTORE]` §2.2.4 `FileNodeListFragment` chains (`magic = 0xA4567AB1F5F7F4C4`,
 *    20-byte `nextFragment` + `0x8BC215C38233BA4B` footer) and §2.4.3 `FileNodeHeader` bitfields
 *    (`FileNodeID`, `Size`, `StpFormat`, `CbFormat`, `BaseType`).
 * 3. Active `FileNode` graph traversal (`BaseType == 2` child `FileNodeList` references) so
 *    orphaned/deleted chunks outside the active tree are never read.
 * 4. `ObjectDeclaration` nodes (`0x024`, `0x028`, `0x0A4`, `0x0A5`, `0x084`, `0x085`) ->
 *    `ObjectSpaceObjectPropSet` (`OIDs`/`OSIDs`/`ContextIDs` streams + `PropertySet`) decoding
 *    `[MS-ONE]` `RichEditTextUnicode` (`0x1C001C22`), title strings (`0x1C001CF3`, `0x1C001CE9`),
 *    and `TextExtendedAscii` (`0x1C001D75`, `0x1C003498`) with codepage resolution (`CharsetForAscii`),
 *    preserving exact paragraph order and duplicate paragraphs.
 * 5. `FileDataStoreObjectReferenceFND` (`0x038`) validating `guidHeader = {BDE316E7-2665-4511-A4C4-8D4D0B7A9EAC}`
 *    and decoding exact `cbLength` embedded image payloads.
 */
internal object MsOneStoreParser {

    private val GUID_ONE_SECTION = byteArrayOf(
        0xE4.toByte(), 0x52, 0x5C, 0x7B, 0x8C.toByte(), 0xD8.toByte(), 0xA7.toByte(), 0x4D,
        0xAE.toByte(), 0xB1.toByte(), 0x53, 0x78, 0xD0.toByte(), 0x29, 0x96.toByte(), 0xD3.toByte()
    )
    private val GUID_ONETOC2 = byteArrayOf(
        0xA1.toByte(), 0x2F, 0xFF.toByte(), 0x43, 0xD9.toByte(), 0xEF.toByte(), 0x76, 0x4C,
        0x9E.toByte(), 0xE2.toByte(), 0x10, 0xEA.toByte(), 0x57, 0x22, 0x76, 0x5F
    )
    private val GUID_FILE_DATA_STORE_OBJECT = byteArrayOf(
        0xE7.toByte(), 0x16, 0xE3.toByte(), 0xBD.toByte(), 0x65, 0x26, 0x11, 0x45,
        0xA4.toByte(), 0xC4.toByte(), 0x8D.toByte(), 0x4D, 0x0B, 0x7A, 0x9E.toByte(), 0xAC.toByte()
    )

    private const val FRAGMENT_HEADER_MAGIC = -0x5ba9854e0a080b3cL /* 0xA4567AB1F5F7F4C4UL */
    private const val FRAGMENT_FOOTER_MAGIC = -0x743dea3c7dcc45b5L /* 0x8BC215C38233BA4BUL */

    private const val FND_CHUNK_TERMINATOR = 0x0FF
    private const val FND_OBJECT_DECLARATION_REF = 0x024
    private const val FND_OBJECT_DECLARATION_REF2 = 0x028
    private const val FND_FILE_DATA_STORE_REF = 0x038
    private const val FND_READONLY_OBJ_DECL2 = 0x084
    private const val FND_READONLY_OBJ_DECL2_LARGE = 0x085
    private const val FND_OBJ_DECL2_REF = 0x0A4
    private const val FND_OBJ_DECL2_LARGE_REF = 0x0A5

    private const val JCID_TITLE_NODE = 0x0006000C
    private const val JCID_SECTION_NODE = 0x00060007
    private const val JCID_PAGE_NODE = 0x0006000B

    private const val PROP_RICH_EDIT_TEXT_UNICODE = 0x001C22
    private const val PROP_TEXT_EXTENDED_ASCII = 0x001D75
    private const val PROP_TEXT_EXTENDED_ASCII_ALT = 0x003498
    private const val PROP_CACHED_TITLE_STRING = 0x001CF3
    private const val PROP_PAGE_TITLE_STRING = 0x001CE9
    private const val PROP_AUTHOR_STRING = 0x00342C
    private const val PROP_CHARSET_FOR_ASCII = 0x001D09
    private const val PROP_PICTURE_CONTAINER = 0x001D57

    data class ParsedOneNoteSection(
        val paragraphs: List<OneNoteParagraph>,
        val images: List<Bitmap>,
        val isEncrypted: Boolean
    )

    data class OneNoteParagraph(
        val text: String,
        val isHeading: Boolean
    )

    private data class ChunkRef(val stp: Long, val cb: Long) {
        val isNil: Boolean get() = cb <= 0L || stp < 0L || stp == -1L || stp == 0xFFFFFFFFL
    }

    fun parse(source: ZeroCacheReadableSource): ParsedOneNoteSection? {
        val fileSize = source.size
        if (fileSize < 1024L) return null
        val headerBytes = readBytesAt(source, 0L, 1024) ?: return null
        val isSection = matchesGuid(headerBytes, 0, GUID_ONE_SECTION)
        val isToc = matchesGuid(headerBytes, 0, GUID_ONETOC2)
        if (!isSection && !isToc) return null

        val hdrBb = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
        val rootStp64 = hdrBb.getLong(0x0AC)
        val rootCb32 = hdrBb.getInt(0x0B4).toLong() and 0xFFFFFFFFL
        val legacyRootStp = hdrBb.getInt(0x070).toLong() and 0xFFFFFFFFL
        val legacyRootCb = hdrBb.getInt(0x074).toLong() and 0xFFFFFFFFL

        val rootRef = when {
            rootCb32 in 36L..16_777_216L && rootStp64 in 512L..(fileSize - rootCb32) -> ChunkRef(rootStp64, rootCb32)
            legacyRootCb in 36L..16_777_216L && legacyRootStp in 512L..(fileSize - legacyRootCb) -> ChunkRef(legacyRootStp, legacyRootCb)
            else -> return null
        }

        val visitedFragments = HashSet<Long>()
        val visitedPropSets = LinkedHashSet<Long>()
        val visitedFileDataRefs = LinkedHashSet<Long>()
        val paragraphs = ArrayList<OneNoteParagraph>()
        val images = ArrayList<Bitmap>()
        var encryptedFlag = false

        fun walkFragmentChain(startRef: ChunkRef, depth: Int) {
            if (depth > 24 || startRef.isNil) return
            var curRef = startRef
            var chainSteps = 0
            while (!curRef.isNil && chainSteps < 4096) {
                chainSteps++
                if (curRef.stp < 0L || curRef.cb < 36L || curRef.cb > 8_388_608L || curRef.stp + curRef.cb > fileSize) break
                if (!visitedFragments.add(curRef.stp)) break

                val fragBytes = readBytesAt(source, curRef.stp, curRef.cb.toInt()) ?: break
                if (!encryptedFlag && OneNoteEncryptionDetector.containsEncryptionGuid(fragBytes)) {
                    encryptedFlag = true
                    return
                }
                val bb = ByteBuffer.wrap(fragBytes).order(ByteOrder.LITTLE_ENDIAN)
                if (bb.getLong(0) != FRAGMENT_HEADER_MAGIC) break

                val bodyEnd = fragBytes.size - 20
                var pos = 16
                while (pos + 4 <= bodyEnd) {
                    val fndHdr = bb.getInt(pos)
                    val fndId = fndHdr and 0x3FF
                    val fndSize = (fndHdr ushr 10) and 0x1FFF
                    val stpFmt = (fndHdr ushr 23) and 0x3
                    val cbFmt = (fndHdr ushr 25) and 0x3
                    val baseType = (fndHdr ushr 27) and 0xF

                    if (fndId == FND_CHUNK_TERMINATOR) break
                    if (fndSize < 4 || pos + fndSize > bodyEnd) break
                    if (fndId == 0) {
                        pos += fndSize
                        continue
                    }

                    if (baseType == 1 || baseType == 2) {
                        val refPair = decodeCompactChunkRef(fragBytes, bb, pos + 4, stpFmt, cbFmt)
                        if (refPair != null) {
                            val (childRef, refByteLen) = refPair
                            if (baseType == 2) {
                                walkFragmentChain(childRef, depth + 1)
                                if (encryptedFlag) return
                            } else if (baseType == 1 && !childRef.isNil && childRef.stp + childRef.cb <= fileSize) {
                                when (fndId) {
                                    FND_OBJECT_DECLARATION_REF,
                                    FND_OBJECT_DECLARATION_REF2,
                                    FND_OBJ_DECL2_REF,
                                    FND_OBJ_DECL2_LARGE_REF,
                                    FND_READONLY_OBJ_DECL2,
                                    FND_READONLY_OBJ_DECL2_LARGE -> {
                                        if (visitedPropSets.add(childRef.stp) && paragraphs.size < 8192) {
                                            val jcid = extractJcidFromDeclarationBody(
                                                fragBytes,
                                                bb,
                                                pos + 4 + refByteLen,
                                                pos + fndSize,
                                                fndId
                                            )
                                            parseObjectSpacePropSet(source, childRef, jcid, paragraphs, images)
                                        }
                                    }
                                    FND_FILE_DATA_STORE_REF -> {
                                        if (visitedFileDataRefs.add(childRef.stp) && images.size < 32) {
                                            parseFileDataStoreObject(source, childRef, fileSize)?.let { bmp ->
                                                images.add(bmp)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    pos += fndSize
                }

                val nextStp = bb.getLong(bodyEnd)
                val nextCb = bb.getInt(bodyEnd + 8).toLong() and 0xFFFFFFFFL
                val footerMagic = bb.getLong(bodyEnd + 12)
                if (footerMagic != FRAGMENT_FOOTER_MAGIC) break
                curRef = ChunkRef(nextStp, nextCb)
            }
        }

        walkFragmentChain(rootRef, 0)
        return ParsedOneNoteSection(paragraphs, images, encryptedFlag)
    }

    private fun decodeCompactChunkRef(
        buf: ByteArray,
        bb: ByteBuffer,
        offset: Int,
        stpFmt: Int,
        cbFmt: Int
    ): Pair<ChunkRef, Int>? {
        var p = offset
        val stp: Long = when (stpFmt) {
            0 -> {
                if (p + 8 > buf.size) return null
                val v = bb.getLong(p)
                p += 8
                v
            }
            1 -> {
                if (p + 4 > buf.size) return null
                val v = bb.getInt(p).toLong() and 0xFFFFFFFFL
                p += 4
                if (v == 0xFFFFFFFFL) -1L else v
            }
            2 -> {
                if (p + 2 > buf.size) return null
                val raw = bb.getShort(p).toInt() and 0xFFFF
                p += 2
                if (raw == 0xFFFF) -1L else raw.toLong() * 8L
            }
            3 -> {
                if (p + 4 > buf.size) return null
                val raw = bb.getInt(p).toLong() and 0xFFFFFFFFL
                p += 4
                if (raw == 0xFFFFFFFFL) -1L else raw * 8L
            }
            else -> return null
        }

        val cb: Long = when (cbFmt) {
            0 -> {
                if (p + 4 > buf.size) return null
                val v = bb.getInt(p).toLong() and 0xFFFFFFFFL
                p += 4
                v
            }
            1 -> {
                if (p + 8 > buf.size) return null
                val v = bb.getLong(p)
                p += 8
                v
            }
            2 -> {
                if (p + 1 > buf.size) return null
                val raw = buf[p].toInt() and 0xFF
                p += 1
                raw.toLong() * 8L
            }
            3 -> {
                if (p + 2 > buf.size) return null
                val raw = bb.getShort(p).toInt() and 0xFFFF
                p += 2
                raw.toLong() * 8L
            }
            else -> return null
        }
        return ChunkRef(stp, cb) to (p - offset)
    }

    private fun extractJcidFromDeclarationBody(
        buf: ByteArray,
        bb: ByteBuffer,
        bodyStart: Int,
        bodyEnd: Int,
        fndId: Int
    ): Int {
        var p = bodyStart
        if (fndId == FND_READONLY_OBJ_DECL2 || fndId == FND_READONLY_OBJ_DECL2_LARGE) {
            p += 16 /* Skip md5Hash before ObjectDeclaration2Body */
        }
        return when (fndId) {
            FND_OBJ_DECL2_REF,
            FND_OBJ_DECL2_LARGE_REF,
            FND_READONLY_OBJ_DECL2,
            FND_READONLY_OBJ_DECL2_LARGE -> {
                /* ObjectDeclaration2Body: CompactID (4B) + JCID (4B) */
                if (p + 8 <= bodyEnd && p + 8 <= buf.size) bb.getInt(p + 4) else 0
            }
            FND_OBJECT_DECLARATION_REF,
            FND_OBJECT_DECLARATION_REF2 -> {
                /* Legacy ObjectDeclarationWithRefCountBody: CompactID (4B) + 10-bit jci/odcs bitfield */
                if (p + 6 <= bodyEnd && p + 6 <= buf.size) (bb.getShort(p + 4).toInt() and 0x3FF) else 0
            }
            else -> 0
        }
    }

    private fun parseObjectSpacePropSet(
        source: ZeroCacheReadableSource,
        ref: ChunkRef,
        jcid: Int,
        outParagraphs: MutableList<OneNoteParagraph>,
        outImages: MutableList<Bitmap>
    ) {
        if (ref.cb !in 6L..2_097_152L) return
        val bytes = readBytesAt(source, ref.stp, ref.cb.toInt()) ?: return
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 0

        /* 1. Skip OIDs stream ([MS-ONESTORE] §2.6.2 ObjectSpaceObjectStreamHeader) */
        if (pos + 4 > bytes.size) return
        val oidsHeader = bb.getInt(pos)
        pos += 4
        val oidsCount = oidsHeader and 0x00FFFFFF
        val oidsExtendedPresent = (oidsHeader ushr 30) and 1
        val osidsNotPresent = (oidsHeader ushr 31) and 1
        if (oidsCount < 0 || pos + oidsCount.toLong() * 4L > bytes.size) return
        pos += oidsCount * 4

        /* 2. Skip OSIDs stream if present */
        var contextNotPresent = 1
        if (osidsNotPresent == 0) {
            if (pos + 4 > bytes.size) return
            val osidsHeader = bb.getInt(pos)
            pos += 4
            val osidsCount = osidsHeader and 0x00FFFFFF
            val osidsExtended = (osidsHeader ushr 30) and 1
            if (osidsCount < 0 || pos + osidsCount.toLong() * 4L > bytes.size) return
            pos += osidsCount * 4
            if (osidsExtended != 0) contextNotPresent = 0
        } else if (oidsExtendedPresent != 0) {
            contextNotPresent = 0
        }

        /* 3. Skip ContextIDs stream if present */
        if (contextNotPresent == 0) {
            if (pos + 4 > bytes.size) return
            val ctxHeader = bb.getInt(pos)
            pos += 4
            val ctxCount = ctxHeader and 0x00FFFFFF
            if (ctxCount < 0 || pos + ctxCount.toLong() * 4L > bytes.size) return
            pos += ctxCount * 4
        }

        val isHeadingNode = (jcid == JCID_TITLE_NODE || (jcid and 0xFFFF) == 0x000C)
        parsePropertySetAt(bytes, bb, pos, isHeadingNode, outParagraphs, outImages, 0)
    }

    private fun parsePropertySetAt(
        bytes: ByteArray,
        bb: ByteBuffer,
        startPos: Int,
        isHeadingNode: Boolean,
        outParagraphs: MutableList<OneNoteParagraph>,
        outImages: MutableList<Bitmap>,
        depth: Int
    ): Int {
        if (depth > 8 || startPos + 2 > bytes.size) return bytes.size
        val propCount = bb.getShort(startPos).toInt() and 0xFFFF
        var p = startPos + 2
        if (propCount == 0) return p
        if (propCount > 4096 || p + propCount * 4 > bytes.size) return bytes.size

        val prids = IntArray(propCount)
        for (i in 0 until propCount) {
            prids[i] = bb.getInt(p)
            p += 4
        }

        var asciiCharset: Charset = Charset.forName("windows-1252")
        val pendingAsciiPayloads = ArrayList<Pair<Int, ByteArray>>()

        for (prid in prids) {
            if (p > bytes.size) break
            val propId = prid and 0x03FFFFFF
            val propType = (prid ushr 26) and 0x1F
            when (propType) {
                0x01, 0x02, 0x08, 0x0A, 0x0C -> {
                    /* Zero-byte inline value or ID stored in header streams */
                }
                0x03 -> {
                    if (p + 1 > bytes.size) return bytes.size
                    val v = bytes[p].toInt() and 0xFF
                    if (propId == PROP_CHARSET_FOR_ASCII) {
                        asciiCharset = resolveGdiCharset(v)
                    }
                    p += 1
                }
                0x04 -> {
                    if (p + 2 > bytes.size) return bytes.size
                    val v = bb.getShort(p).toInt() and 0xFFFF
                    if (propId == PROP_CHARSET_FOR_ASCII) {
                        asciiCharset = resolveGdiCharset(v)
                    }
                    p += 2
                }
                0x05 -> {
                    if (p + 4 > bytes.size) return bytes.size
                    val v = bb.getInt(p)
                    if (propId == PROP_CHARSET_FOR_ASCII) {
                        asciiCharset = resolveGdiCharset(v)
                    }
                    p += 4
                }
                0x06 -> {
                    if (p + 8 > bytes.size) return bytes.size
                    p += 8
                }
                0x07 -> {
                    if (p + 4 > bytes.size) return bytes.size
                    val cb = bb.getInt(p)
                    p += 4
                    if (cb < 0 || p + cb > bytes.size) return bytes.size
                    if (cb > 0) {
                        when (propId) {
                            PROP_RICH_EDIT_TEXT_UNICODE,
                            PROP_CACHED_TITLE_STRING,
                            PROP_PAGE_TITLE_STRING -> {
                                val str = decodeUtf16LeProperty(bytes, p, cb)
                                if (str.isNotEmpty()) {
                                    val heading = isHeadingNode || propId == PROP_CACHED_TITLE_STRING || propId == PROP_PAGE_TITLE_STRING
                                    outParagraphs.add(OneNoteParagraph(str, heading))
                                }
                            }
                            PROP_TEXT_EXTENDED_ASCII,
                            PROP_TEXT_EXTENDED_ASCII_ALT -> {
                                pendingAsciiPayloads.add(propId to bytes.copyOfRange(p, p + cb))
                            }
                            PROP_PICTURE_CONTAINER -> {
                                if (outImages.size < 32) {
                                    EmbeddedImageScanner.decodeMetafileOrSvgBitmap(bytes, p, cb)?.let { outImages.add(it) }
                                }
                            }
                            PROP_AUTHOR_STRING -> {
                                /* Metadata author string intentionally omitted from body text */
                            }
                        }
                    }
                    p += cb
                }
                0x09, 0x0B, 0x0D -> {
                    /* Array of OIDs/OSIDs/ContextIDs stores 4-byte count in rgData */
                    if (p + 4 > bytes.size) return bytes.size
                    p += 4
                }
                0x10 -> {
                    /* SubPropertySet */
                    p = parsePropertySetAt(bytes, bb, p, isHeadingNode, outParagraphs, outImages, depth + 1)
                }
                0x11 -> {
                    /* ArrayOfPropertyValues: cElements (4B) + element PropertyID (4B) + elements */
                    if (p + 4 > bytes.size) return bytes.size
                    val count = bb.getInt(p)
                    p += 4
                    if (count == 0) continue
                    if (count < 0 || count > 4096 || p + 4 > bytes.size) return bytes.size
                    val elemPrid = bb.getInt(p)
                    p += 4
                    val elemType = (elemPrid ushr 26) and 0x1F
                    for (idx in 0 until count) {
                        p = skipOrParseElementValue(bytes, bb, p, elemType, isHeadingNode, outParagraphs, outImages, depth + 1)
                        if (p >= bytes.size) break
                    }
                }
                else -> return bytes.size
            }
        }

        for ((_, rawAscii) in pendingAsciiPayloads) {
            val decoded = String(rawAscii, asciiCharset)
                .trimEnd('\u0000')
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .trim()
            if (decoded.isNotEmpty()) {
                outParagraphs.add(OneNoteParagraph(decoded, isHeadingNode))
            }
        }
        return p
    }

    private fun skipOrParseElementValue(
        bytes: ByteArray,
        bb: ByteBuffer,
        pos: Int,
        elemType: Int,
        isHeadingNode: Boolean,
        outParagraphs: MutableList<OneNoteParagraph>,
        outImages: MutableList<Bitmap>,
        depth: Int
    ): Int {
        return when (elemType) {
            0x01, 0x02, 0x08, 0x0A, 0x0C -> pos
            0x03 -> pos + 1
            0x04 -> pos + 2
            0x05, 0x09, 0x0B, 0x0D -> pos + 4
            0x06 -> pos + 8
            0x07 -> {
                if (pos + 4 > bytes.size) bytes.size
                else {
                    val cb = bb.getInt(pos)
                    if (cb < 0 || pos + 4 + cb > bytes.size) bytes.size else pos + 4 + cb
                }
            }
            0x10 -> parsePropertySetAt(bytes, bb, pos, isHeadingNode, outParagraphs, outImages, depth)
            else -> bytes.size
        }
    }

    private fun decodeUtf16LeProperty(bytes: ByteArray, offset: Int, length: Int): String {
        val evenLen = length and -2
        if (evenLen <= 0 || offset + evenLen > bytes.size) return ""
        return String(bytes, offset, evenLen, StandardCharsets.UTF_16LE)
            .trimEnd('\u0000')
            .replace("\u000B", "\n")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .trim()
    }

    private fun resolveGdiCharset(gdiCharset: Int): Charset {
        return try {
            when (gdiCharset and 0xFF) {
                204 -> Charset.forName("windows-1251")
                128 -> Charset.forName("Shift_JIS")
                129 -> Charset.forName("EUC-KR")
                134 -> Charset.forName("GBK")
                136 -> Charset.forName("Big5")
                161 -> Charset.forName("windows-1253")
                162 -> Charset.forName("windows-1254")
                177 -> Charset.forName("windows-1255")
                178 -> Charset.forName("windows-1256")
                186 -> Charset.forName("windows-1257")
                238 -> Charset.forName("windows-1250")
                else -> Charset.forName("windows-1252")
            }
        } catch (_: Throwable) {
            StandardCharsets.ISO_8859_1
        }
    }

    private fun parseFileDataStoreObject(
        source: ZeroCacheReadableSource,
        ref: ChunkRef,
        fileSize: Long
    ): Bitmap? {
        /* [MS-ONESTORE] §2.5.21 FileDataStoreObject: guidHeader (16B) + cbLength (8B) + unused (4B) + reserved (8B) + FileData (cbLength) + guidFooter (16B) */
        if (ref.cb < 52L || ref.cb > 24L * 1024L * 1024L || ref.stp + ref.cb > fileSize) return null
        val hdr = readBytesAt(source, ref.stp, 36) ?: return null
        if (!matchesGuid(hdr, 0, GUID_FILE_DATA_STORE_OBJECT)) return null
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        val payloadLen = bb.getLong(16)
        if (payloadLen !in 16L..(ref.cb - 36L) || payloadLen > 16L * 1024L * 1024L) return null
        val payload = readBytesAt(source, ref.stp + 36L, payloadLen.toInt()) ?: return null
        return EmbeddedImageScanner.decodeMetafileOrSvgBitmap(payload, 0, payload.size)
    }

    private fun matchesGuid(data: ByteArray, offset: Int, expected: ByteArray): Boolean {
        if (offset < 0 || offset + expected.size > data.size) return false
        for (i in expected.indices) {
            if (data[offset + i] != expected[i]) return false
        }
        return true
    }

    private fun readBytesAt(source: ZeroCacheReadableSource, offset: Long, len: Int): ByteArray? {
        if (offset < 0L || len <= 0) return null
        val direct = ByteBuffer.allocateDirect(len)
        val got = source.readAt(offset, direct)
        if (got < len) return null
        direct.flip()
        val out = ByteArray(len)
        direct.get(out)
        return out
    }
}

class OneNoteDocumentSession(private val pfd: ParcelFileDescriptor) : DocumentSession {
    @Volatile private var isClosed = false
    @Volatile private var lastErrorMsg: String? = null
    private val pages = mutableListOf<String>()
    private val embeddedImages = mutableListOf<Bitmap>()
    private var fullText = ""
    private val textPaint = TextPaint().apply {
        color = Color.rgb(30, 32, 38)
        textSize = 24f
        typeface = Typeface.SANS_SERIF
        isAntiAlias = true
    }

    init {
        try {
            val source = ZeroCacheReadableSource(pfd)
            if (source.size < 1024L) {
                lastErrorMsg = "OneNote (.one) file is truncated (< 1024 bytes)."
            } else {
                val parsed = MsOneStoreParser.parse(source)
                if (parsed == null) {
                    lastErrorMsg = "Invalid [MS-ONESTORE] header or corrupted FileNodeList root."
                } else if (parsed.isEncrypted) {
                    lastErrorMsg = "UNSUPPORTED_ENCRYPTION: Password decryption for encrypted OneNote (.one) sections is not supported in this version."
                } else {
                    embeddedImages.addAll(parsed.images)
                    val sb = StringBuilder()
                    var emittedHeading = false
                    for (para in parsed.paragraphs) {
                        if (para.isHeading && !emittedHeading && para.text.length <= 140 && !para.text.contains('\n')) {
                            sb.append("<h1>").append(para.text).append("</h1>\n")
                            emittedHeading = true
                        } else if (para.isHeading && para.text.length <= 140 && !para.text.contains('\n')) {
                            sb.append("<h2>").append(para.text).append("</h2>\n")
                        } else {
                            sb.append(para.text).append('\n')
                        }
                    }
                    for (imgIdx in embeddedImages.indices) {
                        sb.append("[IMAGE:$imgIdx]\n")
                    }
                    fullText = sb.toString().trim()
                }
            }
        } catch (e: Exception) {
            lastErrorMsg = "OneNote read error: ${e.localizedMessage}"
        }
        if (fullText.isBlank() && embeddedImages.isEmpty() && lastErrorMsg == null) {
            lastErrorMsg = "OneNote section contains no readable text or embedded media."
        }
        EbookTextSession.paginateRichText(fullText, embeddedImages.size, pages)
    }

    override val pageCount: Int get() = pages.size.coerceAtLeast(1)
    override fun getLastError(): String? = lastErrorMsg

    @Synchronized
    override fun getPageText(pageIndex: Int): String {
        if (pageIndex == -1) return fullText
        val cleanIdx = (pageIndex and PAGE_INDEX_MASK).coerceIn(0, (pages.size - 1).coerceAtLeast(0))
        return pages.getOrElse(cleanIdx) { "" }
    }

    @Synchronized
    override fun renderTile(pageIndex: Int, tileX: Int, tileY: Int, zoomPermille: Int, bitmap: Bitmap) {
        renderOneNoteRegionInternal(pageIndex, tileX, tileY, bitmap.width, bitmap.height, zoomPermille, bitmap)
    }

    @Synchronized
    override fun renderRegionTile(
        pageIndex: Int,
        tileCenterX: Int,
        tileCenterY: Int,
        referenceWidth: Int,
        referenceHeight: Int,
        zoomPermille: Int,
        tileBitmap: Bitmap
    ) {
        renderOneNoteRegionInternal(pageIndex, tileCenterX, tileCenterY, referenceWidth, referenceHeight, zoomPermille, tileBitmap)
    }

    private fun renderOneNoteRegionInternal(
        pageIndex: Int,
        tileX: Int,
        tileY: Int,
        refWidth: Int,
        refHeight: Int,
        zoomPermille: Int,
        bitmap: Bitmap
    ) {
        if (isClosed) return
        val isLightTheme = (pageIndex and LIGHT_THEME_PAGE_FLAG) != 0
        val isIllustrationOnly = (pageIndex and ILLUSTRATION_ONLY_PAGE_FLAG) != 0
        val cleanIdx = (pageIndex and PAGE_INDEX_MASK).coerceIn(0, (pageCount - 1).coerceAtLeast(0))
        val effectivePageIndex = if (isIllustrationOnly) {
            (pageIndex and LIGHT_THEME_PAGE_FLAG.inv())
        } else {
            cleanIdx
        }
        val zoom = (zoomPermille / 1000f).coerceIn(0.5f, 8.0f)
        val canvas = Canvas(bitmap)
        if (bitmap.width != refWidth || bitmap.height != refHeight) {
            canvas.translate((bitmap.width - refWidth) * 0.5f, (bitmap.height - refHeight) * 0.5f)
        }
        EbookTextSession.renderRichDocumentPageToCanvas(
            canvas = canvas,
            bitmapWidth = refWidth,
            bitmapHeight = refHeight,
            pageIndex = effectivePageIndex,
            tileX = tileX,
            tileY = tileY,
            zoom = zoom,
            isLightTheme = isLightTheme,
            pageText = getPageText(cleanIdx),
            embeddedImages = embeddedImages,
            baseTextPaint = textPaint
        )
    }

    @Synchronized
    override fun search(query: String, startPage: Int): Long {
        if (query.isBlank() || isClosed) return -1L
        val start = startPage.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
        for (i in start until pages.size) if (pages[i].contains(query, true)) return i.toLong()
        for (i in 0 until start) if (pages[i].contains(query, true)) return i.toLong()
        return -1L
    }

    @Synchronized
    override fun close() {
        if (isClosed) return
        isClosed = true
        embeddedImages.forEach { if (!it.isRecycled) it.recycle() }
        embeddedImages.clear()
        try { pfd.close() } catch (_: Exception) {}
    }
}

/**
 * Container preview & XMP/OLE2 metadata extractor for `MAX` (Autodesk 3ds Max), `RVT` (Autodesk Revit),
 * and `INDD` (Adobe InDesign).
 */
class ProprietaryContainerPreviewSession(
    private val pfd: ParcelFileDescriptor,
    private val format: DetectedFormat,
    private val extension: String
) : DocumentSession {
    @Volatile private var isClosed = false
    @Volatile private var lastErrorMsg: String? = null
    private val pages = mutableListOf<String>()
    private val embeddedImages = mutableListOf<Bitmap>()
    private var fullText = ""
    private val textPaint = TextPaint().apply {
        color = Color.rgb(30, 32, 38)
        textSize = 24f
        typeface = Typeface.SANS_SERIF
        isAntiAlias = true
    }

    init {
        try {
            val source = ZeroCacheReadableSource(pfd)
            val size = minOf(source.size, 64L * 1024L * 1024L).toInt()
            if (size <= 0) {
                lastErrorMsg = "Project container file is empty."
            } else {
                val buf = ByteBuffer.allocateDirect(size)
                val r = source.readAt(0L, buf)
                val bytes = ByteArray(r.coerceAtLeast(0))
                if (r > 0) {
                    buf.flip()
                    buf.get(bytes)
                }
                parsePreviewAndMetadata(bytes)
            }
        } catch (e: Exception) {
            lastErrorMsg = "Container preview read error: ${e.localizedMessage}"
        }
        EbookTextSession.paginateRichText(fullText, embeddedImages.size, pages)
    }

    private fun parsePreviewAndMetadata(bytes: ByteArray) {
        val sb = StringBuilder()
        val label = when {
            format == DetectedFormat.RVT || extension == "rvt" -> "Revit BIM Project (.rvt)"
            format == DetectedFormat.MAX || extension == "max" -> "3ds Max Scene (.max)"
            format == DetectedFormat.INDD || extension == "indd" -> "InDesign Document (.indd)"
            else -> "Project Container (.${extension.uppercase(Locale.ROOT)})"
        }
        sb.append("<h1>").append(label).append("</h1>\n")

        val cfb = Ole2CfbContainer(bytes)
        if (cfb.isValid) {
            val streamNames = cfb.listStreams().map { "${it.name} (${it.size} B)" }
            if (streamNames.isNotEmpty()) {
                sb.append("<h2>OLE2 Container Streams</h2>\n")
                streamNames.take(25).forEach { sb.append("• ").append(it).append('\n') }
            }

            cfb.readStream("BasicFileInfo")?.let { infoBytes ->
                val infoText = String(infoBytes, StandardCharsets.UTF_16LE)
                    .replace('\u0000', ' ')
                    .lines()
                    .map { it.trim() }
                    .filter { it.length >= 3 }
                    .joinToString("\n")
                if (infoText.isNotBlank()) {
                    sb.append("<h2>Project Metadata (BasicFileInfo)</h2>\n").append(infoText).append("\n")
                }
            }

            cfb.readStream("RevitPreview4.0")?.let { prevBytes ->
                embeddedImages.addAll(EmbeddedImageScanner.scanBinaryForImages(prevBytes, 4))
            }

            if (embeddedImages.isEmpty()) {
                for (entry in cfb.listStreams()) {
                    if (embeddedImages.size >= 6) break
                    val sBytes = cfb.readStream(entry.name) ?: continue
                    embeddedImages.addAll(EmbeddedImageScanner.scanBinaryForImages(sBytes, 4))
                }
            }
        }

        val latinStr = String(bytes, 0, minOf(bytes.size, 8 * 1024 * 1024), StandardCharsets.ISO_8859_1)
        val xmpImgMatches = Regex("<xmpGImg:image>([\\s\\S]*?)</xmpGImg:image>", RegexOption.IGNORE_CASE).findAll(latinStr)
        for (m in xmpImgMatches) {
            if (embeddedImages.size >= 8) break
            val b64 = m.groupValues[1].replace("&#xA;", "\n").replace("\\s+".toRegex(), "").trim()
            if (b64.length in 64..(16 * 1024 * 1024)) {
                try {
                    val imgBytes = Base64.decode(b64, Base64.DEFAULT)
                    EmbeddedImageScanner.decodeMetafileOrSvgBitmap(imgBytes, 0, imgBytes.size)?.let {
                        embeddedImages.add(it)
                    }
                } catch (_: Throwable) {}
            }
        }

        if (embeddedImages.isEmpty()) {
            embeddedImages.addAll(EmbeddedImageScanner.scanBinaryForImages(bytes, 6))
        }

        for (imgIdx in embeddedImages.indices) {
            sb.append("[IMAGE:$imgIdx]\n")
        }

        val xmpTagRegex = Regex("<(dc:title|dc:creator|dc:description|xmp:CreatorTool|xmp:CreateDate|xmp:ModifyDate)[^>]*>([\\s\\S]*?)</\\1>", RegexOption.IGNORE_CASE)
        val xmpFields = ArrayList<String>()
        for (m in xmpTagRegex.findAll(latinStr)) {
            val key = m.groupValues[1]
            val valClean = m.groupValues[2].replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
            if (valClean.isNotEmpty()) {
                xmpFields.add("$key\t$valClean")
            }
        }
        if (xmpFields.isNotEmpty()) {
            sb.append("<h2>XMP Document Properties</h2>\n")
            sb.append("Property\tValue\n")
            xmpFields.forEach { sb.append(it).append('\n') }
        }

        fullText = sb.toString().trim()
    }

    override val pageCount: Int get() = pages.size.coerceAtLeast(1)
    override fun getLastError(): String? = lastErrorMsg

    @Synchronized
    override fun getPageText(pageIndex: Int): String {
        if (pageIndex == -1) return fullText
        val cleanIdx = (pageIndex and PAGE_INDEX_MASK).coerceIn(0, (pages.size - 1).coerceAtLeast(0))
        return pages.getOrElse(cleanIdx) { "" }
    }

    @Synchronized
    override fun renderTile(pageIndex: Int, tileX: Int, tileY: Int, zoomPermille: Int, bitmap: Bitmap) {
        renderOneNoteRegionInternal(pageIndex, tileX, tileY, bitmap.width, bitmap.height, zoomPermille, bitmap)
    }

    @Synchronized
    override fun renderRegionTile(
        pageIndex: Int,
        tileCenterX: Int,
        tileCenterY: Int,
        referenceWidth: Int,
        referenceHeight: Int,
        zoomPermille: Int,
        tileBitmap: Bitmap
    ) {
        renderOneNoteRegionInternal(pageIndex, tileCenterX, tileCenterY, referenceWidth, referenceHeight, zoomPermille, tileBitmap)
    }

    private fun renderOneNoteRegionInternal(
        pageIndex: Int,
        tileX: Int,
        tileY: Int,
        refWidth: Int,
        refHeight: Int,
        zoomPermille: Int,
        bitmap: Bitmap
    ) {
        if (isClosed) return
        val isLightTheme = (pageIndex and LIGHT_THEME_PAGE_FLAG) != 0
        val isIllustrationOnly = (pageIndex and ILLUSTRATION_ONLY_PAGE_FLAG) != 0
        val cleanIdx = (pageIndex and PAGE_INDEX_MASK).coerceIn(0, (pageCount - 1).coerceAtLeast(0))
        val effectivePageIndex = if (isIllustrationOnly) {
            (pageIndex and LIGHT_THEME_PAGE_FLAG.inv())
        } else {
            cleanIdx
        }
        val zoom = (zoomPermille / 1000f).coerceIn(0.5f, 8.0f)
        val canvas = Canvas(bitmap)
        if (bitmap.width != refWidth || bitmap.height != refHeight) {
            canvas.translate((bitmap.width - refWidth) * 0.5f, (bitmap.height - refHeight) * 0.5f)
        }
        EbookTextSession.renderRichDocumentPageToCanvas(
            canvas = canvas,
            bitmapWidth = refWidth,
            bitmapHeight = refHeight,
            pageIndex = effectivePageIndex,
            tileX = tileX,
            tileY = tileY,
            zoom = zoom,
            isLightTheme = isLightTheme,
            pageText = getPageText(cleanIdx),
            embeddedImages = embeddedImages,
            baseTextPaint = textPaint
        )
    }

    @Synchronized
    override fun search(query: String, startPage: Int): Long {
        if (query.isBlank() || isClosed) return -1L
        val start = startPage.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
        for (i in start until pages.size) if (pages[i].contains(query, true)) return i.toLong()
        for (i in 0 until start) if (pages[i].contains(query, true)) return i.toLong()
        return -1L
    }

    @Synchronized
    override fun close() {
        if (isClosed) return
        isClosed = true
        embeddedImages.forEach { if (!it.isRecycled) it.recycle() }
        embeddedImages.clear()
        try { pfd.close() } catch (_: Exception) {}
    }
}
