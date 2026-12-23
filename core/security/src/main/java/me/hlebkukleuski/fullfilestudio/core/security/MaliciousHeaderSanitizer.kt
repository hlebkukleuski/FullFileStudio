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
                if (containsZipStreamXmlXxePayload(ByteArrayInputStream(rawBytes), failClosedOnError = false)) {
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
                if (containsGzipXmlXxePayload(ByteArrayInputStream(rawBytes), failClosedOnError = false)) {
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
        val sampleLen = minOf(bytes.size, 8192)
        if (sampleLen < 4) return false
        var start = 0
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        if ((b0 == 0xFF && b1 == 0xFE) || (b0 == 0xFE && b1 == 0xFF) || b0 == 0x00 || b1 == 0x00) {
            return true
        }
        // Strip UTF-8 BOM (EF BB BF) before checking leading XML markup
        if (b0 == 0xEF && b1 == 0xBB && b2 == 0xBF) {
            start = 3
        }
        // Skip arbitrary leading whitespace (including > 512 bytes)
        while (start < sampleLen) {
            val ch = bytes[start].toInt() and 0xFF
            if (ch == ' '.code || ch == '\t'.code || ch == '\r'.code || ch == '\n'.code) {
                start++
            } else {
                break
            }
        }
        if (start >= sampleLen) {
            // Buffer filled entirely with whitespace/BOM: scan full descriptor to defeat >4KB whitespace padding
            return true
        }
        val ascii = String(bytes, start, sampleLen - start, StandardCharsets.ISO_8859_1).lowercase(Locale.ROOT)
        return ascii.startsWith("<?xml") ||
            ascii.startsWith("<!doctype") ||
            ascii.startsWith("<!entity") ||
            ascii.startsWith("<!--") ||
            ascii.startsWith("<svg") ||
            ascii.startsWith("<collada") ||
            ascii.startsWith("<materialx") ||
            ascii.startsWith("<fictionbook") ||
            ascii.startsWith("<fb2") ||
            ascii.startsWith("<html")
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

    private fun containsGzipXmlXxePayload(input: InputStream, failClosedOnError: Boolean = true): Boolean {
        return try {
            val counting = object : java.io.FilterInputStream(input) {
                @Volatile var compressedBytesRead = 0L
                override fun read(): Int {
                    val b = super.read()
                    if (b >= 0) compressedBytesRead++
                    return b
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val r = super.read(b, off, len)
                    if (r > 0) compressedBytesRead += r
                    return r
                }
            }
            GZIPInputStream(counting, STREAM_CHUNK_BYTES).use { gis ->
                val scanner = XmlSecurity.StreamingDeclarationScanner()
                val scratch = ByteArray(STREAM_CHUNK_BYTES)
                var total = 0L
                while (!scanner.rootElementReached) {
                    val r = try {
                        gis.read(scratch)
                    } catch (_: Throwable) {
                        return if (failClosedOnError) true else scanner.finishBytes()
                    }
                    if (r <= 0) break
                    total += r
                    if (total > MAX_TOTAL_XML_SCAN_UNCOMPRESSED_BYTES) return true
                    val compRead = counting.compressedBytesRead.coerceAtLeast(1L)
                    if (total > 16L * 1024L * 1024L && total > compRead * 250L) return true
                    if (scanner.feedBytes(scratch, 0, r)) return true
                }
                scanner.finishBytes()
            }
        } catch (_: Throwable) {
            failClosedOnError
        }
    }

    private fun containsZipStreamXmlXxePayload(input: InputStream, failClosedOnError: Boolean = true): Boolean {
        return try {
            ZipInputStream(input).use { zis ->
                val scratch = ByteArray(STREAM_CHUNK_BYTES)
                var totalScanned = 0L
                while (true) {
                    val entry = try {
                        zis.nextEntry
                    } catch (_: Throwable) {
                        return failClosedOnError
                    } ?: break
                    if (entry.isDirectory) continue
                    val nameIsXml = isXmlEntryName(entry.name)
                    val allowCatalog = entry.name.endsWith(".svg", ignoreCase = true) ||
                        entry.name.endsWith(".xhtml", ignoreCase = true) ||
                        entry.name.endsWith(".html", ignoreCase = true) ||
                        entry.name.endsWith(".htm", ignoreCase = true)
                    val firstRead = try {
                        zis.read(scratch)
                    } catch (_: Throwable) {
                        return failClosedOnError
                    }
                    if (firstRead <= 0) continue
                    val contentLooksXml = nameIsXml || looksLikeXmlPrefixOnly(scratch, firstRead)
                    if (!contentLooksXml) continue
                    val scanner = XmlSecurity.StreamingDeclarationScanner(allowCatalogPublicDoctype = allowCatalog)
                    totalScanned += firstRead
                    if (totalScanned > MAX_TOTAL_XML_SCAN_UNCOMPRESSED_BYTES) return true
                    if (scanner.feedBytes(scratch, 0, firstRead)) return true
                    while (!scanner.rootElementReached) {
                        val r = try {
                            zis.read(scratch)
                        } catch (_: Throwable) {
                            return if (failClosedOnError) true else scanner.finishBytes()
                        }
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
            failClosedOnError
        }
    }

    private fun looksLikeXmlPrefixOnly(buf: ByteArray, len: Int): Boolean {
        if (len < 5) return false
        var s = 0
        val b0 = buf[0].toInt() and 0xFF
        val b1 = buf[1].toInt() and 0xFF
        val b2 = buf[2].toInt() and 0xFF
        if ((b0 == 0xFF && b1 == 0xFE) || (b0 == 0xFE && b1 == 0xFF)) return true
        if (b0 == 0xEF && b1 == 0xBB && b2 == 0xBF) s = 3
        while (s < len) {
            val ch = buf[s].toInt() and 0xFF
            if (ch == ' '.code || ch == '\t'.code || ch == '\r'.code || ch == '\n'.code) s++ else break
        }
        // If the entire peek window (or all but <5 trailing bytes) is ASCII whitespace/BOM,
        // treat as a potential whitespace-padded XML payload and stream-scan it fully.
        if (s == len || (len >= 8 && s + 4 >= len)) return true
        if (s + 4 >= len) return false
        val head = String(buf, s, minOf(len - s, 64), StandardCharsets.ISO_8859_1).lowercase(Locale.ROOT)
        return head.startsWith("<?xml") ||
            head.startsWith("<!doctype") ||
            head.startsWith("<!entity") ||
            head.startsWith("<!--") ||
            head.startsWith("<svg") ||
            head.startsWith("<collada")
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
        val isZipContainerFormat = format in setOf(
            DetectedFormat.ZIP,
            DetectedFormat.EPUB,
            DetectedFormat.DOCX,
            DetectedFormat.XLSX,
            DetectedFormat.PPTX,
            DetectedFormat.ODS,
            DetectedFormat.ODT,
            DetectedFormat.ODP,
            DetectedFormat.APK,
            DetectedFormat.USDZ
        )
        if (isZipHeader || isZipContainerFormat) {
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
            val n = minOf(headerBuffer.limit(), 8192)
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
            return containsGzipXmlXxePayload(stream, failClosedOnError = true)
        }
    }

    private fun scanZipViaStreamFallback(
        source: ZeroCacheReadableSource,
        fileSize: Long,
        startOffset: Long = 0L
    ): Boolean {
        val safeStart = startOffset.coerceIn(0L, fileSize)
        val endExclusive = minOf(fileSize, safeStart + MAX_TOTAL_XML_SCAN_UNCOMPRESSED_BYTES)
        return PreadInputStream(source, safeStart, endExclusive).use { stream ->
            containsZipStreamXmlXxePayload(stream, failClosedOnError = true)
        }
    }

    private fun containsZipCentralDirectoryXxePayload(fd: FileDescriptor): Boolean {
        val source = ZeroCacheReadableSource(fd)
        val fileSize = source.size
        if (fileSize < 22L) return false

        val tailLen = minOf(fileSize, 65_557L).toInt()
        val tailBuf = ByteBuffer.allocateDirect(tailLen)
        val gotTail = source.readAt(fileSize - tailLen, tailBuf)
        if (gotTail < 22) return scanZipViaStreamFallback(source, fileSize)
        tailBuf.flip()
        val tail = ByteArray(gotTail)
        tailBuf.get(tail)

        val tbb = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
        var eocdPos = -1
        for (i in (tail.size - 22) downTo 0) {
            if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4B.toByte() &&
                tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
            ) {
                val commentLen = tbb.getShort(i + 20).toInt() and 0xFFFF
                if (i + 22 + commentLen == tail.size) {
                    eocdPos = i
                    break
                }
            }
        }
        if (eocdPos < 0) {
            return scanZipViaStreamFallback(source, fileSize)
        }
        val eocdTotalEntries = tbb.getShort(eocdPos + 10).toInt() and 0xFFFF
        val cdSize = tbb.getInt(eocdPos + 12).toLong() and 0xFFFFFFFFL
        val cdOffset = tbb.getInt(eocdPos + 16).toLong() and 0xFFFFFFFFL
        if (cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL ||
            cdSize < 46L || cdSize > 32L * 1024L * 1024L || cdOffset < 0L || cdOffset + cdSize > fileSize
        ) {
            return scanZipViaStreamFallback(source, fileSize)
        }

        val eocdFileOffset = (fileSize - tailLen) + eocdPos
        val preambleBaseOffset = (eocdFileOffset - (cdOffset + cdSize))
            .takeIf { it > 0L && cdOffset + it + cdSize <= fileSize } ?: 0L

        var effectiveBaseOffset = 0L
        val cdDirect = ByteBuffer.allocateDirect(cdSize.toInt())
        var gotCd = source.readAt(cdOffset, cdDirect)
        if (gotCd < 46) return scanZipViaStreamFallback(source, fileSize)
        cdDirect.flip()
        var cdBytes = ByteArray(gotCd)
        cdDirect.get(cdBytes)
        var cbb = ByteBuffer.wrap(cdBytes).order(ByteOrder.LITTLE_ENDIAN)
        if (cbb.getInt(0) != 0x02014B50 && preambleBaseOffset > 0L) {
            cdDirect.clear()
            gotCd = source.readAt(cdOffset + preambleBaseOffset, cdDirect)
            if (gotCd >= 46) {
                cdDirect.flip()
                cdBytes = ByteArray(gotCd)
                cdDirect.get(cdBytes)
                cbb = ByteBuffer.wrap(cdBytes).order(ByteOrder.LITTLE_ENDIAN)
                if (cbb.getInt(0) == 0x02014B50) {
                    effectiveBaseOffset = preambleBaseOffset
                }
            }
        }
        if (cbb.getInt(0) != 0x02014B50) {
            return scanZipViaStreamFallback(source, fileSize)
        }

        val lfhBuf = ByteBuffer.allocateDirect(30)
        val lfhNameBuf = ByteBuffer.allocateDirect(1024)
        val rawSliceBuf = ByteBuffer.allocateDirect(STREAM_CHUNK_BYTES)
        val compChunk = ByteArray(STREAM_CHUNK_BYTES)
        val inflateChunk = ByteArray(STREAM_CHUNK_BYTES)
        val cachedEntries = ArrayList<CachedZipEntry>()
        val coveredSpans = ArrayList<Pair<Long, Long>>()
        var pos = 0
        var cdEntriesVisited = 0
        var totalUncompressedXmlBytes = 0L
        var needsStreamCrossCheck = false

        while (pos + 46 <= cdBytes.size && cdEntriesVisited < MAX_CENTRAL_DIRECTORY_ENTRIES) {
            if (cbb.getInt(pos) != 0x02014B50) {
                needsStreamCrossCheck = true
                break
            }
            cdEntriesVisited++
            val gpFlags = cbb.getShort(pos + 8).toInt() and 0xFFFF
            val method = cbb.getShort(pos + 10).toInt() and 0xFFFF
            val compSize = cbb.getInt(pos + 20).toLong() and 0xFFFFFFFFL
            val uncompSize = cbb.getInt(pos + 24).toLong() and 0xFFFFFFFFL
            val nameLen = cbb.getShort(pos + 28).toInt() and 0xFFFF
            val extraLen = cbb.getShort(pos + 30).toInt() and 0xFFFF
            val commentLen = cbb.getShort(pos + 32).toInt() and 0xFFFF
            val rawLocalHeaderOff = cbb.getInt(pos + 42).toLong() and 0xFFFFFFFFL
            val localHeaderOff = rawLocalHeaderOff + effectiveBaseOffset
            val nextPos = pos + 46 + nameLen + extraLen + commentLen
            if (pos + 46 + nameLen > cdBytes.size) {
                needsStreamCrossCheck = true
                break
            }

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
            if (localHeaderOff + 30L <= fileSize) {
                lfhBuf.clear()
                if (source.readAt(localHeaderOff, lfhBuf) == 30) {
                    lfhBuf.flip()
                    lfhBuf.order(ByteOrder.LITTLE_ENDIAN)
                    if (lfhBuf.getInt(0) == 0x04034B50) {
                        val lfhFlags = lfhBuf.getShort(6).toInt() and 0xFFFF
                        val lfhMethod = lfhBuf.getShort(8).toInt() and 0xFFFF
                        val lfhNameLen = lfhBuf.getShort(26).toInt() and 0xFFFF
                        val lfhExtraLen = lfhBuf.getShort(28).toInt() and 0xFFFF
                        val dataOff = localHeaderOff + 30L + lfhNameLen + lfhExtraLen
                        val lfhName = if (lfhNameLen in 1..1024 && localHeaderOff + 30L + lfhNameLen <= fileSize) {
                            lfhNameBuf.clear()
                            lfhNameBuf.limit(lfhNameLen)
                            val gotName = source.readAt(localHeaderOff + 30L, lfhNameBuf)
                            if (gotName == lfhNameLen) {
                                lfhNameBuf.flip()
                                val nb = ByteArray(lfhNameLen)
                                lfhNameBuf.get(nb)
                                String(nb, StandardCharsets.UTF_8)
                            } else entryName
                        } else entryName

                        if (lfhName != entryName || lfhMethod != method || ((gpFlags or lfhFlags) and 0x08 != 0 && compSize == 0L)) {
                            needsStreamCrossCheck = true
                        }

                        val hasDataDesc = ((gpFlags or lfhFlags) and 0x08) != 0
                        val spanEnd = dataOff + compSize + (if (hasDataDesc) 12L else 0L)
                        coveredSpans.add(localHeaderOff to spanEnd)

                        val isXmlByName = !entryName.endsWith("/") &&
                            (isXmlEntryName(entryName) || isXmlEntryName(lfhName))
                        val effectiveComp = if (compSize > 0L) compSize else (lfhBuf.getInt(18).toLong() and 0xFFFFFFFFL)
                        val isEntryEncrypted = ((gpFlags or lfhFlags) and 0x01) != 0
                        if (isXmlByName && effectiveComp == 0L && (uncompSize > 0L || hasDataDesc)) {
                            needsStreamCrossCheck = true
                        }
                        val isXmlCandidate = if (isXmlByName) {
                            true
                        } else if (!entryName.endsWith("/") && !isEntryEncrypted && effectiveComp > 0L && dataOff < fileSize && (method == 0 || method == 8)) {
                            // Peek first 512 uncompressed bytes of non-XML-named entries to catch disguised XML payloads (e.g. payload.bin)
                            peekZipEntryLooksLikeXml(source, fileSize, dataOff, effectiveComp, method, rawSliceBuf, compChunk, inflateChunk)
                        } else {
                            false
                        }
                        if (isXmlCandidate && effectiveComp > 0L && dataOff < fileSize) {
                            val maxReadableComp = minOf(effectiveComp, (fileSize - dataOff).coerceAtLeast(0L))
                            if (maxReadableComp > 0L) {
                                val allowCatalog = entryName.endsWith(".svg", ignoreCase = true) ||
                                    entryName.endsWith(".xhtml", ignoreCase = true) ||
                                    entryName.endsWith(".html", ignoreCase = true) ||
                                    entryName.endsWith(".htm", ignoreCase = true) ||
                                    lfhName.endsWith(".svg", ignoreCase = true) ||
                                    lfhName.endsWith(".xhtml", ignoreCase = true) ||
                                    lfhName.endsWith(".html", ignoreCase = true) ||
                                    lfhName.endsWith(".htm", ignoreCase = true)
                                when (method) {
                                    0 -> {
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
                                                    return true
                                                }
                                                if (inf < 0) return true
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
                    } else {
                        needsStreamCrossCheck = true
                    }
                } else {
                    needsStreamCrossCheck = true
                }
            }
            pos = nextPos
        }

        // Detect CD-vs-LFH omission polyglots (entries hidden before first CD offset, past MAX_CENTRAL_DIRECTORY_ENTRIES, or in gaps)
        if (pos + 46 <= cdBytes.size || cdEntriesVisited == 0 ||
            eocdTotalEntries == 0 || eocdTotalEntries == 0xFFFF ||
            cdEntriesVisited != eocdTotalEntries
        ) {
            needsStreamCrossCheck = true
        }
        val effectiveCdOffset = cdOffset + effectiveBaseOffset
        if (!needsStreamCrossCheck && coveredSpans.isNotEmpty()) {
            coveredSpans.sortBy { it.first }
            if (coveredSpans.first().first > effectiveBaseOffset) {
                needsStreamCrossCheck = true
            } else {
                val gapBuf = ByteBuffer.allocateDirect(STREAM_CHUNK_BYTES)
                val gapScratch = ByteArray(STREAM_CHUNK_BYTES)
                gapLoop@ for (idx in 0 until coveredSpans.size) {
                    val gapStart = coveredSpans[idx].second
                    val gapEnd = minOf(
                        if (idx + 1 < coveredSpans.size) coveredSpans[idx + 1].first else effectiveCdOffset,
                        effectiveCdOffset
                    )
                    if (gapStart + 4L <= gapEnd) {
                        var cursor = gapStart
                        var scanned = 0L
                        while (cursor + 4L <= gapEnd && scanned < 1024L * 1024L) {
                            val toRead = minOf(STREAM_CHUNK_BYTES.toLong(), gapEnd - cursor).toInt()
                            gapBuf.clear()
                            gapBuf.limit(toRead)
                            val got = source.readAt(cursor, gapBuf)
                            if (got < 4) break
                            gapBuf.flip()
                            gapBuf.get(gapScratch, 0, got)
                            for (o in 0..got - 4) {
                                if (gapScratch[o] == 0x50.toByte() &&
                                    gapScratch[o + 1] == 0x4B.toByte() &&
                                    gapScratch[o + 2] == 0x03.toByte() &&
                                    gapScratch[o + 3] == 0x04.toByte()
                                ) {
                                    needsStreamCrossCheck = true
                                    break@gapLoop
                                }
                            }
                            cursor += (got - 3).coerceAtLeast(1)
                            scanned += got
                        }
                        if (gapEnd - gapStart >= 1024L * 1024L) {
                            needsStreamCrossCheck = true
                            break@gapLoop
                        }
                    }
                }
            }
        }
        if (needsStreamCrossCheck) {
            if (scanZipViaStreamFallback(source, fileSize, effectiveBaseOffset)) return true
        }
        if (cachedEntries.isNotEmpty()) {
            threadLocalZipIndex.set(CachedZipIndex(fileSize = fileSize, entries = cachedEntries))
        }
        return false
    }

    private fun peekZipEntryLooksLikeXml(
        source: ZeroCacheReadableSource,
        fileSize: Long,
        dataOff: Long,
        effectiveComp: Long,
        method: Int,
        rawSliceBuf: ByteBuffer,
        compChunk: ByteArray,
        inflateChunk: ByteArray
    ): Boolean {
        val maxReadable = minOf(effectiveComp, (fileSize - dataOff).coerceAtLeast(0L))
        if (maxReadable <= 0L) return false
        return when (method) {
            0 -> {
                val step = minOf(512L, maxReadable).toInt()
                rawSliceBuf.clear()
                rawSliceBuf.limit(step)
                val got = source.readAt(dataOff, rawSliceBuf)
                if (got <= 0) return false
                rawSliceBuf.flip()
                rawSliceBuf.get(compChunk, 0, got)
                looksLikeXmlPrefixOnly(compChunk, got)
            }
            8 -> {
                val inflater = Inflater(true)
                try {
                    val step = minOf(4096L, compChunk.size.toLong(), maxReadable).toInt()
                    rawSliceBuf.clear()
                    rawSliceBuf.limit(step)
                    val got = source.readAt(dataOff, rawSliceBuf)
                    if (got <= 0) return false
                    rawSliceBuf.flip()
                    rawSliceBuf.get(compChunk, 0, got)
                    inflater.setInput(compChunk, 0, got)
                    val inf = try {
                        inflater.inflate(inflateChunk, 0, minOf(512, inflateChunk.size))
                    } catch (_: Throwable) {
                        return true // Corrupt deflate stream on disguised entry -> treat as XML candidate to fail closed
                    }
                    inf > 0 && looksLikeXmlPrefixOnly(inflateChunk, inf)
                } finally {
                    inflater.end()
                }
            }
            else -> false
        }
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

    fun isExecutableBinaryHeader(buffer: ByteBuffer): Boolean {
        val limit = buffer.limit()
        if (limit < 4) return false
        val savedPos = buffer.position()
        val savedOrder = buffer.order()
        return try {
            buffer.order(ByteOrder.BIG_ENDIAN)
            val m32 = buffer.getInt(0)
            val isElfOrMachO = m32 == 0x7F454C46 ||
                m32 == -0x01120532 ||
                m32 == -0x01120531 ||
                m32 == -0x31051202 ||
                m32 == -0x30051202
            val isPeMz = ((m32 ushr 16) == 0x4D5A) && isLikelyMzBinaryExecutable(buffer, limit)
            isElfOrMachO || isPeMz
        } finally {
            buffer.position(savedPos)
            buffer.order(savedOrder)
        }
    }

    fun isSafeToParse(buffer: ByteBuffer, format: DetectedFormat): Boolean {
        return inspect(buffer, format).isSafe
    }

    fun isSafeToParseDescriptor(fd: FileDescriptor, buffer: ByteBuffer, format: DetectedFormat): Boolean {
        return inspectDescriptor(fd, buffer, format).isSafe
    }
}
