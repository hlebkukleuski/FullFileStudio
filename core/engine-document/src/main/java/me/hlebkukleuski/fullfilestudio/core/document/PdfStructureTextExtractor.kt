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

package me.hlebkukleuski.fullfilestudio.core.document

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.Inflater
import kotlin.math.abs
import me.hlebkukleuski.fullfilestudio.core.security.ZeroCacheReadableSource

/**
 * ISO 32000-1 / PDF 1.7 & 2.0 structural page-tree and per-font text extractor for Android 11-14
 * (API 30-34) and JVM/Robolectric environments where `PdfRenderer.Page.getTextContents()` (API 35+)
 * is unavailable.
 *
 * Key guarantees:
 * 1. Parses `startxref` -> classic ASCII `xref` tables + `trailer` (`/Prev` incremental chains)
 *    AND PDF 1.5+ compressed `/Type /XRef` streams (`/W`, `/Index`, PNG predictor unfiltering) +
 *    `/Type /ObjStm` compressed object streams (with object-header scan fallback for damaged files).
 * 2. Traverses `/Root` (`/Catalog`) -> `/Pages` `/Kids` tree recursively in exact page order,
 *    inheriting `/Resources` dictionaries from parent `/Pages` nodes.
 * 3. Builds an **isolated [PdfFontCodec] per `/Font` entry** (`/F1`, `/F2`, ...) so subset fonts
 *    whose glyph IDs collide at `0x0001..0x00FF` never overwrite one another's `ToUnicode` CMaps.
 * 4. Interprets page `/Contents` (single stream or array of streams + `/Subtype /Form` XObjects)
 *    with a stateful operator scanner tracking `q`/`Q`, `Tf` (active font), `Td`/`TD`/`Tm`/`T*`,
 *    and `Tj`/`TJ`/`'`/`"`.
 */
internal class PdfStructureTextExtractor(private val source: ZeroCacheReadableSource) {

    private sealed interface XrefLoc {
        data class Direct(val offset: Long) : XrefLoc
        data class Compressed(val objStmNum: Int, val indexInStm: Int) : XrefLoc
    }

    private data class PageEntry(
        val objNum: Int,
        val pageDict: String,
        val inheritedResourcesDict: String?,
        val inheritedMediaBox: String? = null
    )

    internal class PdfFontCodec(
        val cmap: Map<Int, String>,
        val isTwoByteCid: Boolean,
        val baseCharset: Charset,
        val differences: Map<Int, String>,
        val isDirectUcs2Cid: Boolean = false
    ) {
        fun decodeLiteralBytes(rawBytes: ByteArray): String {
            if (rawBytes.isEmpty()) return ""
            if (isTwoByteCid && rawBytes.size >= 2 && rawBytes.size % 2 == 0) {
                val sb = StringBuilder(rawBytes.size / 2)
                var i = 0
                while (i + 1 < rawBytes.size) {
                    val code = ((rawBytes[i].toInt() and 0xFF) shl 8) or (rawBytes[i + 1].toInt() and 0xFF)
                    val mapped = cmap[code]
                    if (mapped != null) {
                        sb.append(mapped)
                    } else if (isDirectUcs2Cid && code in 0x20..0xD7FF) {
                        sb.append(code.toChar())
                    }
                    i += 2
                }
                return sb.toString()
            }
            val sb = StringBuilder(rawBytes.size)
            for (b in rawBytes) {
                val code = b.toInt() and 0xFF
                val mapped = cmap[code] ?: differences[code]
                if (mapped != null) {
                    sb.append(mapped)
                } else {
                    sb.append(String(byteArrayOf(b), baseCharset))
                }
            }
            return sb.toString()
        }

        fun decodeHexString(hex: String): String {
            val clean = hex.filter { !it.isWhitespace() }
            if (clean.isEmpty()) return ""
            val padded = if (clean.length % 2 == 1) "${clean}0" else clean
            if (cmap.isNotEmpty() || isTwoByteCid) {
                if ((isTwoByteCid || padded.length % 4 == 0) && padded.length >= 4) {
                    val sb4 = StringBuilder(padded.length / 4)
                    var hits4 = 0
                    var i = 0
                    while (i + 4 <= padded.length) {
                        val code = padded.substring(i, i + 4).toIntOrNull(16) ?: 0
                        val mapped = cmap[code]
                        if (mapped != null) {
                            sb4.append(mapped)
                            hits4++
                        } else if (isDirectUcs2Cid && code in 0x20..0xD7FF) {
                            sb4.append(code.toChar())
                        }
                        i += 4
                    }
                    if (isTwoByteCid || hits4 > 0) return sb4.toString()
                }
                val sb2 = StringBuilder(padded.length / 2)
                var i = 0
                while (i + 2 <= padded.length) {
                    val code = padded.substring(i, i + 2).toIntOrNull(16) ?: 0
                    val mapped = cmap[code] ?: differences[code]
                    if (mapped != null) {
                        sb2.append(mapped)
                    } else {
                        sb2.append(String(byteArrayOf(code.toByte()), baseCharset))
                    }
                    i += 2
                }
                return sb2.toString()
            }
            val bytes = ByteArray(padded.length / 2)
            for (i in bytes.indices) {
                bytes[i] = padded.substring(i * 2, i * 2 + 2).toIntOrNull(16)?.toByte() ?: 0x20
            }
            if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
                return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
            }
            return decodeLiteralBytes(bytes)
        }
    }

    private val xrefMap = HashMap<Int, XrefLoc>()
    private val objStmCache = HashMap<Int, Map<Int, String>>()
    private val fontCodecCache = HashMap<Int, PdfFontCodec>()
    private var orderedPages: List<PageEntry>? = null
    private var rootObjNum: Int = -1
    private var initialized = false

    @Synchronized
    fun pageCountOrZero(): Int {
        ensureInitialized()
        return orderedPages?.size ?: 0
    }

    @Synchronized
    fun extractPageText(pageIndex: Int): String = extractPageTextInternal(pageIndex, emitBoxes = false)

    @Synchronized
    fun extractPageTextWithBoxes(pageIndex: Int): String = extractPageTextInternal(pageIndex, emitBoxes = true)

    private fun extractPageTextInternal(pageIndex: Int, emitBoxes: Boolean): String {
        ensureInitialized()
        val pages = orderedPages ?: return ""
        if (pageIndex !in pages.indices) return ""
        val page = pages[pageIndex]
        val resourcesDict = resolvePageResourcesDict(page)
        val pageFonts = parseFontMapFromResources(resourcesDict)
        val formXObjects = parseFormXObjectsFromResources(resourcesDict)
        val mediaBox = resolvePageMediaBox(page)

        val contentStreams = resolvePageContentStreams(page.pageDict)
        if (contentStreams.isEmpty()) return ""

        val combinedContent = if (contentStreams.size == 1) {
            contentStreams[0]
        } else {
            val out = ByteArrayOutputStream()
            for (part in contentStreams) {
                out.write(part)
                out.write('\n'.code)
            }
            out.toByteArray()
        }

        val sb = StringBuilder()
        interpretContentStream(combinedContent, pageFonts, formXObjects, mediaBox, emitBoxes, sb, 0)
        return sb.toString()
            .lines()
            .joinToString("\n") { it.replace(Regex("[ \\t]{2,}"), " ").trimEnd() }
            .trim()
    }

    private fun resolvePageMediaBox(page: PageEntry): FloatArray {
        val rawBox = extractBracketArrayAfterKey(page.pageDict, "/CropBox")
            ?: extractBracketArrayAfterKey(page.pageDict, "/MediaBox")
            ?: page.inheritedMediaBox
        if (rawBox != null) {
            val nums = rawBox.trim().removePrefix("[").removeSuffix("]")
                .trim().split(Regex("\\s+")).mapNotNull { it.toFloatOrNull() }
            if (nums.size >= 4 && nums[2] > nums[0] && nums[3] > nums[1]) {
                return floatArrayOf(nums[0], nums[1], nums[2], nums[3])
            }
        }
        return floatArrayOf(0f, 0f, 612f, 792f)
    }

    private fun ensureInitialized() {
        if (initialized) return
        initialized = true
        val fileSize = source.size
        if (fileSize < 32L) return

        val startXrefOffset = findStartXrefOffset(fileSize)
        if (startXrefOffset > 0L && startXrefOffset < fileSize) {
            parseXrefChain(startXrefOffset, fileSize)
        }
        if (xrefMap.isEmpty() || rootObjNum <= 0) {
            fallbackScanObjectHeaders(fileSize)
        }

        val pagesList = ArrayList<PageEntry>()
        if (rootObjNum > 0) {
            val catalogBody = readObjectText(rootObjNum) ?: ""
            val pagesRootRef = REF_PAGES_REGEX.find(catalogBody)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            if (pagesRootRef > 0) {
                collectPagesTree(pagesRootRef, null, HashSet(), pagesList, 0)
            }
        }
        if (pagesList.isEmpty()) {
            /* Fallback: collect explicit /Type /Page objects sorted by object number */
            for (objNum in xrefMap.keys.sorted()) {
                if (pagesList.size >= 4096) break
                val body = readObjectText(objNum) ?: continue
                if (TYPE_PAGE_ONLY_REGEX.containsMatchIn(body)) {
                    pagesList.add(PageEntry(objNum, body, null))
                }
            }
        }
        orderedPages = pagesList
    }

    private fun findStartXrefOffset(fileSize: Long): Long {
        val tailLen = minOf(fileSize, 8192L).toInt()
        val tailBytes = readAt(fileSize - tailLen, tailLen) ?: return -1L
        val tailStr = String(tailBytes, StandardCharsets.ISO_8859_1)
        val matches = STARTXREF_REGEX.findAll(tailStr).toList()
        return matches.lastOrNull()?.groupValues?.get(1)?.toLongOrNull() ?: -1L
    }

    private fun parseXrefChain(initialOffset: Long, fileSize: Long) {
        val visited = HashSet<Long>()
        var offset = initialOffset
        while (offset in 0L until fileSize && visited.size < 32 && visited.add(offset)) {
            val headBytes = readAt(offset, minOf(65536L, fileSize - offset).toInt()) ?: break
            val headStr = String(headBytes, StandardCharsets.ISO_8859_1)
            val trimmed = headStr.trimStart()
            if (trimmed.startsWith("xref")) {
                val prev = parseAsciiXrefAndTrailer(offset, fileSize)
                offset = prev
            } else {
                val prev = parseCompressedXrefStreamAt(offset, fileSize)
                offset = prev
            }
        }
    }

    private fun parseAsciiXrefAndTrailer(xrefOffset: Long, fileSize: Long): Long {
        val readLen = minOf(524288L, fileSize - xrefOffset).toInt()
        val raw = readAt(xrefOffset, readLen) ?: return -1L
        val text = String(raw, StandardCharsets.ISO_8859_1)
        val trailerIdx = text.indexOf("trailer")
        val xrefSection = if (trailerIdx >= 0) text.substring(0, trailerIdx) else text

        val lines = xrefSection.split(Regex("\\r\\n|\\r|\\n"))
        var lineIdx = 0
        while (lineIdx < lines.size && !lines[lineIdx].trim().startsWith("xref")) lineIdx++
        lineIdx++
        while (lineIdx < lines.size) {
            val header = lines[lineIdx].trim()
            if (header.isEmpty()) {
                lineIdx++
                continue
            }
            val subMatch = XREF_SUBSECTION_REGEX.matchEntire(header) ?: break
            val firstObj = subMatch.groupValues[1].toIntOrNull() ?: break
            val count = subMatch.groupValues[2].toIntOrNull() ?: break
            lineIdx++
            for (k in 0 until count) {
                if (lineIdx >= lines.size) break
                val entryLine = lines[lineIdx++].trim()
                val em = XREF_ENTRY_REGEX.matchEntire(entryLine) ?: continue
                val objOff = em.groupValues[1].toLongOrNull() ?: continue
                val flag = em.groupValues[3]
                val objNum = firstObj + k
                if (flag == "n" && objOff > 0L && !xrefMap.containsKey(objNum)) {
                    xrefMap[objNum] = XrefLoc.Direct(objOff)
                }
            }
        }

        if (trailerIdx >= 0) {
            val trailerText = text.substring(trailerIdx)
            if (rootObjNum <= 0) {
                rootObjNum = REF_ROOT_REGEX.find(trailerText)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            }
            val xStmOff = XREF_STM_REGEX.find(trailerText)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
            if (xStmOff in 1L until fileSize) {
                parseCompressedXrefStreamAt(xStmOff, fileSize)
            }
            return PREV_OFFSET_REGEX.find(trailerText)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
        }
        return -1L
    }

    private fun parseCompressedXrefStreamAt(offset: Long, fileSize: Long): Long {
        val rawObj = readRawObjectBytesAt(offset, fileSize) ?: return -1L
        val dictAndStream = splitObjectDictAndStream(rawObj) ?: return -1L
        val (dictText, rawStreamBytes) = dictAndStream
        if (rootObjNum <= 0) {
            rootObjNum = REF_ROOT_REGEX.find(dictText)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        }
        val prev = PREV_OFFSET_REGEX.find(dictText)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
        val wMatch = W_ARRAY_REGEX.find(dictText) ?: return prev
        val w1 = wMatch.groupValues[1].toIntOrNull() ?: return prev
        val w2 = wMatch.groupValues[2].toIntOrNull() ?: return prev
        val w3 = wMatch.groupValues[3].toIntOrNull() ?: return prev
        val entryWidth = w1 + w2 + w3
        if (entryWidth <= 0 || entryWidth > 24) return prev

        val sizeVal = SIZE_KEY_REGEX.find(dictText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val indexNums = INDEX_ARRAY_REGEX.find(dictText)?.groupValues?.get(1)
            ?.trim()?.split(Regex("\\s+"))?.mapNotNull { it.toIntOrNull() }
        val subsections = ArrayList<Pair<Int, Int>>()
        if (indexNums != null && indexNums.size >= 2 && indexNums.size % 2 == 0) {
            var i = 0
            while (i + 1 < indexNums.size) {
                subsections.add(indexNums[i] to indexNums[i + 1])
                i += 2
            }
        } else if (sizeVal > 0) {
            subsections.add(0 to sizeVal)
        }

        val decompressed = decodePdfStreamPayload(dictText, rawStreamBytes) ?: return prev
        var pos = 0
        for ((startObj, count) in subsections) {
            for (k in 0 until count) {
                if (pos + entryWidth > decompressed.size) break
                val type = if (w1 == 0) 1 else readBigEndianInt(decompressed, pos, w1).toInt()
                val f2 = readBigEndianInt(decompressed, pos + w1, w2)
                val f3 = if (w3 > 0) readBigEndianInt(decompressed, pos + w1 + w2, w3).toInt() else 0
                pos += entryWidth
                val objNum = startObj + k
                if (!xrefMap.containsKey(objNum)) {
                    when (type) {
                        1 -> if (f2 > 0L) xrefMap[objNum] = XrefLoc.Direct(f2)
                        2 -> if (f2 > 0L && f3 >= 0) xrefMap[objNum] = XrefLoc.Compressed(f2.toInt(), f3)
                    }
                }
            }
        }
        return prev
    }

    private fun fallbackScanObjectHeaders(fileSize: Long) {
        val scanLimit = minOf(fileSize, 32L * 1024L * 1024L)
        val window = 262144
        val overlap = 64
        var off = 0L
        while (off < scanLimit && xrefMap.size < 50_000) {
            val len = minOf(window.toLong(), scanLimit - off).toInt()
            if (len < 16) break
            val chunk = readAt(off, len) ?: break
            val str = String(chunk, StandardCharsets.ISO_8859_1)
            for (m in OBJ_HEADER_SCAN_REGEX.findAll(str)) {
                val objNum = m.groupValues[1].toIntOrNull() ?: continue
                val absPos = off + m.range.first + (if (str[m.range.first] == '\n' || str[m.range.first] == '\r') 1 else 0)
                xrefMap.putIfAbsent(objNum, XrefLoc.Direct(absPos))
            }
            if (rootObjNum <= 0) {
                rootObjNum = REF_ROOT_REGEX.find(str)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            }
            if (off + len >= scanLimit) break
            off += (len - overlap).coerceAtLeast(1)
        }
        if (rootObjNum <= 0) {
            for ((num, _) in xrefMap) {
                val txt = readObjectText(num) ?: continue
                if (TYPE_CATALOG_REGEX.containsMatchIn(txt)) {
                    rootObjNum = num
                    break
                }
            }
        }
    }

    private fun collectPagesTree(
        nodeObjNum: Int,
        inheritedResources: String?,
        visited: MutableSet<Int>,
        outPages: MutableList<PageEntry>,
        depth: Int,
        inheritedMediaBox: String? = null
    ) {
        if (depth > 32 || outPages.size >= 10_000 || !visited.add(nodeObjNum)) return
        val dict = readObjectText(nodeObjNum) ?: return
        val localResources = extractSubDictOrRef(dict, "/Resources") ?: inheritedResources
        val localMediaBox = extractBracketArrayAfterKey(dict, "/CropBox")
            ?: extractBracketArrayAfterKey(dict, "/MediaBox")
            ?: inheritedMediaBox

        if (TYPE_PAGES_NODE_REGEX.containsMatchIn(dict)) {
            val kidsBlock = extractBracketArrayAfterKey(dict, "/Kids") ?: return
            for (m in INDIRECT_REF_REGEX.findAll(kidsBlock)) {
                val kidNum = m.groupValues[1].toIntOrNull() ?: continue
                collectPagesTree(kidNum, localResources, visited, outPages, depth + 1, localMediaBox)
            }
        } else if (TYPE_PAGE_ONLY_REGEX.containsMatchIn(dict)) {
            outPages.add(PageEntry(nodeObjNum, dict, localResources, localMediaBox))
        }
    }

    private fun resolvePageResourcesDict(page: PageEntry): String {
        val rawRes = extractSubDictOrRef(page.pageDict, "/Resources") ?: page.inheritedResourcesDict ?: return ""
        val trimmed = rawRes.trim()
        val refMatch = INDIRECT_REF_EXACT_REGEX.matchEntire(trimmed)
        if (refMatch != null) {
            return readObjectText(refMatch.groupValues[1].toInt()) ?: ""
        }
        return trimmed
    }

    private fun parseFontMapFromResources(resourcesDict: String): Map<String, PdfFontCodec> {
        if (resourcesDict.isEmpty()) return emptyMap()
        var fontSub = extractSubDictOrRef(resourcesDict, "/Font") ?: return emptyMap()
        val refMatch = INDIRECT_REF_EXACT_REGEX.matchEntire(fontSub.trim())
        if (refMatch != null) {
            fontSub = readObjectText(refMatch.groupValues[1].toInt()) ?: return emptyMap()
        }
        val result = HashMap<String, PdfFontCodec>()
        for (m in RESOURCE_ENTRY_REF_REGEX.findAll(fontSub)) {
            val fontName = m.groupValues[1]
            val fontObjNum = m.groupValues[2].toIntOrNull() ?: continue
            val codec = fontCodecCache.getOrPut(fontObjNum) { buildFontCodec(fontObjNum) }
            result[fontName] = codec
        }
        return result
    }

    private fun parseFormXObjectsFromResources(resourcesDict: String): Map<String, ByteArray> {
        if (resourcesDict.isEmpty()) return emptyMap()
        var xobjSub = extractSubDictOrRef(resourcesDict, "/XObject") ?: return emptyMap()
        val refMatch = INDIRECT_REF_EXACT_REGEX.matchEntire(xobjSub.trim())
        if (refMatch != null) {
            xobjSub = readObjectText(refMatch.groupValues[1].toInt()) ?: return emptyMap()
        }
        val forms = HashMap<String, ByteArray>()
        for (m in RESOURCE_ENTRY_REF_REGEX.findAll(xobjSub)) {
            if (forms.size >= 32) break
            val name = m.groupValues[1]
            val objNum = m.groupValues[2].toIntOrNull() ?: continue
            val dictAndStream = readObjectDictAndDecodedStream(objNum) ?: continue
            if (SUBTYPE_FORM_REGEX.containsMatchIn(dictAndStream.first)) {
                forms[name] = dictAndStream.second
            }
        }
        return forms
    }

    private fun buildFontCodec(fontObjNum: Int): PdfFontCodec {
        val fontDict = readObjectText(fontObjNum) ?: return DEFAULT_FONT_CODEC
        val isType0Identity = fontDict.contains("/Subtype/Type0") ||
            fontDict.contains("/Subtype /Type0") ||
            fontDict.contains("/Identity-H") ||
            fontDict.contains("/Identity-V")

        val cmap = HashMap<Int, String>()
        val toUnicodeRef = TO_UNICODE_REF_REGEX.find(fontDict)?.groupValues?.get(1)?.toIntOrNull()
        if (toUnicodeRef != null) {
            val cmapPair = readObjectDictAndDecodedStream(toUnicodeRef)
            if (cmapPair != null) {
                parseToUnicodeCMap(String(cmapPair.second, StandardCharsets.ISO_8859_1), cmap)
            }
        }

        var baseCharset: Charset = Charset.forName("windows-1252")
        val differences = HashMap<Int, String>()
        val encSub = extractSubDictOrRef(fontDict, "/Encoding")
        if (encSub != null) {
            val resolvedEnc = INDIRECT_REF_EXACT_REGEX.matchEntire(encSub.trim())
                ?.let { readObjectText(it.groupValues[1].toInt()) } ?: encSub
            if (resolvedEnc.contains("MacRomanEncoding")) {
                baseCharset = try { Charset.forName("MacRoman") } catch (_: Throwable) { StandardCharsets.ISO_8859_1 }
            }
            val diffArr = extractBracketArrayAfterKey(resolvedEnc, "/Differences")
            if (diffArr != null) {
                parseEncodingDifferences(diffArr, differences)
            }
        } else if (fontDict.contains("/MacRomanEncoding")) {
            baseCharset = try { Charset.forName("MacRoman") } catch (_: Throwable) { StandardCharsets.ISO_8859_1 }
        }

        return PdfFontCodec(
            cmap = cmap,
            isTwoByteCid = isType0Identity,
            baseCharset = baseCharset,
            differences = differences
        )
    }

    private fun parseEncodingDifferences(diffContent: String, out: MutableMap<Int, String>) {
        var currentCode = 0
        for (m in DIFF_TOKEN_REGEX.findAll(diffContent)) {
            val tok = m.value.trim()
            if (tok.startsWith("/")) {
                val glyphName = tok.substring(1)
                resolveGlyphName(glyphName)?.let { out[currentCode] = it }
                currentCode++
            } else {
                currentCode = tok.toIntOrNull() ?: currentCode
            }
        }
    }

    private fun resolveGlyphName(name: String): String? {
        if (name.length == 1 && name[0].code in 0x21..0x7E) return name
        if (name.startsWith("uni") && name.length >= 7) {
            val hex = name.substring(3, 7).toIntOrNull(16)
            if (hex != null && Character.isValidCodePoint(hex)) return String(Character.toChars(hex))
        }
        if (name.startsWith("u") && name.length in 5..7) {
            val hex = name.substring(1).toIntOrNull(16)
            if (hex != null && Character.isValidCodePoint(hex)) return String(Character.toChars(hex))
        }
        return BASIC_GLYPH_MAP[name]
    }

    private fun resolvePageContentStreams(pageDict: String): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        val contentsIdx = pageDict.indexOf("/Contents")
        if (contentsIdx < 0) return out
        val after = pageDict.substring(contentsIdx + "/Contents".length).trimStart()
        if (after.startsWith("[")) {
            val closeIdx = after.indexOf(']')
            val arrBody = if (closeIdx >= 0) after.substring(1, closeIdx) else after.substring(1)
            for (m in INDIRECT_REF_REGEX.findAll(arrBody)) {
                val objNum = m.groupValues[1].toIntOrNull() ?: continue
                readObjectDictAndDecodedStream(objNum)?.second?.let { out.add(it) }
            }
        } else {
            val m = INDIRECT_REF_REGEX.find(after)
            if (m != null && m.range.first < 8) {
                val objNum = m.groupValues[1].toIntOrNull()
                if (objNum != null) {
                    readObjectDictAndDecodedStream(objNum)?.second?.let { out.add(it) }
                }
            }
        }
        return out
    }

    private class StreamTextState(
        var activeFont: PdfFontCodec,
        var inTextObject: Boolean = false,
        var lastTmY: Float? = null,
        var tmX: Float = 0f,
        var tmY: Float = 0f,
        var lineStartX: Float = 0f,
        var lineStartY: Float = 0f,
        var hasLinePos: Boolean = false,
        var fontSize: Float = 12f,
        var ctmSx: Float = 1f,
        var ctmSy: Float = 1f,
        var ctmTx: Float = 0f,
        var ctmTy: Float = 0f,
        val rowBuf: StringBuilder = StringBuilder()
    )

    private fun flushPdfRow(
        state: StreamTextState,
        mediaBox: FloatArray,
        emitBoxes: Boolean,
        out: StringBuilder
    ) {
        val text = state.rowBuf.toString().trim()
        state.rowBuf.setLength(0)
        if (text.isEmpty()) {
            state.hasLinePos = false
            return
        }
        if (!emitBoxes || !state.hasLinePos) {
            if (out.isNotEmpty() && !out.endsWith("\n")) out.append('\n')
            out.append(text).append('\n')
            state.hasLinePos = false
            return
        }
        val mbW = (mediaBox[2] - mediaBox[0]).coerceAtLeast(1f)
        val mbH = (mediaBox[3] - mediaBox[1]).coerceAtLeast(1f)
        val effFont = (state.fontSize * state.ctmSy).let { if (it > 0.5f) it else 12f }
        val px = state.lineStartX * state.ctmSx + state.ctmTx
        val py = state.lineStartY * state.ctmSy + state.ctmTy
        val estW = (text.length * effFont * 0.50f).coerceIn(effFont * 0.6f, mbW)
        val nl = ((px - mediaBox[0]) / mbW).coerceIn(0f, 0.99f)
        val nr = ((px - mediaBox[0] + estW) / mbW).coerceIn(nl + 0.005f, 1f)
        val nt = ((mediaBox[3] - (py + effFont * 0.90f)) / mbH).coerceIn(0f, 0.99f)
        val nb = ((mediaBox[3] - (py - effFont * 0.25f)) / mbH).coerceIn(nt + 0.005f, 1f)
        if (out.isNotEmpty() && !out.endsWith("\n")) out.append('\n')
        out.append(String.format(Locale.US, "[PDF_BOX:%.4f,%.4f,%.4f,%.4f]%s\n", nl, nt, nr, nb, text))
        state.hasLinePos = false
    }

    private fun interpretContentStream(
        streamBytes: ByteArray,
        fonts: Map<String, PdfFontCodec>,
        formXObjects: Map<String, ByteArray>,
        mediaBox: FloatArray,
        emitBoxes: Boolean,
        out: StringBuilder,
        depth: Int
    ) {
        if (depth > 6 || streamBytes.isEmpty()) return
        val src = String(streamBytes, StandardCharsets.ISO_8859_1)
        val fontStack = ArrayDeque<PdfFontCodec>()
        val ctmStack = ArrayDeque<FloatArray>()
        val state = StreamTextState(activeFont = fonts.values.firstOrNull() ?: DEFAULT_FONT_CODEC)
        val operands = ArrayList<String>(8)

        var i = 0
        val len = src.length
        while (i < len) {
            val ch = src[i]
            when {
                ch.isWhitespace() || ch == '\u0000' -> i++
                ch == '%' -> {
                    while (i < len && src[i] != '\n' && src[i] != '\r') i++
                }
                ch == '(' -> {
                    val (lit, nextPos) = readLiteralStringToken(src, i)
                    operands.add(lit)
                    i = nextPos
                }
                ch == '<' && i + 1 < len && src[i + 1] == '<' -> {
                    var dictDepth = 1
                    i += 2
                    while (i < len && dictDepth > 0) {
                        if (i + 1 < len && src[i] == '<' && src[i + 1] == '<') {
                            dictDepth++; i += 2
                        } else if (i + 1 < len && src[i] == '>' && src[i + 1] == '>') {
                            dictDepth--; i += 2
                        } else if (src[i] == '(') {
                            i = readLiteralStringToken(src, i).second
                        } else {
                            i++
                        }
                    }
                }
                ch == '<' -> {
                    val gt = src.indexOf('>', i + 1)
                    if (gt < 0) break
                    operands.add(src.substring(i, gt + 1))
                    i = gt + 1
                }
                ch == '[' -> {
                    val (arrTok, nextPos) = readArrayToken(src, i)
                    operands.add(arrTok)
                    i = nextPos
                }
                ch == '/' -> {
                    val start = i
                    i++
                    while (i < len && !isPdfDelimiterOrSpace(src[i])) i++
                    operands.add(src.substring(start, i))
                }
                else -> {
                    val start = i
                    while (i < len && !isPdfDelimiterOrSpace(src[i])) i++
                    val tok = src.substring(start, i)
                    if (isNumberToken(tok)) {
                        operands.add(tok)
                    } else {
                        handleOperator(
                            op = tok,
                            operands = operands,
                            fonts = fonts,
                            formXObjects = formXObjects,
                            mediaBox = mediaBox,
                            emitBoxes = emitBoxes,
                            state = state,
                            out = out,
                            depth = depth,
                            fontStack = fontStack,
                            ctmStack = ctmStack
                        )
                        operands.clear()
                    }
                }
            }
        }
        flushPdfRow(state, mediaBox, emitBoxes, out)
    }

    private fun handleOperator(
        op: String,
        operands: List<String>,
        fonts: Map<String, PdfFontCodec>,
        formXObjects: Map<String, ByteArray>,
        mediaBox: FloatArray,
        emitBoxes: Boolean,
        state: StreamTextState,
        out: StringBuilder,
        depth: Int,
        fontStack: ArrayDeque<PdfFontCodec>,
        ctmStack: ArrayDeque<FloatArray>
    ) {
        when (op) {
            "q" -> {
                fontStack.addLast(state.activeFont)
                ctmStack.addLast(floatArrayOf(state.ctmSx, state.ctmSy, state.ctmTx, state.ctmTy))
            }
            "Q" -> {
                if (fontStack.isNotEmpty()) state.activeFont = fontStack.removeLast()
                if (ctmStack.isNotEmpty()) {
                    val prev = ctmStack.removeLast()
                    state.ctmSx = prev[0]; state.ctmSy = prev[1]; state.ctmTx = prev[2]; state.ctmTy = prev[3]
                }
            }
            "cm" -> if (operands.size >= 6) {
                val a = operands[operands.size - 6].toFloatOrNull() ?: 1f
                val d = operands[operands.size - 3].toFloatOrNull() ?: 1f
                val e = operands[operands.size - 2].toFloatOrNull() ?: 0f
                val f = operands[operands.size - 1].toFloatOrNull() ?: 0f
                state.ctmTx += e * state.ctmSx
                state.ctmTy += f * state.ctmSy
                if (abs(a) > 1e-4f) state.ctmSx *= a
                if (abs(d) > 1e-4f) state.ctmSy *= d
            }
            "BT" -> {
                flushPdfRow(state, mediaBox, emitBoxes, out)
                state.inTextObject = true
                state.lastTmY = null
                state.tmX = 0f
                state.tmY = 0f
                state.hasLinePos = false
            }
            "ET" -> {
                flushPdfRow(state, mediaBox, emitBoxes, out)
                state.inTextObject = false
            }
            "Tf" -> if (operands.size >= 2) {
                val rawFontName = operands[operands.size - 2].removePrefix("/")
                fonts[rawFontName]?.let { state.activeFont = it }
                operands[operands.size - 1].toFloatOrNull()?.takeIf { it > 0.5f }?.let { state.fontSize = it }
            }
            "T*" -> if (state.inTextObject) {
                flushPdfRow(state, mediaBox, emitBoxes, out)
                state.tmY -= state.fontSize * 1.2f
            }
            "Td", "TD" -> if (state.inTextObject && operands.size >= 2) {
                val dx = operands[operands.size - 2].toFloatOrNull() ?: 0f
                val dy = operands[operands.size - 1].toFloatOrNull() ?: 0f
                state.tmX += dx
                state.tmY += dy
                if (abs(dy) > 1.2f) {
                    flushPdfRow(state, mediaBox, emitBoxes, out)
                } else if (dx > 1.2f && state.rowBuf.isNotEmpty() && !state.rowBuf.endsWith(" ")) {
                    state.rowBuf.append(' ')
                }
            }
            "Tm" -> if (state.inTextObject && operands.size >= 6) {
                val newX = operands[operands.size - 2].toFloatOrNull()
                val newY = operands[operands.size - 1].toFloatOrNull()
                if (newX != null) state.tmX = newX
                if (newY != null) {
                    if (state.lastTmY != null && abs(newY - state.lastTmY!!) > 2.0f) {
                        flushPdfRow(state, mediaBox, emitBoxes, out)
                    } else if (state.lastTmY != null && state.rowBuf.isNotEmpty() && !state.rowBuf.endsWith(" ")) {
                        state.rowBuf.append(' ')
                    }
                    state.tmY = newY
                    state.lastTmY = newY
                }
            }
            "Tj" -> if (operands.isNotEmpty()) {
                if (!state.hasLinePos) {
                    state.lineStartX = state.tmX
                    state.lineStartY = state.tmY
                    state.hasLinePos = true
                }
                appendDecodedStringToken(operands.last(), state.activeFont, state.rowBuf)
            }
            "'", "\"" -> if (operands.isNotEmpty()) {
                flushPdfRow(state, mediaBox, emitBoxes, out)
                state.lineStartX = state.tmX
                state.lineStartY = state.tmY
                state.hasLinePos = true
                appendDecodedStringToken(operands.last(), state.activeFont, state.rowBuf)
            }
            "TJ" -> if (operands.isNotEmpty()) {
                val arr = operands.last()
                if (arr.startsWith("[") && arr.endsWith("]")) {
                    if (!state.hasLinePos) {
                        state.lineStartX = state.tmX
                        state.lineStartY = state.tmY
                        state.hasLinePos = true
                    }
                    decodeTjArray(arr.substring(1, arr.length - 1), state.activeFont, state.rowBuf)
                }
            }
            "Do" -> if (operands.isNotEmpty()) {
                val xName = operands.last().removePrefix("/")
                val formStream = formXObjects[xName]
                if (formStream != null) {
                    flushPdfRow(state, mediaBox, emitBoxes, out)
                    interpretContentStream(formStream, fonts, formXObjects, mediaBox, emitBoxes, out, depth + 1)
                }
            }
        }
    }

    private fun decodeTjArray(inner: String, font: PdfFontCodec, out: StringBuilder) {
        var i = 0
        val len = inner.length
        while (i < len) {
            val ch = inner[i]
            when {
                ch.isWhitespace() -> i++
                ch == '(' -> {
                    val (lit, nextPos) = readLiteralStringToken(inner, i)
                    appendDecodedStringToken(lit, font, out)
                    i = nextPos
                }
                ch == '<' -> {
                    val gt = inner.indexOf('>', i + 1)
                    if (gt < 0) break
                    appendDecodedStringToken(inner.substring(i, gt + 1), font, out)
                    i = gt + 1
                }
                else -> {
                    val start = i
                    while (i < len && !isPdfDelimiterOrSpace(inner[i])) i++
                    val kern = inner.substring(start, i).toFloatOrNull() ?: 0f
                    if (kern < -120f && out.isNotEmpty() && !out.endsWith(" ") && !out.endsWith("\n")) {
                        out.append(' ')
                    }
                }
            }
        }
    }

    private fun appendDecodedStringToken(token: String, font: PdfFontCodec, out: StringBuilder) {
        if (token.startsWith("(") && token.endsWith(")") && token.length >= 2) {
            val rawBytes = unescapePdfLiteralToBytes(token.substring(1, token.length - 1))
            out.append(font.decodeLiteralBytes(rawBytes))
        } else if (token.startsWith("<") && token.endsWith(">") && token.length >= 2) {
            out.append(font.decodeHexString(token.substring(1, token.length - 1)))
        }
    }

    private fun unescapePdfLiteralToBytes(inner: String): ByteArray {
        val out = ByteArrayOutputStream(inner.length)
        var i = 0
        while (i < inner.length) {
            val ch = inner[i]
            if (ch == '\\' && i + 1 < inner.length) {
                val next = inner[i + 1]
                when (next) {
                    'n' -> { out.write('\n'.code); i += 2 }
                    'r' -> { out.write('\r'.code); i += 2 }
                    't' -> { out.write('\t'.code); i += 2 }
                    'b' -> { out.write('\b'.code); i += 2 }
                    'f' -> { out.write(12); i += 2 }
                    '(', ')', '\\' -> { out.write(next.code and 0xFF); i += 2 }
                    '\r' -> i += if (i + 2 < inner.length && inner[i + 2] == '\n') 3 else 2
                    '\n' -> i += 2
                    in '0'..'7' -> {
                        var oct = next.code - '0'.code
                        var j = i + 2
                        var digits = 1
                        while (j < inner.length && digits < 3 && inner[j] in '0'..'7') {
                            oct = (oct shl 3) or (inner[j].code - '0'.code)
                            j++
                            digits++
                        }
                        out.write(oct and 0xFF)
                        i = j
                    }
                    else -> { out.write(next.code and 0xFF); i += 2 }
                }
            } else {
                out.write(ch.code and 0xFF)
                i++
            }
        }
        return out.toByteArray()
    }

    private fun readLiteralStringToken(src: String, startPos: Int): Pair<String, Int> {
        var depth = 0
        var i = startPos
        while (i < src.length) {
            val c = src[i]
            if (c == '\\') {
                i += 2
                continue
            }
            if (c == '(') depth++
            else if (c == ')') {
                depth--
                if (depth == 0) return src.substring(startPos, i + 1) to (i + 1)
            }
            i++
        }
        return src.substring(startPos) to src.length
    }

    private fun readArrayToken(src: String, startPos: Int): Pair<String, Int> {
        var depth = 0
        var i = startPos
        while (i < src.length) {
            val c = src[i]
            if (c == '(') {
                i = readLiteralStringToken(src, i).second
                continue
            }
            if (c == '[') depth++
            else if (c == ']') {
                depth--
                if (depth == 0) return src.substring(startPos, i + 1) to (i + 1)
            }
            i++
        }
        return src.substring(startPos) to src.length
    }

    private fun readObjectText(objNum: Int): String? {
        return when (val loc = xrefMap[objNum]) {
            is XrefLoc.Direct -> {
                val raw = readRawObjectBytesAt(loc.offset, source.size) ?: return null
                val streamIdx = indexOfKeywordStream(raw)
                val end = if (streamIdx > 0) streamIdx else raw.size
                String(raw, 0, end, StandardCharsets.ISO_8859_1)
            }
            is XrefLoc.Compressed -> {
                val map = objStmCache.getOrPut(loc.objStmNum) { decodeObjectStream(loc.objStmNum) }
                map[objNum]
            }
            null -> null
        }
    }

    private fun decodeObjectStream(objStmNum: Int): Map<Int, String> {
        val pair = readObjectDictAndDecodedStream(objStmNum) ?: return emptyMap()
        val (dict, decoded) = pair
        val nCount = N_KEY_REGEX.find(dict)?.groupValues?.get(1)?.toIntOrNull() ?: return emptyMap()
        val firstOff = FIRST_KEY_REGEX.find(dict)?.groupValues?.get(1)?.toIntOrNull() ?: return emptyMap()
        if (nCount <= 0 || firstOff <= 0 || firstOff > decoded.size) return emptyMap()

        val headerTokens = String(decoded, 0, firstOff, StandardCharsets.ISO_8859_1)
            .trim()
            .split(Regex("\\s+"))
            .mapNotNull { it.toIntOrNull() }
        if (headerTokens.size < nCount * 2) return emptyMap()

        val result = HashMap<Int, String>(nCount * 2)
        for (k in 0 until nCount) {
            val num = headerTokens[k * 2]
            val relStart = firstOff + headerTokens[k * 2 + 1]
            val relEnd = if (k + 1 < nCount) firstOff + headerTokens[(k + 1) * 2 + 1] else decoded.size
            if (relStart in firstOff..decoded.size && relEnd in relStart..decoded.size) {
                result[num] = String(decoded, relStart, relEnd - relStart, StandardCharsets.ISO_8859_1)
            }
        }
        return result
    }

    private fun readObjectDictAndDecodedStream(objNum: Int): Pair<String, ByteArray>? {
        val loc = xrefMap[objNum] as? XrefLoc.Direct ?: return null
        val raw = readRawObjectBytesAt(loc.offset, source.size) ?: return null
        val (dict, streamRaw) = splitObjectDictAndStream(raw) ?: return null
        val decoded = decodePdfStreamPayload(dict, streamRaw) ?: return null
        return dict to decoded
    }

    private fun resolveStreamLengthFromDict(dictText: String): Int? {
        LENGTH_DIRECT_REGEX.find(dictText)?.groupValues?.get(1)?.toIntOrNull()?.let {
            if (it >= 0) return it
        }
        val refObjNum = LENGTH_INDIRECT_REGEX.find(dictText)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val refBody = readObjectText(refObjNum)?.trim() ?: return null
        val payloadAfterHeader = OBJ_HEADER_PREFIX_REGEX.replaceFirst(refBody, "").trim()
        return payloadAfterHeader.toIntOrNull()?.takeIf { it >= 0 }
            ?: Regex("(\\d+)").find(payloadAfterHeader)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it >= 0 }
    }

    private fun readRawObjectBytesAt(offset: Long, fileSize: Long): ByteArray? {
        val initialLen = minOf(65536L, fileSize - offset).toInt()
        if (initialLen <= 8) return null
        val firstChunk = readAt(offset, initialLen) ?: return null
        val firstStr = String(firstChunk, StandardCharsets.ISO_8859_1)
        val endObjIdx = firstStr.indexOf("endobj")
        if (endObjIdx >= 0) return firstChunk.copyOf(endObjIdx)

        val dictHeaderPreview = firstStr.substringBefore("stream")
        val declaredLength = resolveStreamLengthFromDict(dictHeaderPreview) ?: 0
        val maxRead = minOf(
            fileSize - offset,
            maxOf(262144L, declaredLength.toLong() + 8192L).coerceAtMost(4L * 1024L * 1024L)
        ).toInt()
        val fullChunk = readAt(offset, maxRead) ?: return firstChunk
        val fullStr = String(fullChunk, StandardCharsets.ISO_8859_1)
        val fullEnd = fullStr.indexOf("endobj")
        return if (fullEnd >= 0) fullChunk.copyOf(fullEnd) else fullChunk
    }

    private fun splitObjectDictAndStream(rawObj: ByteArray): Pair<String, ByteArray>? {
        val streamPos = indexOfKeywordStream(rawObj)
        if (streamPos < 0) return null
        val dictText = String(rawObj, 0, streamPos, StandardCharsets.ISO_8859_1)
        var dataStart = streamPos + 6
        if (dataStart < rawObj.size && rawObj[dataStart] == '\r'.code.toByte()) dataStart++
        if (dataStart < rawObj.size && rawObj[dataStart] == '\n'.code.toByte()) dataStart++
        if (dataStart >= rawObj.size) return null

        val declaredLength = resolveStreamLengthFromDict(dictText)
        if (declaredLength != null && dataStart + declaredLength <= rawObj.size) {
            return dictText to rawObj.copyOfRange(dataStart, dataStart + declaredLength)
        }

        val endStreamMarker = ENDSTREAM_BYTES
        var dataEnd = rawObj.size
        for (p in (rawObj.size - endStreamMarker.size) downTo dataStart) {
            if (rawObj[p] == endStreamMarker[0]) {
                var ok = true
                for (j in 1 until endStreamMarker.size) {
                    if (rawObj[p + j] != endStreamMarker[j]) {
                        ok = false
                        break
                    }
                }
                if (ok) {
                    dataEnd = p
                    break
                }
            }
        }
        while (dataEnd > dataStart && (rawObj[dataEnd - 1] == '\n'.code.toByte() || rawObj[dataEnd - 1] == '\r'.code.toByte())) {
            dataEnd--
        }
        if (dataEnd <= dataStart) return dictText to ByteArray(0)
        return dictText to rawObj.copyOfRange(dataStart, dataEnd)
    }

    private fun decodePdfStreamPayload(dictText: String, rawStream: ByteArray): ByteArray? {
        if (rawStream.isEmpty()) return ByteArray(0)
        val hasFlate = dictText.contains("/FlateDecode")
        val inflated = if (hasFlate) inflateZlibOrRaw(rawStream) ?: return null else rawStream

        val predictor = PREDICTOR_REGEX.find(dictText)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val columns = COLUMNS_REGEX.find(dictText)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        if (predictor >= 10 && columns > 0) {
            return applyPngUpSubPredictor(inflated, columns)
        }
        return inflated
    }

    private fun applyPngUpSubPredictor(data: ByteArray, columns: Int): ByteArray {
        val stride = columns + 1
        if (stride <= 1 || data.size < stride) return data
        val rows = data.size / stride
        val out = ByteArray(rows * columns)
        var prevRow = ByteArray(columns)
        for (r in 0 until rows) {
            val srcBase = r * stride
            val filterType = data[srcBase].toInt() and 0xFF
            val curRow = ByteArray(columns)
            for (c in 0 until columns) {
                val raw = data[srcBase + 1 + c].toInt() and 0xFF
                val left = if (c > 0) (curRow[c - 1].toInt() and 0xFF) else 0
                val up = prevRow[c].toInt() and 0xFF
                val upLeft = if (c > 0) (prevRow[c - 1].toInt() and 0xFF) else 0
                val recon = when (filterType) {
                    1 -> (raw + left) and 0xFF
                    2 -> (raw + up) and 0xFF
                    3 -> (raw + ((left + up) ushr 1)) and 0xFF
                    4 -> (raw + paethPredictor(left, up, upLeft)) and 0xFF
                    else -> raw
                }
                curRow[c] = recon.toByte()
            }
            System.arraycopy(curRow, 0, out, r * columns, columns)
            prevRow = curRow
        }
        return out
    }

    private fun paethPredictor(a: Int, b: Int, c: Int): Int {
        val p = a + b - c
        val pa = abs(p - a)
        val pb = abs(p - b)
        val pc = abs(p - c)
        return when {
            pa <= pb && pa <= pc -> a
            pb <= pc -> b
            else -> c
        }
    }

    private fun inflateZlibOrRaw(data: ByteArray): ByteArray? {
        val out = ByteArrayOutputStream(minOf(data.size * 3, 2 * 1024 * 1024))
        val buf = ByteArray(8192)
        for (nowrap in arrayOf(false, true)) {
            val inflater = Inflater(nowrap)
            try {
                inflater.setInput(data)
                var total = 0
                while (!inflater.finished() && !inflater.needsDictionary() && total < 8 * 1024 * 1024) {
                    val n = inflater.inflate(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    total += n
                }
                if (out.size() > 0) return out.toByteArray()
            } catch (_: Throwable) {
            } finally {
                inflater.end()
                out.reset()
            }
        }
        return null
    }

    private fun indexOfKeywordStream(raw: ByteArray): Int {
        val marker = STREAM_BYTES
        val limit = raw.size - marker.size
        var i = 0
        while (i <= limit) {
            if (raw[i] == marker[0]) {
                val prevOk = i == 0 || !raw[i - 1].toInt().toChar().isLetter()
                if (prevOk) {
                    var ok = true
                    for (j in 1 until marker.size) {
                        if (raw[i + j] != marker[j]) {
                            ok = false
                            break
                        }
                    }
                    val nextIdx = i + marker.size
                    val nextOk = nextIdx >= raw.size || raw[nextIdx] == '\r'.code.toByte() || raw[nextIdx] == '\n'.code.toByte() || raw[nextIdx] == ' '.code.toByte()
                    if (ok && nextOk) return i
                }
            }
            i++
        }
        return -1
    }

    private fun extractSubDictOrRef(parentDict: String, key: String): String? {
        val idx = parentDict.indexOf(key)
        if (idx < 0) return null
        val after = parentDict.substring(idx + key.length).trimStart()
        if (after.startsWith("<<")) {
            var depth = 0
            var i = 0
            while (i + 1 < after.length) {
                if (after[i] == '<' && after[i + 1] == '<') {
                    depth++; i += 2; continue
                }
                if (after[i] == '>' && after[i + 1] == '>') {
                    depth--; i += 2
                    if (depth == 0) return after.substring(0, i)
                    continue
                }
                i++
            }
            return after
        }
        val refMatch = INDIRECT_REF_REGEX.find(after)
        if (refMatch != null && refMatch.range.first < 4) {
            return refMatch.value
        }
        val nameEnd = after.indexOfFirst { isPdfDelimiterOrSpace(it) && it != '/' }
        return if (nameEnd > 0) after.substring(0, nameEnd) else after
    }

    private fun extractBracketArrayAfterKey(parentDict: String, key: String): String? {
        val idx = parentDict.indexOf(key)
        if (idx < 0) return null
        val after = parentDict.substring(idx + key.length).trimStart()
        if (after.startsWith("[")) {
            return readArrayToken(after, 0).first.removeSurrounding("[", "]")
        }
        val refMatch = INDIRECT_REF_REGEX.find(after)
        if (refMatch != null && refMatch.range.first < 4) {
            val arrObj = readObjectText(refMatch.groupValues[1].toInt()) ?: return null
            val bStart = arrObj.indexOf('[')
            if (bStart >= 0) return readArrayToken(arrObj, bStart).first.removeSurrounding("[", "]")
        }
        return null
    }

    private fun readBigEndianInt(bytes: ByteArray, offset: Int, width: Int): Long {
        var acc = 0L
        for (i in 0 until width) {
            acc = (acc shl 8) or (bytes[offset + i].toLong() and 0xFFL)
        }
        return acc
    }

    private fun readAt(offset: Long, len: Int): ByteArray? {
        if (offset < 0L || len <= 0) return null
        val buf = ByteBuffer.allocateDirect(len)
        val got = source.readAt(offset, buf)
        if (got <= 0) return null
        buf.flip()
        val out = ByteArray(got)
        buf.get(out)
        return out
    }

    companion object {
        private val STREAM_BYTES = "stream".toByteArray(StandardCharsets.ISO_8859_1)
        private val ENDSTREAM_BYTES = "endstream".toByteArray(StandardCharsets.ISO_8859_1)

        private val STARTXREF_REGEX = Regex("startxref\\s+(\\d+)")
        private val XREF_SUBSECTION_REGEX = Regex("^(\\d+)\\s+(\\d+)$")
        private val XREF_ENTRY_REGEX = Regex("^(\\d{10})\\s+(\\d{5})\\s+([nf])$")
        private val REF_ROOT_REGEX = Regex("/Root\\s+(\\d+)\\s+\\d+\\s+R")
        private val REF_PAGES_REGEX = Regex("/Pages\\s+(\\d+)\\s+\\d+\\s+R")
        private val PREV_OFFSET_REGEX = Regex("/Prev\\s+(\\d+)")
        private val XREF_STM_REGEX = Regex("/XRefStm\\s+(\\d+)")
        private val W_ARRAY_REGEX = Regex("/W\\s*\\[\\s*(\\d+)\\s+(\\d+)\\s+(\\d+)\\s*]")
        private val SIZE_KEY_REGEX = Regex("/Size\\s+(\\d+)")
        private val INDEX_ARRAY_REGEX = Regex("/Index\\s*\\[([^]]+)]")
        private val N_KEY_REGEX = Regex("/N\\s+(\\d+)")
        private val FIRST_KEY_REGEX = Regex("/First\\s+(\\d+)")
        private val PREDICTOR_REGEX = Regex("/Predictor\\s+(\\d+)")
        private val COLUMNS_REGEX = Regex("/Columns\\s+(\\d+)")
        private val LENGTH_DIRECT_REGEX = Regex("/Length\\s+(\\d+)(?!\\d)(?!\\s+\\d+\\s+R\\b)")
        private val LENGTH_INDIRECT_REGEX = Regex("/Length\\s+(\\d+)\\s+\\d+\\s+R\\b")
        private val OBJ_HEADER_PREFIX_REGEX = Regex("^\\d+\\s+\\d+\\s+obj\\b")
        private val OBJ_HEADER_SCAN_REGEX = Regex("(?:^|[\\r\\n])(\\d+)\\s+(\\d+)\\s+obj\\b")
        private val TYPE_CATALOG_REGEX = Regex("/Type\\s*/Catalog\\b")
        private val TYPE_PAGES_NODE_REGEX = Regex("/Type\\s*/Pages\\b")
        private val TYPE_PAGE_ONLY_REGEX = Regex("/Type\\s*/Page\\b(?![sS])")
        private val SUBTYPE_FORM_REGEX = Regex("/Subtype\\s*/Form\\b")
        private val INDIRECT_REF_REGEX = Regex("(\\d+)\\s+(\\d+)\\s+R\\b")
        private val INDIRECT_REF_EXACT_REGEX = Regex("^(\\d+)\\s+(\\d+)\\s+R$")
        private val RESOURCE_ENTRY_REF_REGEX = Regex("/([^\\s/<>\\[\\]()]+)\\s+(\\d+)\\s+\\d+\\s+R")
        private val TO_UNICODE_REF_REGEX = Regex("/ToUnicode\\s+(\\d+)\\s+\\d+\\s+R")
        private val DIFF_TOKEN_REGEX = Regex("/[^\\s/<>\\[\\]()]+|-?\\d+")

        private val DEFAULT_FONT_CODEC = PdfFontCodec(
            cmap = emptyMap(),
            isTwoByteCid = false,
            baseCharset = Charset.forName("windows-1252"),
            differences = emptyMap()
        )

        private val BASIC_GLYPH_MAP = mapOf(
            "space" to " ", "hyphen" to "-", "minus" to "−", "endash" to "–", "emdash" to "—",
            "bullet" to "•", "quotesingle" to "'", "quotedblleft" to "“", "quotedblright" to "”",
            "quoteleft" to "‘", "quoteright" to "’", "fi" to "fi", "fl" to "fl", "ff" to "ff",
            "ffi" to "ffi", "ffl" to "ffl", "ellipsis" to "…", "Euro" to "€", "copyright" to "©",
            "registered" to "®", "trademark" to "™", "degree" to "°", "plusminus" to "±",
            "zero" to "0", "one" to "1", "two" to "2", "three" to "3", "four" to "4",
            "five" to "5", "six" to "6", "seven" to "7", "eight" to "8", "nine" to "9",
            "period" to ".", "comma" to ",", "colon" to ":", "semicolon" to ";",
            "exclam" to "!", "question" to "?", "parenleft" to "(", "parenright" to ")",
            "slash" to "/", "percent" to "%", "ampersand" to "&", "at" to "@"
        )

        internal fun parseToUnicodeCMap(cmapText: String, outMap: MutableMap<Int, String>) {
            val bfCharBlocks = Regex("beginbfchar([\\s\\S]*?)endbfchar").findAll(cmapText)
            val pairRegex = Regex("<([0-9A-Fa-f]+)>\\s*<([0-9A-Fa-f]+)>")
            for (block in bfCharBlocks) {
                for (m in pairRegex.findAll(block.groupValues[1])) {
                    val srcCode = m.groupValues[1].toIntOrNull(16) ?: continue
                    val dstStr = decodeCMapHexToUnicode(m.groupValues[2])
                    if (dstStr.isNotEmpty()) outMap[srcCode] = dstStr
                }
            }

            val bfRangeBlocks = Regex("beginbfrange([\\s\\S]*?)endbfrange").findAll(cmapText)
            val rangeEntryRegex = Regex("<([0-9A-Fa-f]+)>\\s*<([0-9A-Fa-f]+)>\\s*(?:<([0-9A-Fa-f]+)>|\\[([^]]*)])")
            val hexItemRegex = Regex("<([0-9A-Fa-f]+)>")
            for (block in bfRangeBlocks) {
                for (m in rangeEntryRegex.findAll(block.groupValues[1])) {
                    val startCode = m.groupValues[1].toIntOrNull(16) ?: continue
                    val endCode = m.groupValues[2].toIntOrNull(16) ?: continue
                    val span = (endCode - startCode).coerceIn(0, 4096)
                    val singleTargetHex = m.groupValues[3]
                    val arrayTargetBody = m.groupValues[4]
                    if (singleTargetHex.isNotEmpty()) {
                        val baseStr = decodeCMapHexToUnicode(singleTargetHex)
                        if (baseStr.isEmpty()) continue
                        val baseCp = baseStr.codePointAt(0)
                        for (off in 0..span) {
                            val cp = baseCp + off
                            if (Character.isValidCodePoint(cp)) {
                                outMap[startCode + off] = String(Character.toChars(cp))
                            }
                        }
                    } else if (arrayTargetBody.isNotEmpty()) {
                        var off = 0
                        for (hm in hexItemRegex.findAll(arrayTargetBody)) {
                            if (off > span) break
                            val dstStr = decodeCMapHexToUnicode(hm.groupValues[1])
                            if (dstStr.isNotEmpty()) outMap[startCode + off] = dstStr
                            off++
                        }
                    }
                }
            }
        }

        private fun decodeCMapHexToUnicode(hex: String): String {
            val clean = hex.trim()
            if (clean.length < 2) return ""
            val padded = if (clean.length % 2 == 1) "0$clean" else clean
            val bytes = ByteArray(padded.length / 2)
            for (i in bytes.indices) {
                bytes[i] = padded.substring(i * 2, i * 2 + 2).toIntOrNull(16)?.toByte() ?: 0
            }
            return if (bytes.size >= 2 && bytes.size % 2 == 0) {
                String(bytes, StandardCharsets.UTF_16BE).replace("\u0000", "")
            } else {
                String(bytes, StandardCharsets.ISO_8859_1)
            }
        }

        private fun isPdfDelimiterOrSpace(c: Char): Boolean {
            return c.isWhitespace() || c == '(' || c == ')' || c == '<' || c == '>' ||
                c == '[' || c == ']' || c == '{' || c == '}' || c == '/' || c == '%'
        }

        private fun isNumberToken(tok: String): Boolean {
            if (tok.isEmpty()) return false
            var hasDigit = false
            for (i in tok.indices) {
                val c = tok[i]
                when {
                    c in '0'..'9' -> hasDigit = true
                    (c == '+' || c == '-') && i == 0 -> {}
                    c == '.' -> {}
                    else -> return false
                }
            }
            return hasDigit
        }
    }
}
