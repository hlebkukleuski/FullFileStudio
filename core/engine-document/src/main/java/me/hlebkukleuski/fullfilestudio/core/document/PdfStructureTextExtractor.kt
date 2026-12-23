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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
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
        val inheritedMediaBox: String? = null,
        val inheritedRotate: Int = 0
    )

    internal class PdfFontCodec(
        val cmap: Map<Int, String>,
        val isTwoByteCid: Boolean,
        val baseCharset: Charset,
        val differences: Map<Int, String>,
        val isDirectUcs2Cid: Boolean = false,
        val codeWidths: Map<Int, Float> = emptyMap(),
        val defaultCidWidth: Float = -1f,
        val isMonospace: Boolean = false
    ) {
        private fun widthEmForCode(code: Int, decoded: String): Float {
            codeWidths[code]?.let { if (it > 0f) return it }
            if (defaultCidWidth > 0f) return defaultCidWidth
            return estimateTextWidthEm(decoded, isMonospace)
        }

        fun decodeLiteralBytes(rawBytes: ByteArray): String = decodeLiteralWithAdvance(rawBytes).first

        fun decodeLiteralWithAdvance(rawBytes: ByteArray): Pair<String, Float> {
            if (rawBytes.isEmpty()) return "" to 0f
            if (isTwoByteCid && rawBytes.size >= 2 && rawBytes.size % 2 == 0) {
                val sb = StringBuilder(rawBytes.size / 2)
                var adv = 0f
                var i = 0
                while (i + 1 < rawBytes.size) {
                    val code = ((rawBytes[i].toInt() and 0xFF) shl 8) or (rawBytes[i + 1].toInt() and 0xFF)
                    val mapped = cmap[code]
                    if (mapped != null) {
                        sb.append(mapped)
                        adv += widthEmForCode(code, mapped)
                    } else if (isDirectUcs2Cid && code in 0x20..0xD7FF) {
                        val s = code.toChar().toString()
                        sb.append(s)
                        adv += widthEmForCode(code, s)
                    }
                    i += 2
                }
                return sb.toString() to adv
            }
            val sb = StringBuilder(rawBytes.size)
            var adv = 0f
            for (b in rawBytes) {
                val code = b.toInt() and 0xFF
                val mapped = cmap[code] ?: differences[code]
                val s = mapped ?: String(byteArrayOf(b), baseCharset)
                sb.append(s)
                adv += widthEmForCode(code, s)
            }
            return sb.toString() to adv
        }

        fun decodeHexString(hex: String): String = decodeHexWithAdvance(hex).first

        fun decodeHexWithAdvance(hex: String): Pair<String, Float> {
            val clean = hex.filter { !it.isWhitespace() }
            if (clean.isEmpty()) return "" to 0f
            val padded = if (clean.length % 2 == 1) "${clean}0" else clean
            if (cmap.isNotEmpty() || isTwoByteCid) {
                if ((isTwoByteCid || padded.length % 4 == 0) && padded.length >= 4) {
                    val sb4 = StringBuilder(padded.length / 4)
                    var adv4 = 0f
                    var hits4 = 0
                    var i = 0
                    while (i + 4 <= padded.length) {
                        val code = padded.substring(i, i + 4).toIntOrNull(16) ?: 0
                        val mapped = cmap[code]
                        if (mapped != null) {
                            sb4.append(mapped)
                            adv4 += widthEmForCode(code, mapped)
                            hits4++
                        } else if (isDirectUcs2Cid && code in 0x20..0xD7FF) {
                            val s = code.toChar().toString()
                            sb4.append(s)
                            adv4 += widthEmForCode(code, s)
                        }
                        i += 4
                    }
                    if (isTwoByteCid || hits4 > 0) return sb4.toString() to adv4
                }
                val sb2 = StringBuilder(padded.length / 2)
                var adv2 = 0f
                var i = 0
                while (i + 2 <= padded.length) {
                    val code = padded.substring(i, i + 2).toIntOrNull(16) ?: 0
                    val mapped = cmap[code] ?: differences[code]
                    val s = mapped ?: String(byteArrayOf(code.toByte()), baseCharset)
                    sb2.append(s)
                    adv2 += widthEmForCode(code, s)
                    i += 2
                }
                return sb2.toString() to adv2
            }
            val bytes = ByteArray(padded.length / 2)
            for (i in bytes.indices) {
                bytes[i] = padded.substring(i * 2, i * 2 + 2).toIntOrNull(16)?.toByte() ?: 0x20
            }
            if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
                val s = String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
                return s to estimateTextWidthEm(s, isMonospace)
            }
            return decodeLiteralWithAdvance(bytes)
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
        val pageRotate = resolvePageRotate(page)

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
        interpretContentStream(combinedContent, pageFonts, formXObjects, mediaBox, pageRotate, emitBoxes, sb, 0)
        return sb.toString()
            .lines()
            .joinToString("\n") { it.replace(Regex("[ \\t]{2,}"), " ").trimEnd() }
            .trim()
    }

    private fun resolvePageRotate(page: PageEntry): Int {
        val raw = PAGE_ROTATE_REGEX.find(page.pageDict)?.groupValues?.get(1)?.toIntOrNull()
            ?: page.inheritedRotate
        return ((raw % 360) + 360) % 360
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
        inheritedMediaBox: String? = null,
        inheritedRotate: Int = 0
    ) {
        if (depth > 32 || outPages.size >= 10_000 || !visited.add(nodeObjNum)) return
        val dict = readObjectText(nodeObjNum) ?: return
        val localResources = extractSubDictOrRef(dict, "/Resources") ?: inheritedResources
        val localMediaBox = extractBracketArrayAfterKey(dict, "/CropBox")
            ?: extractBracketArrayAfterKey(dict, "/MediaBox")
            ?: inheritedMediaBox
        val localRotate = PAGE_ROTATE_REGEX.find(dict)?.groupValues?.get(1)?.toIntOrNull() ?: inheritedRotate

        if (TYPE_PAGES_NODE_REGEX.containsMatchIn(dict)) {
            val kidsBlock = extractBracketArrayAfterKey(dict, "/Kids") ?: return
            for (m in INDIRECT_REF_REGEX.findAll(kidsBlock)) {
                val kidNum = m.groupValues[1].toIntOrNull() ?: continue
                collectPagesTree(kidNum, localResources, visited, outPages, depth + 1, localMediaBox, localRotate)
            }
        } else if (TYPE_PAGE_ONLY_REGEX.containsMatchIn(dict)) {
            outPages.add(PageEntry(nodeObjNum, dict, localResources, localMediaBox, localRotate))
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

    private class ParsedFormXObject(
        val stream: ByteArray,
        val matrix: FloatArray,
        val fonts: Map<String, PdfFontCodec>,
        val childForms: Map<String, ParsedFormXObject>
    )

    private fun parseFormXObjectsFromResources(
        resourcesDict: String,
        depth: Int = 0,
        visitedObjs: MutableSet<Int> = HashSet()
    ): Map<String, ParsedFormXObject> {
        if (depth > 5 || resourcesDict.isEmpty()) return emptyMap()
        var xobjSub = extractSubDictOrRef(resourcesDict, "/XObject") ?: return emptyMap()
        val refMatch = INDIRECT_REF_EXACT_REGEX.matchEntire(xobjSub.trim())
        if (refMatch != null) {
            xobjSub = readObjectText(refMatch.groupValues[1].toInt()) ?: return emptyMap()
        }
        val forms = HashMap<String, ParsedFormXObject>()
        for (m in RESOURCE_ENTRY_REF_REGEX.findAll(xobjSub)) {
            if (forms.size >= 32) break
            val name = m.groupValues[1]
            val objNum = m.groupValues[2].toIntOrNull() ?: continue
            if (!visitedObjs.add(objNum)) continue
            val dictAndStream = readObjectDictAndDecodedStream(objNum) ?: continue
            val formDict = dictAndStream.first
            if (SUBTYPE_FORM_REGEX.containsMatchIn(formDict)) {
                val rawMatrix = extractBracketArrayAfterKey(formDict, "/Matrix")
                val matrixNums = rawMatrix?.trim()?.split(Regex("\\s+"))?.mapNotNull { it.toFloatOrNull() }
                val formMatrix = if (matrixNums != null && matrixNums.size >= 6) {
                    floatArrayOf(matrixNums[0], matrixNums[1], matrixNums[2], matrixNums[3], matrixNums[4], matrixNums[5])
                } else {
                    floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f)
                }
                val rawFormRes = extractSubDictOrRef(formDict, "/Resources")
                val resolvedFormRes = if (rawFormRes != null) {
                    val trimmed = rawFormRes.trim()
                    INDIRECT_REF_EXACT_REGEX.matchEntire(trimmed)
                        ?.let { readObjectText(it.groupValues[1].toInt()) } ?: trimmed
                } else {
                    ""
                }
                val formFonts = if (resolvedFormRes.isNotEmpty()) parseFontMapFromResources(resolvedFormRes) else emptyMap()
                val childForms = if (resolvedFormRes.isNotEmpty()) {
                    parseFormXObjectsFromResources(resolvedFormRes, depth + 1, visitedObjs)
                } else {
                    emptyMap()
                }
                forms[name] = ParsedFormXObject(
                    stream = dictAndStream.second,
                    matrix = formMatrix,
                    fonts = formFonts,
                    childForms = childForms
                )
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

        var baseFontName = BASE_FONT_NAME_REGEX.find(fontDict)?.groupValues?.get(1) ?: ""
        val codeWidths = HashMap<Int, Float>()
        var defaultCidWidth = -1f

        val firstChar = FIRST_CHAR_REGEX.find(fontDict)?.groupValues?.get(1)?.toIntOrNull()
        val widthsArr = extractBracketArrayAfterKey(fontDict, "/Widths")
        if (firstChar != null && widthsArr != null) {
            val nums = widthsArr.trim().split(Regex("\\s+")).mapNotNull { it.toFloatOrNull() }
            for (idx in nums.indices) {
                if (idx >= 512) break
                val w = nums[idx]
                if (w > 0f) codeWidths[firstChar + idx] = w / 1000f
            }
        }

        val descArr = extractBracketArrayAfterKey(fontDict, "/DescendantFonts")
        if (descArr != null) {
            val cidRef = INDIRECT_REF_REGEX.find(descArr)?.groupValues?.get(1)?.toIntOrNull()
            val cidDict = if (cidRef != null) readObjectText(cidRef) else descArr
            if (!cidDict.isNullOrEmpty()) {
                if (baseFontName.isEmpty()) {
                    baseFontName = BASE_FONT_NAME_REGEX.find(cidDict)?.groupValues?.get(1) ?: ""
                }
                val dw = CID_DW_REGEX.find(cidDict)?.groupValues?.get(1)?.toFloatOrNull()
                if (dw != null && dw > 0f) {
                    defaultCidWidth = dw / 1000f
                }
                val cidWArr = extractBracketArrayAfterRegexKey(cidDict, CID_W_KEY_REGEX)
                if (cidWArr != null) {
                    parseCidFontWidthsArray(cidWArr, codeWidths)
                }
            }
        }

        val isMonospace = isMonospaceFontName(baseFontName)

        return PdfFontCodec(
            cmap = cmap,
            isTwoByteCid = isType0Identity,
            baseCharset = baseCharset,
            differences = differences,
            codeWidths = codeWidths,
            defaultCidWidth = defaultCidWidth,
            isMonospace = isMonospace
        )
    }

    private fun parseCidFontWidthsArray(wBody: String, outWidths: MutableMap<Int, Float>) {
        var i = 0
        val len = wBody.length
        fun skipWs() {
            while (i < len && wBody[i].isWhitespace()) i++
        }
        fun readNum(): Float? {
            skipWs()
            if (i >= len) return null
            val start = i
            while (i < len && !isPdfDelimiterOrSpace(wBody[i])) i++
            return if (i > start) wBody.substring(start, i).toFloatOrNull() else null
        }
        while (i < len && outWidths.size < 65536) {
            val firstCid = readNum()?.toInt() ?: break
            skipWs()
            if (i >= len) break
            if (wBody[i] == '[') {
                val (arrTok, nextPos) = readArrayToken(wBody, i)
                i = nextPos
                val vals = arrTok.removeSurrounding("[", "]").trim().split(Regex("\\s+")).mapNotNull { it.toFloatOrNull() }
                for (k in vals.indices) {
                    if (outWidths.size >= 65536) break
                    if (vals[k] > 0f) outWidths[firstCid + k] = vals[k] / 1000f
                }
            } else {
                val lastCid = readNum()?.toInt() ?: break
                val wVal = readNum() ?: break
                if (wVal > 0f && lastCid >= firstCid) {
                    val clampedLast = minOf(lastCid, firstCid + 8192)
                    val wEm = wVal / 1000f
                    for (cid in firstCid..clampedLast) {
                        if (outWidths.size >= 65536) break
                        outWidths[cid] = wEm
                    }
                }
            }
        }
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

    private class GraphicsStateSnapshot(
        val font: PdfFontCodec,
        val fontSize: Float,
        val leading: Float,
        val charSpacing: Float,
        val wordSpacing: Float,
        val horizScale: Float,
        val ctm: FloatArray
    )

    private class StreamTextState(
        var activeFont: PdfFontCodec,
        var inTextObject: Boolean = false,
        var hasLastTm: Boolean = false,
        var lastTmE: Float = 0f,
        var lastTmF: Float = 0f,
        var lastTmUx: Float = 1f,
        var lastTmUy: Float = 0f,
        var lastTmVx: Float = 0f,
        var lastTmVy: Float = 1f,
        var lastTmAngleDeg: Float = 0f,
        var tm: FloatArray = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f),
        var tlm: FloatArray = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f),
        var lineStartTrm: FloatArray = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f),
        var lineStartFontSize: Float = 12f,
        var hasLinePos: Boolean = false,
        var fontSize: Float = 12f,
        var leading: Float = 0f,
        var charSpacing: Float = 0f,
        var wordSpacing: Float = 0f,
        var horizScale: Float = 1f,
        var ctm: FloatArray = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f),
        var rowAdvancePts: Float = 0f,
        val rowBuf: StringBuilder = StringBuilder()
    )

    private fun computeTextAdvancePts(decoded: String, advEm: Float, state: StreamTextState): Float {
        val charCount = decoded.codePointCount(0, decoded.length)
        var spaceCount = 0
        for (i in decoded.indices) {
            if (decoded[i] == ' ') spaceCount++
        }
        return ((advEm * state.fontSize) + charCount * state.charSpacing + spaceCount * state.wordSpacing) * state.horizScale
    }

    private fun mulPdfMatrix(lhs: FloatArray, rhs: FloatArray): FloatArray = floatArrayOf(
        lhs[0] * rhs[0] + lhs[1] * rhs[2],
        lhs[0] * rhs[1] + lhs[1] * rhs[3],
        lhs[2] * rhs[0] + lhs[3] * rhs[2],
        lhs[2] * rhs[1] + lhs[3] * rhs[3],
        lhs[4] * rhs[0] + lhs[5] * rhs[2] + rhs[4],
        lhs[4] * rhs[1] + lhs[5] * rhs[3] + rhs[5]
    )

    private fun advanceTmAlongBaseline(state: StreamTextState, deltaTextPts: Float) {
        if (abs(deltaTextPts) <= 1e-5f) return
        state.tm = mulPdfMatrix(floatArrayOf(1f, 0f, 0f, 1f, deltaTextPts, 0f), state.tm)
    }

    private fun applyPageRotateNorm(u: Float, v: Float, pageRotate: Int): Pair<Float, Float> = when (pageRotate) {
        90 -> (1f - v) to u
        180 -> (1f - u) to (1f - v)
        270 -> v to (1f - u)
        else -> u to v
    }

    private fun captureLineStart(state: StreamTextState) {
        if (!state.hasLinePos) {
            state.lineStartTrm = mulPdfMatrix(state.tm, state.ctm)
            state.lineStartFontSize = state.fontSize
            state.rowAdvancePts = 0f
            state.hasLinePos = true
        }
    }

    private fun flushPdfRow(
        state: StreamTextState,
        mediaBox: FloatArray,
        pageRotate: Int,
        emitBoxes: Boolean,
        out: StringBuilder
    ) {
        val rawBuf = state.rowBuf.toString()
        state.rowBuf.setLength(0)
        val measuredAdvance = state.rowAdvancePts
        state.rowAdvancePts = 0f
        val trimmedStart = rawBuf.trimStart()
        val leadingSpaces = rawBuf.length - trimmedStart.length
        val text = trimmedStart.trimEnd()
        val trailingSpaces = trimmedStart.length - text.length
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
        val trm = state.lineStartTrm
        val fs = state.lineStartFontSize.coerceAtLeast(0.02f)
        val baseLen = hypot(trm[0].toDouble(), trm[1].toDouble()).toFloat()
        val ascLen = hypot(trm[2].toDouble(), trm[3].toDouble()).toFloat()
        val maxTextW = maxOf(mbW, mbH) / baseLen.coerceAtLeast(0.05f)
        val singleSpacePts = ((0.28f * fs) + state.charSpacing + state.wordSpacing).coerceAtLeast(0f) * state.horizScale
        val leadShiftPts = if (leadingSpaces > 0 && measuredAdvance > 0.05f) {
            (leadingSpaces * singleSpacePts).coerceAtMost(measuredAdvance * 0.5f)
        } else {
            0f
        }
        val rawWidthPts = if (measuredAdvance > 0.01f) {
            (measuredAdvance - leadShiftPts - trailingSpaces * singleSpacePts)
                .coerceAtLeast(fs * 0.35f * state.horizScale)
        } else {
            estimateTextWidthEm(text, state.activeFont.isMonospace) * fs * state.horizScale
        }
        val estTextW = rawWidthPts.coerceIn(fs * 0.30f, maxTextW)
        val asc = if (ascLen > 1e-4f) fs * 0.90f else 10.8f
        val desc = if (ascLen > 1e-4f) -fs * 0.25f else -3.0f

        fun toNorm(tx: Float, ty: Float): Pair<Float, Float> {
            val px = trm[0] * tx + trm[2] * ty + trm[4]
            val py = trm[1] * tx + trm[3] * ty + trm[5]
            val u = (px - mediaBox[0]) / mbW
            val v = (mediaBox[3] - py) / mbH
            return applyPageRotateNorm(u, v, pageRotate)
        }

        val (tlX, tlY) = toNorm(leadShiftPts, asc)
        val (trX, trY) = toNorm(leadShiftPts + estTextW, asc)
        val (brX, brY) = toNorm(leadShiftPts + estTextW, desc)
        val (blX, blY) = toNorm(leadShiftPts, desc)

        if (out.isNotEmpty() && !out.endsWith("\n")) out.append('\n')
        out.append(
            NativeBoundsTagCodec.formatNormalizedQuadLine(
                tlX = tlX, tlY = tlY,
                trX = trX, trY = trY,
                brX = brX, brY = brY,
                blX = blX, blY = blY,
                text = text
            )
        ).append('\n')
        state.hasLinePos = false
    }

    private fun interpretContentStream(
        streamBytes: ByteArray,
        fonts: Map<String, PdfFontCodec>,
        formXObjects: Map<String, ParsedFormXObject>,
        mediaBox: FloatArray,
        pageRotate: Int,
        emitBoxes: Boolean,
        out: StringBuilder,
        depth: Int,
        initialCtm: FloatArray = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f)
    ) {
        if (depth > 6 || streamBytes.isEmpty()) return
        val src = String(streamBytes, StandardCharsets.ISO_8859_1)
        val gStateStack = ArrayDeque<GraphicsStateSnapshot>()
        val state = StreamTextState(
            activeFont = fonts.values.firstOrNull() ?: DEFAULT_FONT_CODEC,
            ctm = initialCtm.copyOf()
        )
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
                            pageRotate = pageRotate,
                            emitBoxes = emitBoxes,
                            state = state,
                            out = out,
                            depth = depth,
                            gStateStack = gStateStack
                        )
                        operands.clear()
                    }
                }
            }
        }
        flushPdfRow(state, mediaBox, pageRotate, emitBoxes, out)
    }

    private fun handleOperator(
        op: String,
        operands: List<String>,
        fonts: Map<String, PdfFontCodec>,
        formXObjects: Map<String, ParsedFormXObject>,
        mediaBox: FloatArray,
        pageRotate: Int,
        emitBoxes: Boolean,
        state: StreamTextState,
        out: StringBuilder,
        depth: Int,
        gStateStack: ArrayDeque<GraphicsStateSnapshot>
    ) {
        when (op) {
            "q" -> {
                gStateStack.addLast(
                    GraphicsStateSnapshot(
                        font = state.activeFont,
                        fontSize = state.fontSize,
                        leading = state.leading,
                        charSpacing = state.charSpacing,
                        wordSpacing = state.wordSpacing,
                        horizScale = state.horizScale,
                        ctm = state.ctm.copyOf()
                    )
                )
            }
            "Q" -> {
                if (gStateStack.isNotEmpty()) {
                    val snap = gStateStack.removeLast()
                    state.activeFont = snap.font
                    state.fontSize = snap.fontSize
                    state.leading = snap.leading
                    state.charSpacing = snap.charSpacing
                    state.wordSpacing = snap.wordSpacing
                    state.horizScale = snap.horizScale
                    state.ctm = snap.ctm
                }
            }
            "cm" -> if (operands.size >= 6) {
                val a = operands[operands.size - 6].toFloatOrNull() ?: 1f
                val b = operands[operands.size - 5].toFloatOrNull() ?: 0f
                val c = operands[operands.size - 4].toFloatOrNull() ?: 0f
                val d = operands[operands.size - 3].toFloatOrNull() ?: 1f
                val e = operands[operands.size - 2].toFloatOrNull() ?: 0f
                val f = operands[operands.size - 1].toFloatOrNull() ?: 0f
                state.ctm = mulPdfMatrix(floatArrayOf(a, b, c, d, e, f), state.ctm)
            }
            "BT" -> {
                flushPdfRow(state, mediaBox, pageRotate, emitBoxes, out)
                state.inTextObject = true
                state.hasLastTm = false
                state.tm = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f)
                state.tlm = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f)
                state.hasLinePos = false
            }
            "ET" -> {
                flushPdfRow(state, mediaBox, pageRotate, emitBoxes, out)
                state.inTextObject = false
            }
            "Tf" -> if (operands.size >= 2) {
                val rawFontName = operands[operands.size - 2].removePrefix("/")
                fonts[rawFontName]?.let { state.activeFont = it }
                operands[operands.size - 1].toFloatOrNull()?.takeIf { it > 0.01f }?.let { state.fontSize = it }
            }
            "Tc" -> if (operands.isNotEmpty()) {
                operands.last().toFloatOrNull()?.let { state.charSpacing = it }
            }
            "Tw" -> if (operands.isNotEmpty()) {
                operands.last().toFloatOrNull()?.let { state.wordSpacing = it }
            }
            "Tz" -> if (operands.isNotEmpty()) {
                operands.last().toFloatOrNull()?.let { state.horizScale = (it / 100f).coerceIn(0.1f, 5.0f) }
            }
            "TL" -> if (operands.isNotEmpty()) {
                operands.last().toFloatOrNull()?.let { state.leading = it }
            }
            "T*" -> if (state.inTextObject) {
                flushPdfRow(state, mediaBox, pageRotate, emitBoxes, out)
                val dy = if (abs(state.leading) > 0.01f) -state.leading else -state.fontSize * 1.2f
                state.tlm = mulPdfMatrix(floatArrayOf(1f, 0f, 0f, 1f, 0f, dy), state.tlm)
                state.tm = state.tlm.copyOf()
            }
            "Td", "TD" -> if (state.inTextObject && operands.size >= 2) {
                val dx = operands[operands.size - 2].toFloatOrNull() ?: 0f
                val dy = operands[operands.size - 1].toFloatOrNull() ?: 0f
                if (op == "TD") state.leading = -dy
                val nextTlm = mulPdfMatrix(floatArrayOf(1f, 0f, 0f, 1f, dx, dy), state.tlm)
                if (abs(dy) > 1.2f) {
                    flushPdfRow(state, mediaBox, pageRotate, emitBoxes, out)
                } else if (state.hasLinePos) {
                    val uLen = hypot(state.tlm[0].toDouble(), state.tlm[1].toDouble()).toFloat().coerceAtLeast(1e-4f)
                    val ux = state.tlm[0] / uLen
                    val uy = state.tlm[1] / uLen
                    val effFs = (state.fontSize * uLen).coerceAtLeast(1f)
                    val gapUser = (nextTlm[4] - state.tm[4]) * ux + (nextTlm[5] - state.tm[5]) * uy
                    if (gapUser < -effFs * 0.5f || gapUser > effFs * 1.8f) {
                        flushPdfRow(state, mediaBox, pageRotate, emitBoxes, out)
                    } else {
                        if (gapUser > effFs * 0.16f && state.rowBuf.isNotEmpty() && !state.rowBuf.endsWith(" ")) {
                            state.rowBuf.append(' ')
                        }
                        if (gapUser > 0f) {
                            state.rowAdvancePts += gapUser / uLen
                        }
                    }
                }
                state.tlm = nextTlm
                state.tm = nextTlm.copyOf()
            }
            "Tm" -> if (state.inTextObject && operands.size >= 6) {
                val a = operands[operands.size - 6].toFloatOrNull() ?: 1f
                val b = operands[operands.size - 5].toFloatOrNull() ?: 0f
                val c = operands[operands.size - 4].toFloatOrNull() ?: 0f
                val d = operands[operands.size - 3].toFloatOrNull() ?: 1f
                val newX = operands[operands.size - 2].toFloatOrNull() ?: 0f
                val newY = operands[operands.size - 1].toFloatOrNull() ?: 0f
                val newAngleDeg = (atan2(b.toDouble(), a.toDouble()) * 180.0 / PI).toFloat()
                val uLen = hypot(a.toDouble(), b.toDouble()).toFloat().coerceAtLeast(1e-4f)
                val vLen = hypot(c.toDouble(), d.toDouble()).toFloat().coerceAtLeast(1e-4f)
                if (state.hasLastTm) {
                    val ddx = newX - state.lastTmE
                    val ddy = newY - state.lastTmF
                    val perp = ddx * state.lastTmVx + ddy * state.lastTmVy
                    val prevULen = hypot(state.tm[0].toDouble(), state.tm[1].toDouble()).toFloat().coerceAtLeast(1e-4f)
                    val effFs = (state.fontSize * prevULen).coerceAtLeast(1f)
                    val gapFromPen = (newX - state.tm[4]) * state.lastTmUx + (newY - state.tm[5]) * state.lastTmUy
                    var angleDiff = abs(newAngleDeg - state.lastTmAngleDeg) % 360f
                    if (angleDiff > 180f) angleDiff = 360f - angleDiff
                    if (angleDiff > 2.0f || abs(perp) > 2.0f || gapFromPen < -effFs * 0.5f || gapFromPen > effFs * 1.8f) {
                        flushPdfRow(state, mediaBox, pageRotate, emitBoxes, out)
                    } else {
                        if (gapFromPen > effFs * 0.16f && state.rowBuf.isNotEmpty() && !state.rowBuf.endsWith(" ")) {
                            state.rowBuf.append(' ')
                        }
                        if (state.hasLinePos && gapFromPen > 0f) {
                            state.rowAdvancePts += gapFromPen / prevULen
                        }
                    }
                }
                state.tm = floatArrayOf(a, b, c, d, newX, newY)
                state.tlm = state.tm.copyOf()
                state.lastTmE = newX
                state.lastTmF = newY
                state.lastTmUx = a / uLen
                state.lastTmUy = b / uLen
                state.lastTmVx = c / vLen
                state.lastTmVy = d / vLen
                state.lastTmAngleDeg = newAngleDeg
                state.hasLastTm = true
            }
            "Tj" -> if (operands.isNotEmpty()) {
                val (decoded, advEm) = decodeStringTokenWithAdvance(operands.last(), state.activeFont)
                if (decoded.isNotEmpty()) {
                    captureLineStart(state)
                    state.rowBuf.append(decoded)
                    val advPts = computeTextAdvancePts(decoded, advEm, state)
                    state.rowAdvancePts += advPts
                    advanceTmAlongBaseline(state, advPts)
                }
            }
            "'", "\"" -> if (operands.isNotEmpty()) {
                if (op == "\"" && operands.size >= 3) {
                    operands[operands.size - 3].toFloatOrNull()?.let { state.wordSpacing = it }
                    operands[operands.size - 2].toFloatOrNull()?.let { state.charSpacing = it }
                }
                flushPdfRow(state, mediaBox, pageRotate, emitBoxes, out)
                val dy = if (abs(state.leading) > 0.01f) -state.leading else -state.fontSize * 1.2f
                state.tlm = mulPdfMatrix(floatArrayOf(1f, 0f, 0f, 1f, 0f, dy), state.tlm)
                state.tm = state.tlm.copyOf()
                val (decoded, advEm) = decodeStringTokenWithAdvance(operands.last(), state.activeFont)
                if (decoded.isNotEmpty()) {
                    captureLineStart(state)
                    state.rowBuf.append(decoded)
                    val advPts = computeTextAdvancePts(decoded, advEm, state)
                    state.rowAdvancePts += advPts
                    advanceTmAlongBaseline(state, advPts)
                }
            }
            "TJ" -> if (operands.isNotEmpty()) {
                val arr = operands.last()
                if (arr.startsWith("[") && arr.endsWith("]")) {
                    decodeTjArray(arr.substring(1, arr.length - 1), state, mediaBox, pageRotate, emitBoxes, out)
                }
            }
            "Do" -> if (operands.isNotEmpty()) {
                val xName = operands.last().removePrefix("/")
                val formObj = formXObjects[xName]
                if (formObj != null) {
                    flushPdfRow(state, mediaBox, pageRotate, emitBoxes, out)
                    val formCtm = mulPdfMatrix(formObj.matrix, state.ctm)
                    val mergedFonts = if (formObj.fonts.isEmpty()) fonts else fonts + formObj.fonts
                    val mergedForms = if (formObj.childForms.isEmpty()) formXObjects else formXObjects + formObj.childForms
                    interpretContentStream(
                        formObj.stream, mergedFonts, mergedForms, mediaBox, pageRotate, emitBoxes, out, depth + 1,
                        initialCtm = formCtm
                    )
                }
            }
        }
    }

    private fun decodeTjArray(
        inner: String,
        state: StreamTextState,
        mediaBox: FloatArray,
        pageRotate: Int,
        emitBoxes: Boolean,
        out: StringBuilder
    ) {
        var i = 0
        val len = inner.length
        while (i < len) {
            val ch = inner[i]
            when {
                ch.isWhitespace() -> i++
                ch == '(' -> {
                    val (lit, nextPos) = readLiteralStringToken(inner, i)
                    val (decoded, advEm) = decodeStringTokenWithAdvance(lit, state.activeFont)
                    if (decoded.isNotEmpty()) {
                        captureLineStart(state)
                        state.rowBuf.append(decoded)
                        val advPts = computeTextAdvancePts(decoded, advEm, state)
                        state.rowAdvancePts += advPts
                        advanceTmAlongBaseline(state, advPts)
                    }
                    i = nextPos
                }
                ch == '<' -> {
                    val gt = inner.indexOf('>', i + 1)
                    if (gt < 0) break
                    val (decoded, advEm) = decodeStringTokenWithAdvance(inner.substring(i, gt + 1), state.activeFont)
                    if (decoded.isNotEmpty()) {
                        captureLineStart(state)
                        state.rowBuf.append(decoded)
                        val advPts = computeTextAdvancePts(decoded, advEm, state)
                        state.rowAdvancePts += advPts
                        advanceTmAlongBaseline(state, advPts)
                    }
                    i = gt + 1
                }
                else -> {
                    val start = i
                    while (i < len && !isPdfDelimiterOrSpace(inner[i])) i++
                    val kern = inner.substring(start, i).toFloatOrNull() ?: 0f
                    val deltaPts = (-kern / 1000f) * state.fontSize * state.horizScale
                    if (deltaPts > state.fontSize * 2.2f * state.horizScale && state.rowBuf.isNotEmpty()) {
                        flushPdfRow(state, mediaBox, pageRotate, emitBoxes, out)
                        advanceTmAlongBaseline(state, deltaPts)
                    } else {
                        if (kern < -120f && state.rowBuf.isNotEmpty() && !state.rowBuf.endsWith(" ") && !state.rowBuf.endsWith("\n")) {
                            state.rowBuf.append(' ')
                        }
                        if (state.hasLinePos) {
                            state.rowAdvancePts = (state.rowAdvancePts + deltaPts).coerceAtLeast(0f)
                        }
                        advanceTmAlongBaseline(state, deltaPts)
                    }
                }
            }
        }
    }

    private fun decodeStringTokenWithAdvance(token: String, font: PdfFontCodec): Pair<String, Float> {
        if (token.startsWith("(") && token.endsWith(")") && token.length >= 2) {
            val rawBytes = unescapePdfLiteralToBytes(token.substring(1, token.length - 1))
            return font.decodeLiteralWithAdvance(rawBytes)
        } else if (token.startsWith("<") && token.endsWith(">") && token.length >= 2) {
            return font.decodeHexWithAdvance(token.substring(1, token.length - 1))
        }
        return "" to 0f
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
        return resolveBracketArrayFromTail(after)
    }

    private fun extractBracketArrayAfterRegexKey(parentDict: String, keyRegex: Regex): String? {
        val m = keyRegex.find(parentDict) ?: return null
        val after = parentDict.substring(m.range.last + 1).trimStart()
        return resolveBracketArrayFromTail(after)
    }

    private fun resolveBracketArrayFromTail(after: String): String? {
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
        private val BASE_FONT_NAME_REGEX = Regex("/BaseFont\\s*/([^\\s/<>\\[\\]()]+)")
        private val FIRST_CHAR_REGEX = Regex("/FirstChar\\s+(\\d+)")
        private val CID_DW_REGEX = Regex("/DW\\s+(\\d+(?:\\.\\d+)?)")
        private val CID_W_KEY_REGEX = Regex("/W(?=[\\s\\[])")
        private val PAGE_ROTATE_REGEX = Regex("/Rotate\\s+(-?\\d+)")
        private val DIFF_TOKEN_REGEX = Regex("/[^\\s/<>\\[\\]()]+|-?\\d+")

        private fun isMonospaceFontName(name: String): Boolean {
            if (name.isEmpty()) return false
            val low = name.lowercase(java.util.Locale.ROOT)
            return low.contains("courier") ||
                low.contains("mono") ||
                low.contains("consolas") ||
                low.contains("menlo") ||
                low.contains("inconsolata") ||
                low.contains("fixed") ||
                low.contains("typewriter")
        }

        internal fun isWideCjkCodePoint(cp: Int): Boolean =
            cp in 0x1100..0x115F ||
                cp in 0x2E80..0x303E ||
                cp in 0x3041..0x33FF ||
                cp in 0x3400..0x4DBF ||
                cp in 0x4E00..0x9FFF ||
                cp in 0xA000..0xA4CF ||
                cp in 0xAC00..0xD7AF ||
                cp in 0xF900..0xFAFF ||
                cp in 0xFE10..0xFE6F ||
                cp in 0xFF01..0xFF60 ||
                cp in 0xFFE0..0xFFE6 ||
                cp in 0x20000..0x2FA1F

        internal fun estimateTextWidthEm(text: String, isMonospace: Boolean): Float {
            var widthUnits = 0f
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                val step = Character.charCount(cp)
                widthUnits += when {
                    isWideCjkCodePoint(cp) -> 1.0f
                    isMonospace -> 0.60f
                    step == 1 -> {
                        val ch = text[i]
                        when {
                            ch == ' ' -> 0.28f
                            ch in "ilI1|!.,;:'`jftr()" -> 0.30f
                            ch in "mwMW@%#ШЩЖЮЫФшщжюыф" -> 0.80f
                            ch.isUpperCase() -> 0.65f
                            ch.isDigit() -> 0.56f
                            else -> 0.52f
                        }
                    }
                    else -> 0.85f
                }
                i += step
            }
            return widthUnits
        }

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
