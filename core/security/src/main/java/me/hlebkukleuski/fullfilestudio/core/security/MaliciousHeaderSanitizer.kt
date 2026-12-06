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

package me.hlebkukleuski.fullfilestudio.core.security

import java.io.ByteArrayInputStream
import java.io.FileDescriptor
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.ZipInputStream
import me.hlebkukleuski.fullfilestudio.core.engine.DetectedFormat

/**
 * First-line anti-exploit gatekeeper that inspects file headers and container XML streams
 * before handing descriptors to format parsers. Blocks executable binaries, polyglot
 * container injections, decompression bombs, and XML External Entity (XXE) / DTD payloads
 * across both plain/GZIP XML documents and ZIP-packaged XML containers (`OOXML`, `ODF`,
 * `EPUB`, `FBZ`, `3MF`, `USDZ`, `ZAE`) without entry-count or prefix-length blind spots.
 */
object MaliciousHeaderSanitizer {

    private const val MAX_TOTAL_XML_SCAN_UNCOMPRESSED_BYTES = 256L * 1024L * 1024L
    private const val MAX_CENTRAL_DIRECTORY_ENTRIES = 65_535
    private const val STREAM_CHUNK_BYTES = 16 * 1024

    data class SanitizationReport(
        val isSafe: Boolean,
        val threatDescription: String? = null
    )

    data class CachedZipEntry(
        val rawName: String,
        val method: Int,
        val compSize: Long,
        val uncompSize: Long,
        val localHeaderOffset: Long,
        val isEncrypted: Boolean
    )

    private data class CachedZipIndex(
        val fileSize: Long,
        val entries: List<CachedZipEntry>
    )

    private val threadLocalZipIndex = ThreadLocal<CachedZipIndex?>()

    fun getCachedZipEntries(expectedFileSize: Long): List<CachedZipEntry>? {
        val cached = threadLocalZipIndex.get() ?: return null
        return if (cached.fileSize == expectedFileSize) cached.entries else null
    }

    fun clearCachedZipEntries() {
        threadLocalZipIndex.remove()
    }

    fun inspect(buffer: ByteBuffer, format: DetectedFormat): SanitizationReport {
        if (format == DetectedFormat.ELF || format == DetectedFormat.DEX || format == DetectedFormat.APK) {
            return SanitizationReport(
                isSafe = false,
                threatDescription = "Executable machine code ($format) detected. Direct execution is blocked."
            )
        }

        if (format == DetectedFormat.CORRUPTED_CONTAINER) {
            return SanitizationReport(
                isSafe = false,
                threatDescription = "Corrupted or malformed archive container header."
            )
        }

        val limit = buffer.limit()
        if (limit <= 0) return SanitizationReport(isSafe = true)

        val savedPos = buffer.position()
        val savedOrder = buffer.order()
        try {
            buffer.order(ByteOrder.BIG_ENDIAN)

            if (limit >= 4) {
                val m32 = buffer.getInt(0)
                val isElfOrMachO = m32 == 0x7F454C46 ||
                    m32 == -0x01120532 ||
                    m32 == -0x01120531 ||
                    m32 == -0x31051202 ||
                    m32 == -0x30051202
                val isPeMz = ((m32 ushr 16) == 0x4D5A) && isLikelyMzBinaryExecutable(buffer, limit)

                if (isElfOrMachO || isPeMz) {
                    return SanitizationReport(
                        isSafe = false,
                        threatDescription = "Executable binary header detected (PE/Mach-O/ELF)."
                    )
                }
            }

            if (format == DetectedFormat.PDF) {
                val checkLimit = minOf(limit, 1024)
                for (i in 4 until checkLimit - 4) {
                    val sig = buffer.getInt(i)
                    if (sig == 0x504B0304 || sig == 0x7F454C46) {
                        return SanitizationReport(
                            isSafe = false,
                            threatDescription = "Polyglot container injection detected inside PDF header."
                        )
                    }
                }
            }

            val scanSize = minOf(limit, 65536)
            val rawBytes = ByteArray(scanSize)
            buffer.position(0)
            buffer.get(rawBytes)

            val isZipHeader = rawBytes.size >= 4 &&
                rawBytes[0] == 0x50.toByte() &&
                rawBytes[1] == 0x4B.toByte() &&
                rawBytes[2] == 0x03.toByte() &&
                rawBytes[3] == 0x04.toByte()

            if (isZipHeader) {
                if (containsZipStreamXmlXxePayload(ByteArrayInputStream(rawBytes))) {
                    return SanitizationReport(
                        isSafe = false,
                        threatDescription = "Blocked potential XXE injection inside ZIP XML entry."
                    )
                }
                return SanitizationReport(isSafe = true)
            }

            val isGzipHeader = rawBytes.size >= 2 &&
                rawBytes[0] == 0x1F.toByte() &&
                rawBytes[1] == 0x8B.toByte()

            if (format == DetectedFormat.SVGZ || isGzipHeader) {
                if (containsGzipXmlXxePayload(ByteArrayInputStream(rawBytes))) {
                    return SanitizationReport(
                        isSafe = false,
                        threatDescription = "Blocked potential XXE injection inside GZIP XML stream."
                    )
                }
                return SanitizationReport(isSafe = true)
            }

            if (format in setOf(
                    DetectedFormat.SVG,
                    DetectedFormat.FB2,
                    DetectedFormat.OFFICE_XML,
                    DetectedFormat.MHTML,
                    DetectedFormat.PLAINTEXT
                ) || looksLikeXmlMarkup(rawBytes)
            ) {
                if (XmlSecurity.containsDangerousXmlDeclarations(rawBytes)) {
                    return SanitizationReport(
                        isSafe = false,
                        threatDescription = "Blocked potential XXE injection (external XML entities and DTDs are forbidden)."
                    )
                }
            }

            return SanitizationReport(isSafe = true)
        } finally {
            buffer.position(savedPos)
            buffer.order(savedOrder)
        }
    }

    private fun looksLikeXmlMarkup(bytes: ByteArray): Boolean {
        val sampleLen = minOf(bytes.size, 512)
        if (sampleLen < 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        if ((b0 == 0xFF && b1 == 0xFE) || (b0 == 0xFE && b1 == 0xFF) || b0 == 0x00 || b1 == 0x00) {
            return true
        }
        val ascii = String(bytes, 0, sampleLen, StandardCharsets.ISO_8859_1).trimStart().lowercase(Locale.ROOT)
        return ascii.startsWith("<?xml") ||
            ascii.startsWith("<!doctype") ||
            ascii.startsWith("<svg") ||
            ascii.startsWith("<collada") ||
            ascii.startsWith("<materialx")
    }

    private fun isXmlEntryName(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower.endsWith(".xml") ||
            lower.endsWith(".rels") ||
            lower.endsWith(".dae") ||
            lower.endsWith(".mtlx") ||
            lower.endsWith(".svg") ||
            lower.endsWith(".opf") ||
            lower.endsWith(".ncx") ||
            lower.endsWith(".xhtml") ||
            lower.endsWith(".html") ||
            lower.endsWith(".htm") ||
            lower.endsWith(".fb2") ||
            lower.endsWith(".model")
    }

    private fun containsGzipXmlXxePayload(input: InputStream): Boolean {
        return try {
            GZIPInputStream(input, STREAM_CHUNK_BYTES).use { gis ->
                val scanner = XmlSecurity.StreamingDeclarationScanner()
                val scratch = ByteArray(STREAM_CHUNK_BYTES)
                var total = 0L
                while (true) {
                    val r = try { gis.read(scratch) } catch (_: Throwable) { -1 }
                    if (r <= 0) break
                    total += r
                    if (total > MAX_TOTAL_XML_SCAN_UNCOMPRESSED_BYTES) return true
                    if (scanner.feedBytes(scratch, 0, r)) return true
                }
                scanner.finishBytes()
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun containsZipStreamXmlXxePayload(input: InputStream): Boolean {
        return try {
            ZipInputStream(input).use { zis ->
                val scratch = ByteArray(STREAM_CHUNK_BYTES)
                var totalScanned = 0L
                while (true) {
                    val entry = try { zis.nextEntry } catch (_: Throwable) { null } ?: break
                    if (entry.isDirectory || !isXmlEntryName(entry.name)) continue
                    val scanner = XmlSecurity.StreamingDeclarationScanner()
                    while (true) {
                        val r = try { zis.read(scratch) } catch (_: Throwable) { -1 }
                        if (r <= 0) break
                        totalScanned += r
                        if (totalScanned > MAX_TOTAL_XML_SCAN_UNCOMPRESSED_BYTES) return true
                        if (scanner.feedBytes(scratch, 0, r)) return true
                    }
                    if (scanner.finishBytes()) return true
                }
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Inspects a seekable [FileDescriptor] end-to-end in `O(1)` streaming memory:
     * - Validates executable/polyglot magic bytes on [headerBuffer].
     * - For ZIP-packaged XML containers (`DOCX`, `XLSX`, `PPTX`, `ODF`, `EPUB`, `3MF`, `ZAE`, `USDZ`),
     *   walks every XML entry in the ZIP Central Directory via `pread` and streams the full stored
     *   or deflated byte stream through [XmlSecurity.StreamingDeclarationScanner].
     * - For plain XML or GZIP (`SVGZ`) descriptors, streams the entire descriptor through the same
     *   stateful FSA so declarations placed past arbitrary megabytes of comments or whitespace are caught.
     */
    fun inspectDescriptor(
        fd: FileDescriptor,
        headerBuffer: ByteBuffer,
        format: DetectedFormat
    ): SanitizationReport {
        val prefixReport = inspect(headerBuffer, format)
        if (!prefixReport.isSafe) return prefixReport

        val savedPos = headerBuffer.position()
        val limit = headerBuffer.limit()
        val b0 = if (limit >= 1) headerBuffer.get(0).toInt() and 0xFF else -1
        val b1 = if (limit >= 2) headerBuffer.get(1).toInt() and 0xFF else -1
        val b2 = if (limit >= 3) headerBuffer.get(2).toInt() and 0xFF else -1
        val b3 = if (limit >= 4) headerBuffer.get(3).toInt() and 0xFF else -1
        headerBuffer.position(savedPos)

        val isZipHeader = limit >= 4 && b0 == 0x50 && b1 == 0x4B && b2 == 0x03 && b3 == 0x04
        if (isZipHeader) {
            if (containsZipCentralDirectoryXxePayload(fd)) {
                return SanitizationReport(
                    isSafe = false,
                    threatDescription = "Blocked potential XXE injection inside compressed XML container."
                )
            }
            return SanitizationReport(isSafe = true)
        }

        val isGzipHeader = limit >= 2 && b0 == 0x1F && b1 == 0x8B
        if (format == DetectedFormat.SVGZ || isGzipHeader) {
            if (containsGzipDescriptorXxePayload(fd)) {
                return SanitizationReport(
                    isSafe = false,
                    threatDescription = "Blocked potential XXE injection inside GZIP XML container."
                )
            }
            return SanitizationReport(isSafe = true)
        }

        if (format in setOf(
                DetectedFormat.SVG,
                DetectedFormat.FB2,
                DetectedFormat.OFFICE_XML
            ) || isLikelyXmlHeaderPrefix(headerBuffer)
        ) {
            if (containsPlainDescriptorXmlXxePayload(fd)) {
                return SanitizationReport(
                    isSafe = false,
                    threatDescription = "Blocked potential XXE injection in XML descriptor."
                )
            }
        }
        return SanitizationReport(isSafe = true)
    }

    private fun isLikelyXmlHeaderPrefix(headerBuffer: ByteBuffer): Boolean {
        val saved = headerBuffer.position()
        return try {
            val n = minOf(headerBuffer.limit(), 512)
            if (n < 4) return false
            val sample = ByteArray(n)
            headerBuffer.position(0)
            headerBuffer.get(sample)
            looksLikeXmlMarkup(sample)
        } finally {
            headerBuffer.position(saved)
        }
    }

    private class PreadInputStream(
        private val source: ZeroCacheReadableSource,
        startOffset: Long,
        private val endOffsetExclusive: Long
    ) : InputStream() {
        private var pos = startOffset
        private val directBuf = ByteBuffer.allocateDirect(STREAM_CHUNK_BYTES)

        override fun read(): Int {
            val one = ByteArray(1)
            val r = read(one, 0, 1)
            return if (r == 1) one[0].toInt() and 0xFF else -1
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len <= 0) return 0
            val avail = endOffsetExclusive - pos
            if (avail <= 0L) return -1
            val toRead = minOf(len.toLong(), directBuf.capacity().toLong(), avail).toInt()
            directBuf.clear()
            directBuf.limit(toRead)
            val got = source.readAt(pos, directBuf)
            if (got <= 0) return -1
            directBuf.flip()
            directBuf.get(b, off, got)
            pos += got
            return got
        }
    }

    private fun containsPlainDescriptorXmlXxePayload(fd: FileDescriptor): Boolean {
        val source = ZeroCacheReadableSource(fd)
        val size = source.size
        if (size < 6L) return false
        PreadInputStream(source, 0L, minOf(size, MAX_TOTAL_XML_SCAN_UNCOMPRESSED_BYTES)).use { stream ->
            return XmlSecurity.containsDangerousXmlDeclarations(stream, MAX_TOTAL_XML_SCAN_UNCOMPRESSED_BYTES)
        }
    }

    private fun containsGzipDescriptorXxePayload(fd: FileDescriptor): Boolean {
        val source = ZeroCacheReadableSource(fd)
        val size = source.size
        if (size < 10L) return false
        PreadInputStream(source, 0L, size).use { stream ->
            return containsGzipXmlXxePayload(stream)
        }
    }

    private fun containsZipCentralDirectoryXxePayload(fd: FileDescriptor): Boolean {
        val source = ZeroCacheReadableSource(fd)
        val fileSize = source.size
        if (fileSize < 22L) return false

        val tailLen = minOf(fileSize, 65_557L).toInt()
        val tailBuf = ByteBuffer.allocateDirect(tailLen)
        val gotTail = source.readAt(fileSize - tailLen, tailBuf)
        if (gotTail < 22) return false
        tailBuf.flip()
        val tail = ByteArray(gotTail)
        tailBuf.get(tail)

        var eocdPos = -1
        for (i in (tail.size - 22) downTo 0) {
            if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4B.toByte() &&
                tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
            ) {
                eocdPos = i
                break
            }
        }
        if (eocdPos < 0) {
            return PreadInputStream(source, 0L, minOf(fileSize, MAX_TOTAL_XML_SCAN_UNCOMPRESSED_BYTES)).use { stream ->
                containsZipStreamXmlXxePayload(stream)
            }
        }
        val tbb = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
        val cdSize = tbb.getInt(eocdPos + 12).toLong() and 0xFFFFFFFFL
        val cdOffset = tbb.getInt(eocdPos + 16).toLong() and 0xFFFFFFFFL
        if (cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL ||
            cdSize <= 0L || cdSize > 32L * 1024L * 1024L || cdOffset < 0L || cdOffset + cdSize > fileSize
        ) {
            return PreadInputStream(source, 0L, minOf(fileSize, MAX_TOTAL_XML_SCAN_UNCOMPRESSED_BYTES)).use { stream ->
                containsZipStreamXmlXxePayload(stream)
            }
        }

        val cdDirect = ByteBuffer.allocateDirect(cdSize.toInt())
        val gotCd = source.readAt(cdOffset, cdDirect)
        if (gotCd < 46) return false
        cdDirect.flip()
        val cdBytes = ByteArray(gotCd)
        cdDirect.get(cdBytes)
        val cbb = ByteBuffer.wrap(cdBytes).order(ByteOrder.LITTLE_ENDIAN)

        val lfhBuf = ByteBuffer.allocateDirect(30)
        val rawSliceBuf = ByteBuffer.allocateDirect(STREAM_CHUNK_BYTES)
        val compChunk = ByteArray(STREAM_CHUNK_BYTES)
        val inflateChunk = ByteArray(STREAM_CHUNK_BYTES)
        val cachedEntries = ArrayList<CachedZipEntry>()
        var pos = 0
        var cdEntriesVisited = 0
        var totalUncompressedXmlBytes = 0L

        while (pos + 46 <= cdBytes.size && cdEntriesVisited < MAX_CENTRAL_DIRECTORY_ENTRIES) {
            if (cbb.getInt(pos) != 0x02014B50) break
            cdEntriesVisited++
            val gpFlags = cbb.getShort(pos + 8).toInt() and 0xFFFF
            val method = cbb.getShort(pos + 10).toInt() and 0xFFFF
            val compSize = cbb.getInt(pos + 20).toLong() and 0xFFFFFFFFL
            val uncompSize = cbb.getInt(pos + 24).toLong() and 0xFFFFFFFFL
            val nameLen = cbb.getShort(pos + 28).toInt() and 0xFFFF
            val extraLen = cbb.getShort(pos + 30).toInt() and 0xFFFF
            val commentLen = cbb.getShort(pos + 32).toInt() and 0xFFFF
            val localHeaderOff = cbb.getInt(pos + 42).toLong() and 0xFFFFFFFFL
            val nextPos = pos + 46 + nameLen + extraLen + commentLen
            if (pos + 46 + nameLen > cdBytes.size) break

            val entryName = String(cdBytes, pos + 46, nameLen, StandardCharsets.UTF_8)
            if (!entryName.endsWith("/")) {
                cachedEntries.add(
                    CachedZipEntry(
                        rawName = entryName,
                        method = method,
                        compSize = compSize,
                        uncompSize = uncompSize,
                        localHeaderOffset = localHeaderOff,
                        isEncrypted = (gpFlags and 0x01) != 0
                    )
                )
            }
            if (!entryName.endsWith("/") && isXmlEntryName(entryName) && compSize > 0L && localHeaderOff + 30L < fileSize) {
                lfhBuf.clear()
                if (source.readAt(localHeaderOff, lfhBuf) == 30) {
                    lfhBuf.flip()
                    lfhBuf.order(ByteOrder.LITTLE_ENDIAN)
                    if (lfhBuf.getInt(0) == 0x04034B50) {
                        val lfhNameLen = lfhBuf.getShort(26).toInt() and 0xFFFF
                        val lfhExtraLen = lfhBuf.getShort(28).toInt() and 0xFFFF
                        val dataOff = localHeaderOff + 30L + lfhNameLen + lfhExtraLen
                        val maxReadableComp = minOf(compSize, (fileSize - dataOff).coerceAtLeast(0L))
                        if (maxReadableComp > 0L) {
                            when (method) {
                                0 -> {
                                    val allowCatalog = entryName.endsWith(".svg", ignoreCase = true) ||
                                        entryName.endsWith(".xhtml", ignoreCase = true) ||
                                        entryName.endsWith(".html", ignoreCase = true) ||
                                        entryName.endsWith(".htm", ignoreCase = true)
                                    val scanner = XmlSecurity.StreamingDeclarationScanner(allowCatalogPublicDoctype = allowCatalog)
                                    var readSoFar = 0L
                                    while (readSoFar < maxReadableComp && !scanner.rootElementReached) {
                                        val step = minOf(STREAM_CHUNK_BYTES.toLong(), maxReadableComp - readSoFar).toInt()
                                        rawSliceBuf.clear()
                                        rawSliceBuf.limit(step)
                                        val got = source.readAt(dataOff + readSoFar, rawSliceBuf)
                                        if (got <= 0) break
                                        rawSliceBuf.flip()
                                        rawSliceBuf.get(compChunk, 0, got)
                                        readSoFar += got
                                        totalUncompressedXmlBytes += got
                                        if (totalUncompressedXmlBytes > MAX_TOTAL_XML_SCAN_UNCOMPRESSED_BYTES) return true
                                        if (scanner.feedBytes(compChunk, 0, got)) return true
                                    }
                                    if (scanner.finishBytes()) return true
                                }
                                8 -> {
                                    val allowCatalog = entryName.endsWith(".svg", ignoreCase = true) ||
                                        entryName.endsWith(".xhtml", ignoreCase = true) ||
                                        entryName.endsWith(".html", ignoreCase = true) ||
                                        entryName.endsWith(".htm", ignoreCase = true)
                                    val inflater = Inflater(true)
                                    val scanner = XmlSecurity.StreamingDeclarationScanner(allowCatalogPublicDoctype = allowCatalog)
                                    try {
                                        var compOffset = 0L
                                        var entryInflated = 0L
                                        while (!inflater.finished() && !scanner.rootElementReached) {
                                            if (inflater.needsInput()) {
                                                if (compOffset >= maxReadableComp) break
                                                val step = minOf(STREAM_CHUNK_BYTES.toLong(), maxReadableComp - compOffset).toInt()
                                                rawSliceBuf.clear()
                                                rawSliceBuf.limit(step)
                                                val got = source.readAt(dataOff + compOffset, rawSliceBuf)
                                                if (got <= 0) break
                                                rawSliceBuf.flip()
                                                rawSliceBuf.get(compChunk, 0, got)
                                                compOffset += got
                                                inflater.setInput(compChunk, 0, got)
                                            }
                                            val inf = try {
                                                inflater.inflate(inflateChunk, 0, inflateChunk.size)
                                            } catch (_: Throwable) {
                                                -1
                                            }
                                            if (inf < 0) break
                                            if (inf == 0 && (inflater.finished() || (!inflater.needsInput() && compOffset >= maxReadableComp))) {
                                                break
                                            }
                                            if (inf > 0) {
                                                entryInflated += inf
                                                totalUncompressedXmlBytes += inf
                                                if (totalUncompressedXmlBytes > MAX_TOTAL_XML_SCAN_UNCOMPRESSED_BYTES) return true
                                                if (entryInflated > 16L * 1024L * 1024L && entryInflated > maxReadableComp * 250L) {
                                                    return true
                                                }
                                                if (scanner.feedBytes(inflateChunk, 0, inf)) return true
                                            }
                                        }
                                        if (scanner.finishBytes()) return true
                                    } finally {
                                        inflater.end()
                                    }
                                }
                            }
                        }
                    }
                }
            }
            pos = nextPos
        }
        if (cachedEntries.isNotEmpty()) {
            threadLocalZipIndex.set(CachedZipIndex(fileSize = fileSize, entries = cachedEntries))
        }
        return false
    }

    private fun isLikelyMzBinaryExecutable(buffer: ByteBuffer, limit: Int): Boolean {
        val checkLen = minOf(limit, 64)
        for (i in 2 until checkLen) {
            val b = buffer.get(i).toInt() and 0xFF
            if (b == 0 || (b in 1..8) || (b in 14..31)) {
                return true
            }
        }
        if (limit >= 64) {
            val peOffset = Integer.reverseBytes(buffer.getInt(60))
            if (peOffset in 64..(limit - 4)) {
                val peSig = buffer.getInt(peOffset)
                if (peSig == 0x50450000) return true
            }
        }
        return false
    }

    fun isSafeToParse(buffer: ByteBuffer, format: DetectedFormat): Boolean {
        return inspect(buffer, format).isSafe
    }

    fun isSafeToParseDescriptor(fd: FileDescriptor, buffer: ByteBuffer, format: DetectedFormat): Boolean {
        return inspectDescriptor(fd, buffer, format).isSafe
    }
}
