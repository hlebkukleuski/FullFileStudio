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

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.core.security.ZeroCacheReadableSource

class PdfDocumentSession(
    private val pfd: ParcelFileDescriptor,
    private val password: String? = null
) : DocumentSession {
    @Volatile private var isClosed = false
    private val rendererLock = Any()
    private val textExtractLock = Any()
    private var pdfRenderer: PdfRenderer? = null
    @Volatile private var lastErrorMsg: String? = null
    @Volatile private var stateVer = 1L
    @Volatile private var activePageWidth = 1080f
    @Volatile private var activePageHeight = 1528f
    private val matrix = Matrix()
    private val pageTextCache = ConcurrentHashMap<Int, String>()

    // Android 15+ PdfRenderer(pfd) (MediaProvider APEX libpdfclient) detaches/consumes the
    // ParcelFileDescriptor it receives. Duplicate the FD beforehand so ZeroCacheReadableSource
    // and PdfStructureTextExtractor retain an independent valid descriptor for Os.pread().
    private val structurePfd: ParcelFileDescriptor? = try {
        ParcelFileDescriptor.dup(pfd.fileDescriptor)
    } catch (_: Throwable) {
        null
    }
    private val readableSource = ZeroCacheReadableSource(structurePfd ?: pfd)
    override val isCopyRestricted: Boolean = PdfPermissionParser.isCopyRestricted(readableSource)
    private var structureTextExtractor: PdfStructureTextExtractor? = null

    init {
        if (PdfPermissionParser.isDrmProtected(readableSource)) {
            pdfRenderer = null
            lastErrorMsg = PdfPermissionParser.PDF_DRM_ERROR
            stateVer++
        } else try {
            try { Os.lseek(pfd.fileDescriptor, 0L, OsConstants.SEEK_SET) } catch (_: Throwable) {}
            val renderer = if (!password.isNullOrEmpty() && Build.VERSION.SDK_INT >= 35) {
                val params = android.graphics.pdf.LoadParams.Builder().setPassword(password).build()
                PdfRenderer(pfd, params)
            } else {
                PdfRenderer(pfd)
            }
            pdfRenderer = renderer
            if (renderer.pageCount > 0) {
                try {
                    renderer.openPage(0).use { firstPage ->
                        activePageWidth = firstPage.width.toFloat().coerceAtLeast(1f)
                        activePageHeight = firstPage.height.toFloat().coerceAtLeast(1f)
                    }
                } catch (_: Throwable) {}
            }
        } catch (secEx: SecurityException) {
            pdfRenderer = null
            lastErrorMsg = if (Build.VERSION.SDK_INT >= 35) {
                "PASSWORD_REQUIRED: PDF document is password protected."
            } else {
                "UNSUPPORTED_ENCRYPTION: Password-protected PDF decryption requires Android 15 (API 35) or newer."
            }
            stateVer++
        } catch (e: Exception) {
            pdfRenderer = null
            val isEncryptedHeader = checkPdfEncryptionMarker()
            lastErrorMsg = if (isEncryptedHeader) {
                if (Build.VERSION.SDK_INT >= 35) {
                    "PASSWORD_REQUIRED: PDF document is encrypted or password protected."
                } else {
                    "UNSUPPORTED_ENCRYPTION: Password-protected PDF decryption requires Android 15 (API 35) or newer."
                }
            } else {
                "CORRUPTED_PDF: PDF file is corrupted or has an unsupported structure (${e.localizedMessage ?: "I/O Error"})."
            }
            stateVer++
        }
    }

    private fun checkPdfEncryptionMarker(): Boolean {
        return try {
            val probeLen = minOf(readableSource.size, 64 * 1024L).toInt()
            if (probeLen <= 0) return false
            val buf = ByteBuffer.allocateDirect(probeLen)
            val r = readableSource.readAt(maxOf(0L, readableSource.size - probeLen), buf)
            if (r > 0) {
                val arr = ByteArray(r)
                buf.flip()
                buf.get(arr)
                String(arr, StandardCharsets.ISO_8859_1).contains("/Encrypt")
            } else false
        } catch (_: Throwable) {
            false
        }
    }

    override fun getLastError(): String? = lastErrorMsg
    override fun getStateVersion(): Long = stateVer
    override fun getDocumentWidth(): Float = activePageWidth
    override fun getDocumentHeight(): Float = activePageHeight

    override val pageCount: Int
        get() = synchronized(rendererLock) {
            if (isClosed || pdfRenderer == null) 1 else (pdfRenderer?.pageCount ?: 1).coerceAtLeast(1)
        }

    private fun clusterPdfContentBoundsIntoLineRects(rawBounds: List<RectF>): List<RectF> {
        val valid = rawBounds.filter {
            it.width() > 0.5f && it.height() > 0.5f &&
                it.left.isFinite() && it.top.isFinite() && it.right.isFinite() && it.bottom.isFinite()
        }
        if (valid.size <= 1) return valid

        val sorted = valid.sortedWith(compareBy({ (it.centerY() / 4f).roundToInt() }, { it.left }))
        val clustered = ArrayList<RectF>(sorted.size)
        for (b in sorted) {
            val prev = clustered.lastOrNull()
            if (prev != null) {
                val vOverlap = minOf(prev.bottom, b.bottom) - maxOf(prev.top, b.top)
                val minH = minOf(prev.height(), b.height()).coerceAtLeast(1f)
                val hGap = b.left - prev.right
                val maxMergeGap = maxOf(prev.height(), b.height()) * 1.85f
                if (vOverlap >= minH * 0.42f && hGap >= -minH && hGap <= maxMergeGap) {
                    clustered[clustered.lastIndex] = RectF(
                        minOf(prev.left, b.left),
                        minOf(prev.top, b.top),
                        maxOf(prev.right, b.right),
                        maxOf(prev.bottom, b.bottom)
                    )
                    continue
                }
            }
            clustered.add(RectF(b))
        }
        return clustered
    }

    private fun distributeParagraphAcrossLineRects(paragraph: String, lineRects: List<RectF>): List<Pair<RectF, String>> {
        if (lineRects.isEmpty()) return emptyList()
        if (lineRects.size == 1) return listOf(lineRects[0] to paragraph)

        val words = paragraph.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        if (words.size < lineRects.size) {
            val totalChars = paragraph.length
            val out = ArrayList<Pair<RectF, String>>(lineRects.size)
            val totalW = lineRects.sumOf { it.width().toDouble() }.toFloat().coerceAtLeast(1f)
            var curPos = 0
            for (i in lineRects.indices) {
                if (curPos >= totalChars) break
                val endPos = if (i == lineRects.lastIndex) {
                    totalChars
                } else {
                    val share = ((lineRects[i].width() / totalW) * totalChars).roundToInt().coerceAtLeast(1)
                    (curPos + share).coerceIn(curPos + 1, totalChars)
                }
                val sub = paragraph.substring(curPos, endPos).trim()
                if (sub.isNotEmpty()) out.add(lineRects[i] to sub)
                curPos = endPos
            }
            return out
        }

        val totalWidth = lineRects.sumOf { it.width().toDouble() }.toFloat().coerceAtLeast(1f)
        val totalChars = words.sumOf { it.length + 1 }.coerceAtLeast(1)
        val out = ArrayList<Pair<RectF, String>>(lineRects.size)
        var wordIdx = 0

        for (rIdx in lineRects.indices) {
            if (wordIdx >= words.size) break
            val rect = lineRects[rIdx]
            if (rIdx == lineRects.lastIndex) {
                val rem = words.subList(wordIdx, words.size).joinToString(" ")
                if (rem.isNotEmpty()) out.add(rect to rem)
                break
            }
            val targetCharsForRect = ((rect.width() / totalWidth) * totalChars).roundToInt().coerceAtLeast(1)
            val sb = StringBuilder()
            val remainingRects = lineRects.size - rIdx - 1
            while (wordIdx < words.size - remainingRects) {
                val w = words[wordIdx]
                val nextLen = if (sb.isEmpty()) w.length else sb.length + 1 + w.length
                if (sb.isNotEmpty() && nextLen > targetCharsForRect && abs(nextLen - targetCharsForRect) > abs(sb.length - targetCharsForRect)) {
                    break
                }
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(w)
                wordIdx++
            }
            if (sb.isEmpty() && wordIdx < words.size) {
                sb.append(words[wordIdx++])
            }
            val lineStr = sb.toString().trim()
            if (lineStr.isNotEmpty()) {
                out.add(rect to lineStr)
            }
        }
        return out
    }

    private fun extractNativePdfPageTextAndroid15(cleanIdx: Int): String? {
        if (Build.VERSION.SDK_INT < 35) return null
        synchronized(rendererLock) {
            if (isClosed) return null
            val renderer = pdfRenderer ?: return null
            if (cleanIdx !in 0 until renderer.pageCount) return null
            return try {
                renderer.openPage(cleanIdx).use { page ->
                    val pageW = page.width.toFloat().coerceAtLeast(1f)
                    val pageH = page.height.toFloat().coerceAtLeast(1f)
                    activePageWidth = pageW
                    activePageHeight = pageH

                    val getTextContentsMethod = page.javaClass.getMethod("getTextContents")
                    val contentsList = getTextContentsMethod.invoke(page) as? List<*> ?: return@use null
                    if (contentsList.isEmpty()) return@use null

                    val sb = StringBuilder()
                    var lazyStructureAll: List<NativeBoundsTagCodec.ParsedTag>? = null
                    fun getStructureParsedLines(): List<NativeBoundsTagCodec.ParsedTag> {
                        lazyStructureAll?.let { return it }
                        val parsed = try {
                            synchronized(textExtractLock) {
                                val extractor = structureTextExtractor ?: PdfStructureTextExtractor(readableSource).also {
                                    structureTextExtractor = it
                                }
                                extractor.extractPageTextWithBoxes(cleanIdx)
                                    .lineSequence()
                                    .mapNotNull { NativeBoundsTagCodec.parseLine(it) }
                                    .toList()
                            }
                        } catch (_: Throwable) {
                            emptyList()
                        }
                        lazyStructureAll = parsed
                        return parsed
                    }
                    fun getStructureRotatedQuads(): List<NativeBoundsTagCodec.ParsedTag> =
                        getStructureParsedLines().filter { !it.isAxisAligned }

                    // Android 15+ PdfRenderer.getTextContents() (PDFium) frequently returns empty
                    // getBounds() lists or stepped per-glyph axis-aligned RectF bounds for rotated
                    // runs, which breaks horizontal row clustering or strips all coordinates.
                    // Whenever bounds are missing or rotated/mismatched, prefer exact CTM×Tm quads
                    // from PdfStructureTextExtractor when it covers the page text faithfully.
                    var pageHasMissingBounds = false
                    var pageHasRotatedOrMismatchedBounds = false
                    var totalNativeNonWsChars = 0
                    for (item in contentsList) {
                        if (item == null) continue
                        val itemClass = item.javaClass
                        val rawText = (itemClass.getMethod("getText").invoke(item) as? String)?.trim() ?: continue
                        if (rawText.isEmpty()) continue
                        totalNativeNonWsChars += rawText.count { !it.isWhitespace() }
                        @Suppress("UNCHECKED_CAST")
                        val rawBoundsList = try {
                            itemClass.getMethod("getBounds").invoke(item) as? List<RectF>
                        } catch (_: Throwable) {
                            null
                        }
                        val lines = rawText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                        if (rawBoundsList.isNullOrEmpty()) {
                            pageHasMissingBounds = true
                        } else {
                            val hasTallOrStepped = rawBoundsList.any { it.height() > it.width() * 1.45f }
                            val clustered = clusterPdfContentBoundsIntoLineRects(rawBoundsList)
                            if (hasTallOrStepped || (lines.size >= 2 && clustered.size != lines.size && rawBoundsList.size != lines.size)) {
                                pageHasRotatedOrMismatchedBounds = true
                            }
                        }
                    }

                    if ((pageHasMissingBounds || pageHasRotatedOrMismatchedBounds) && totalNativeNonWsChars > 0) {
                        val structureLines = getStructureParsedLines()
                        val hasAnyRotatedQuad = structureLines.any { !it.isAxisAligned }
                        val structureNonWsChars = structureLines.sumOf { t -> t.text.count { !it.isWhitespace() } }
                        val structureCoversPage = structureLines.isNotEmpty() &&
                            structureNonWsChars * 100 >= totalNativeNonWsChars * 75
                        if (structureCoversPage && (pageHasMissingBounds || hasAnyRotatedQuad)) {
                            val structSb = StringBuilder()
                            for (tag in structureLines) {
                                structSb.append(
                                    NativeBoundsTagCodec.formatNormalizedQuadLine(
                                        tlX = tag.tlX, tlY = tag.tlY,
                                        trX = tag.trX, trY = tag.trY,
                                        brX = tag.brX, brY = tag.brY,
                                        blX = tag.blX, blY = tag.blY,
                                        text = tag.text
                                    )
                                ).append('\n')
                            }
                            val result = structSb.toString().trim()
                            if (result.isNotEmpty()) return@use result
                        }
                    }

                    fun appendNormalizedBoxLine(rect: RectF, text: String, sourceBounds: List<RectF>? = null) {
                        val cleanText = text.trim()
                        if (cleanText.isEmpty()) return
                        val lNorm = (rect.left / pageW).coerceIn(0f, 0.99f)
                        val tNorm = (rect.top / pageH).coerceIn(0f, 0.99f)
                        val rNorm = (rect.right / pageW).coerceIn(lNorm + 0.005f, 1f)
                        val bNorm = (rect.bottom / pageH).coerceIn(tNorm + 0.005f, 1f)

                        // Detect rotated runs (tall narrow rect or diagonal multi-rect progression) and
                        // cross-reference exact CTM×Tm quads from PdfStructureTextExtractor when available.
                        val isTallNarrow = rect.height() > rect.width() * 1.65f && cleanText.length >= 3
                        val isMultiBoundsRotated = if (sourceBounds != null && sourceBounds.size >= 2) {
                            val dx = sourceBounds.last().centerX() - sourceBounds.first().centerX()
                            val dy = sourceBounds.last().centerY() - sourceBounds.first().centerY()
                            kotlin.math.hypot(dx.toDouble(), dy.toDouble()) > 8.0 &&
                                kotlin.math.abs(dy) > kotlin.math.abs(dx) * 0.28f
                        } else {
                            false
                        }

                        if (isTallNarrow || isMultiBoundsRotated) {
                            val rCx = (lNorm + rNorm) * 0.5f
                            val rCy = (tNorm + bNorm) * 0.5f
                            val matchedQuad = getStructureRotatedQuads().minByOrNull { q ->
                                val qCx = (q.tlX + q.trX + q.brX + q.blX) * 0.25f
                                val qCy = (q.tlY + q.trY + q.brY + q.blY) * 0.25f
                                val textScore = if (q.text.equals(cleanText, ignoreCase = true) ||
                                    q.text.contains(cleanText, ignoreCase = true) ||
                                    cleanText.contains(q.text, ignoreCase = true)
                                ) 0f else 2f
                                textScore + kotlin.math.hypot((qCx - rCx).toDouble(), (qCy - rCy).toDouble()).toFloat()
                            }?.takeIf { q ->
                                val qCx = (q.tlX + q.trX + q.brX + q.blX) * 0.25f
                                val qCy = (q.tlY + q.trY + q.brY + q.blY) * 0.25f
                                val near = kotlin.math.hypot((qCx - rCx).toDouble(), (qCy - rCy).toDouble()) <= 0.16
                                val textMatches = q.text.equals(cleanText, ignoreCase = true) ||
                                    q.text.contains(cleanText, ignoreCase = true) ||
                                    cleanText.contains(q.text, ignoreCase = true)
                                near && textMatches
                            }

                            if (matchedQuad != null) {
                                sb.append(
                                    NativeBoundsTagCodec.formatNormalizedQuadLine(
                                        tlX = matchedQuad.tlX, tlY = matchedQuad.tlY,
                                        trX = matchedQuad.trX, trY = matchedQuad.trY,
                                        brX = matchedQuad.brX, brY = matchedQuad.brY,
                                        blX = matchedQuad.blX, blY = matchedQuad.blY,
                                        text = cleanText
                                    )
                                ).append('\n')
                                return
                            }

                            if (isMultiBoundsRotated && sourceBounds != null && sourceBounds.size >= 2) {
                                val f = sourceBounds.first()
                                val l = sourceBounds.last()
                                val dx = l.centerX() - f.centerX()
                                val dy = l.centerY() - f.centerY()
                                val len = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
                                val ux = dx / len
                                val uy = dy / len
                                val vx = -uy
                                val vy = ux
                                // Project each glyph/word rect onto the perpendicular line-height axis
                                // instead of min(w, h) so ±90° per-glyph runs (where width is font height
                                // and height is narrow glyph advance) retain full line thickness.
                                val axisNorm = (kotlin.math.abs(ux) + kotlin.math.abs(uy)).coerceAtLeast(1f)
                                val axisNormSq = axisNorm * axisNorm
                                val halfH = (sourceBounds.map { b ->
                                    (kotlin.math.abs(uy) * b.width() + kotlin.math.abs(ux) * b.height()) / axisNormSq
                                }.average().toFloat() * 0.5f).coerceAtLeast(4f)
                                val halfAlongF = ((kotlin.math.abs(ux) * f.width() + kotlin.math.abs(uy) * f.height()) / axisNormSq * 0.5f)
                                    .coerceAtLeast(2f)
                                val halfAlongL = ((kotlin.math.abs(ux) * l.width() + kotlin.math.abs(uy) * l.height()) / axisNormSq * 0.5f)
                                    .coerceAtLeast(2f)
                                val startX = f.centerX() - ux * halfAlongF
                                val startY = f.centerY() - uy * halfAlongF
                                val endX = l.centerX() + ux * halfAlongL
                                val endY = l.centerY() + uy * halfAlongL
                                sb.append(
                                    NativeBoundsTagCodec.formatNormalizedQuadLine(
                                        tlX = (startX - vx * halfH) / pageW, tlY = (startY - vy * halfH) / pageH,
                                        trX = (endX - vx * halfH) / pageW, trY = (endY - vy * halfH) / pageH,
                                        brX = (endX + vx * halfH) / pageW, brY = (endY + vy * halfH) / pageH,
                                        blX = (startX + vx * halfH) / pageW, blY = (startY + vy * halfH) / pageH,
                                        text = cleanText
                                    )
                                ).append('\n')
                                return
                            }

                            if (isTallNarrow) {
                                // Standard vertical Y-axis orientation (-90° bottom-to-top) fallback when structure stream is unavailable
                                sb.append(
                                    NativeBoundsTagCodec.formatNormalizedQuadLine(
                                        tlX = lNorm, tlY = bNorm,
                                        trX = lNorm, trY = tNorm,
                                        brX = rNorm, brY = tNorm,
                                        blX = rNorm, blY = bNorm,
                                        text = cleanText
                                    )
                                ).append('\n')
                                return
                            }
                        }

                        sb.append(
                            String.format(
                                Locale.US,
                                "[PDF_BOX:%.4f,%.4f,%.4f,%.4f]%s\n",
                                lNorm, tNorm, rNorm, bNorm, cleanText
                            )
                        )
                    }

                    for (item in contentsList) {
                        if (item == null) continue
                        val itemClass = item.javaClass
                        val rawText = (itemClass.getMethod("getText").invoke(item) as? String)?.trim() ?: continue
                        if (rawText.isEmpty()) continue
                        @Suppress("UNCHECKED_CAST")
                        val rawBoundsList = try {
                            itemClass.getMethod("getBounds").invoke(item) as? List<RectF>
                        } catch (_: Throwable) {
                            null
                        }

                        val lines = rawText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                        val lineRects = if (!rawBoundsList.isNullOrEmpty()) {
                            clusterPdfContentBoundsIntoLineRects(rawBoundsList)
                        } else emptyList()

                        val mergedVisualRows = ArrayList<RectF>()
                        for (lr in lineRects) {
                            val prev = mergedVisualRows.lastOrNull()
                            if (prev != null) {
                                val vOverlap = minOf(prev.bottom, lr.bottom) - maxOf(prev.top, lr.top)
                                val minH = minOf(prev.height(), lr.height()).coerceAtLeast(1f)
                                if (vOverlap >= minH * 0.45f) {
                                    mergedVisualRows[mergedVisualRows.lastIndex] = RectF(
                                        minOf(prev.left, lr.left),
                                        minOf(prev.top, lr.top),
                                        maxOf(prev.right, lr.right),
                                        maxOf(prev.bottom, lr.bottom)
                                    )
                                    continue
                                }
                            }
                            mergedVisualRows.add(RectF(lr))
                        }

                        val isCollinearRotatedSingleLine = if (lines.size == 1 && !rawBoundsList.isNullOrEmpty() && rawBoundsList.size >= 2) {
                            val firstB = rawBoundsList.first()
                            val lastB = rawBoundsList.last()
                            val ddx = lastB.centerX() - firstB.centerX()
                            val ddy = lastB.centerY() - firstB.centerY()
                            val span = kotlin.math.hypot(ddx.toDouble(), ddy.toDouble()).toFloat()
                            if (span > 12f && kotlin.math.abs(ddy) > kotlin.math.abs(ddx) * 0.28f) {
                                val ux = ddx / span
                                val uy = ddy / span
                                val axisNorm = (kotlin.math.abs(ux) + kotlin.math.abs(uy)).coerceAtLeast(1f)
                                val axisNormSq = axisNorm * axisNorm
                                var avgW = 0f
                                var avgH = 0f
                                var avgPerp = 0f
                                for (b in rawBoundsList) {
                                    avgW += b.width()
                                    avgH += b.height()
                                    avgPerp += (kotlin.math.abs(uy) * b.width() + kotlin.math.abs(ux) * b.height()) / axisNormSq
                                }
                                avgW /= rawBoundsList.size
                                avgH /= rawBoundsList.size
                                avgPerp = (avgPerp / rawBoundsList.size).coerceAtLeast(6f)
                                val isNearVerticalDownward = ddy > 0f &&
                                    kotlin.math.abs(ddx) <= kotlin.math.abs(ddy) * 0.18f
                                val charsPerRect = lines[0].length.toFloat() / rawBoundsList.size.toFloat()
                                val isPerGlyphRun = charsPerRect <= 1.65f
                                val looksLikeWrappedHorizontalColumn = isNearVerticalDownward &&
                                    avgW > avgH * 1.05f &&
                                    !isPerGlyphRun
                                // Per-glyph ±90° vertical runs (e.g. "ILLICIT") have font height as width
                                // and narrow glyph advance as height, so avgW / avgH can exceed 2.2.
                                val maxAspect = if (isPerGlyphRun) 5.0f else 2.2f
                                var monotonicAndCollinear = !looksLikeWrappedHorizontalColumn && avgW <= avgH * maxAspect
                                var prevProj = -Float.MAX_VALUE
                                for (b in rawBoundsList) {
                                    val px = b.centerX() - firstB.centerX()
                                    val py = b.centerY() - firstB.centerY()
                                    val proj = px * ux + py * uy
                                    val perp = kotlin.math.abs(-px * uy + py * ux)
                                    if (proj < prevProj - avgPerp * 0.4f || perp > avgPerp * 0.75f) {
                                        monotonicAndCollinear = false
                                        break
                                    }
                                    prevProj = proj
                                }
                                monotonicAndCollinear
                            } else {
                                false
                            }
                        } else {
                            false
                        }

                        when {
                            isCollinearRotatedSingleLine && rawBoundsList != null -> {
                                var minL = Float.MAX_VALUE; var minT = Float.MAX_VALUE
                                var maxR = -Float.MAX_VALUE; var maxB = -Float.MAX_VALUE
                                for (b in rawBoundsList) {
                                    if (b.left < minL) minL = b.left
                                    if (b.top < minT) minT = b.top
                                    if (b.right > maxR) maxR = b.right
                                    if (b.bottom > maxB) maxB = b.bottom
                                }
                                appendNormalizedBoxLine(RectF(minL, minT, maxR, maxB), lines[0], sourceBounds = rawBoundsList)
                            }
                            !rawBoundsList.isNullOrEmpty() && rawBoundsList.size == lines.size -> {
                                for (i in lines.indices) appendNormalizedBoxLine(rawBoundsList[i], lines[i])
                            }
                            lineRects.size == lines.size && lines.isNotEmpty() -> {
                                for (i in lines.indices) appendNormalizedBoxLine(lineRects[i], lines[i])
                            }
                            mergedVisualRows.size == lines.size && lines.isNotEmpty() -> {
                                for (i in lines.indices) appendNormalizedBoxLine(mergedVisualRows[i], lines[i])
                            }
                            lines.size == 1 && lineRects.size > 1 -> {
                                for ((r, t) in distributeParagraphAcrossLineRects(lines[0], lineRects)) {
                                    appendNormalizedBoxLine(r, t)
                                }
                            }
                            lineRects.isNotEmpty() && lines.isNotEmpty() -> {
                                var minL = Float.MAX_VALUE
                                var minT = Float.MAX_VALUE
                                var maxR = -Float.MAX_VALUE
                                var maxB = -Float.MAX_VALUE
                                for (b in lineRects) {
                                    if (b.left < minL) minL = b.left
                                    if (b.top < minT) minT = b.top
                                    if (b.right > maxR) maxR = b.right
                                    if (b.bottom > maxB) maxB = b.bottom
                                }
                                if (maxR > minL && maxB > minT) {
                                    val maxCharsInBlock = lines.maxOf { it.length }.coerceAtLeast(1)
                                    val stepH = (maxB - minT) / lines.size.coerceAtLeast(1)
                                    for ((i, lineStr) in lines.withIndex()) {
                                        val lt = minT + i * stepH
                                        val lb = lt + stepH
                                        val widthFraction = (lineStr.length.toFloat() / maxCharsInBlock.toFloat()).coerceIn(0.18f, 1.0f)
                                        val lr = minL + (maxR - minL) * widthFraction
                                        appendNormalizedBoxLine(RectF(minL, lt, lr, lb), lineStr)
                                    }
                                } else {
                                    sb.append(rawText).append('\n')
                                }
                            }
                            else -> sb.append(rawText).append('\n')
                        }
                    }
                    sb.toString().trim().takeIf { it.isNotEmpty() }
                }
            } catch (_: Throwable) {
                null
            }
        }
    }

    override fun getPageText(pageIndex: Int): String {
        if (isClosed || pdfRenderer == null || lastErrorMsg != null || isCopyRestricted) return ""
        val total = pageCount
        if (pageIndex == -1) {
            val cap = minOf(total, 60)
            val sb = StringBuilder()
            for (i in 0 until cap) {
                if (isClosed) break
                val t = getPageText(i)
                if (t.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append("\n\n")
                    sb.append(t)
                }
            }
            return sb.toString()
        }
        val cleanIdx = (pageIndex and PAGE_INDEX_MASK).coerceIn(0, (total - 1).coerceAtLeast(0))
        pageTextCache[cleanIdx]?.let { return it }

        val nativeExtracted = extractNativePdfPageTextAndroid15(cleanIdx)
        if (!nativeExtracted.isNullOrBlank()) {
            if (pageTextCache.size > 256) pageTextCache.clear()
            pageTextCache[cleanIdx] = nativeExtracted
            return nativeExtracted
        }

        synchronized(textExtractLock) {
            if (isClosed) return ""
            pageTextCache[cleanIdx]?.let { return it }
            val extractor = structureTextExtractor ?: PdfStructureTextExtractor(readableSource).also {
                structureTextExtractor = it
            }
            val extracted = extractor.extractPageTextWithBoxes(cleanIdx)
            if (pageTextCache.size > 256) pageTextCache.clear()
            pageTextCache[cleanIdx] = extracted
            return extracted
        }
    }

    override fun getPageAspectRatio(pageIndex: Int): Float {
        synchronized(rendererLock) {
            val renderer = pdfRenderer ?: return 0.707f
            if (isClosed || renderer.pageCount <= 0) return 0.707f
            val cleanIdx = (pageIndex and PAGE_INDEX_MASK).coerceIn(0, (renderer.pageCount - 1).coerceAtLeast(0))
            return try {
                renderer.openPage(cleanIdx).use { page ->
                    page.width.toFloat() / page.height.toFloat().coerceAtLeast(1f)
                }
            } catch (_: Exception) {
                0.707f
            }
        }
    }

    override fun renderTile(pageIndex: Int, tileX: Int, tileY: Int, zoomPermille: Int, bitmap: Bitmap) {
        renderPdfRegionInternal(
            pageIndex = pageIndex,
            tileCenterX = tileX,
            tileCenterY = tileY,
            refWidth = bitmap.width.toFloat(),
            refHeight = bitmap.height.toFloat(),
            zoomPermille = zoomPermille,
            bitmap = bitmap
        )
    }

    override fun renderRegionTile(
        pageIndex: Int,
        tileCenterX: Int,
        tileCenterY: Int,
        referenceWidth: Int,
        referenceHeight: Int,
        zoomPermille: Int,
        tileBitmap: Bitmap
    ) {
        renderPdfRegionInternal(
            pageIndex = pageIndex,
            tileCenterX = tileCenterX,
            tileCenterY = tileCenterY,
            refWidth = referenceWidth.toFloat(),
            refHeight = referenceHeight.toFloat(),
            zoomPermille = zoomPermille,
            bitmap = tileBitmap
        )
    }

    private fun renderPdfRegionInternal(
        pageIndex: Int,
        tileCenterX: Int,
        tileCenterY: Int,
        refWidth: Float,
        refHeight: Float,
        zoomPermille: Int,
        bitmap: Bitmap
    ) {
        if (isClosed) return
        bitmap.eraseColor(Color.TRANSPARENT)

        synchronized(rendererLock) {
            if (isClosed) return
            val renderer = pdfRenderer ?: return
            val count = renderer.pageCount
            if (count <= 0) return
            val cleanIdx = (pageIndex and PAGE_INDEX_MASK).coerceIn(0, count - 1)

            try {
                renderer.openPage(cleanIdx).use { page ->
                    activePageWidth = page.width.toFloat().coerceAtLeast(1f)
                    activePageHeight = page.height.toFloat().coerceAtLeast(1f)

                    matrix.reset()
                    val zoom = (zoomPermille / 1000f).coerceIn(0.5f, 8.0f)
                    val baseScale = minOf(
                        refWidth.coerceAtLeast(1f) / page.width,
                        refHeight.coerceAtLeast(1f) / page.height
                    )
                    val totalScale = baseScale * zoom

                    val scaledWidth = page.width * totalScale
                    val scaledHeight = page.height * totalScale

                    val dx = (bitmap.width - scaledWidth) / 2f - tileCenterX.toFloat()
                    val dy = (bitmap.height - scaledHeight) / 2f - tileCenterY.toFloat()

                    val visLeft = maxOf(0f, dx).toInt()
                    val visTop = maxOf(0f, dy).toInt()
                    val visRight = minOf(bitmap.width.toFloat(), dx + scaledWidth).roundToInt()
                    val visBottom = minOf(bitmap.height.toFloat(), dy + scaledHeight).roundToInt()

                    if (visRight > visLeft && visBottom > visTop) {
                        val canvas = Canvas(bitmap)
                        val pageCardPaint = Paint().apply {
                            color = Color.WHITE
                            style = Paint.Style.FILL
                        }
                        canvas.drawRect(
                            visLeft.toFloat(),
                            visTop.toFloat(),
                            visRight.toFloat(),
                            visBottom.toFloat(),
                            pageCardPaint
                        )

                        matrix.postScale(totalScale, totalScale)
                        matrix.postTranslate(dx, dy)
                        val clipRect = Rect(visLeft, visTop, visRight, visBottom)
                        page.render(bitmap, clipRect, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    }
                }
            } catch (e: Exception) {
                lastErrorMsg = "PDF page render error ${cleanIdx + 1}: ${e.localizedMessage}"
                stateVer++
            }
        }
    }

    override fun search(query: String, startPage: Int): Long {
        if (query.isBlank() || isClosed || pdfRenderer == null) return -1L
        val total = pageCount
        val start = startPage.coerceIn(0, (total - 1).coerceAtLeast(0))
        for (i in start until total) {
            if (isClosed) return -1L
            if (NativeBoundsTagCodec.stripMarkers(getPageText(i)).contains(query, ignoreCase = true)) return i.toLong()
        }
        for (i in 0 until start) {
            if (isClosed) return -1L
            if (NativeBoundsTagCodec.stripMarkers(getPageText(i)).contains(query, ignoreCase = true)) return i.toLong()
        }
        return -1L
    }

    override fun close() {
        if (isClosed) return
        isClosed = true
        synchronized(rendererLock) {
            try { pdfRenderer?.close() } catch (_: Exception) {}
            pdfRenderer = null
        }
        synchronized(textExtractLock) {
            structureTextExtractor = null
            pageTextCache.clear()
        }
        try { readableSource.close() } catch (_: Exception) {}
        try { structurePfd?.close() } catch (_: Exception) {}
        try { pfd.close() } catch (_: Exception) {}
    }
}
