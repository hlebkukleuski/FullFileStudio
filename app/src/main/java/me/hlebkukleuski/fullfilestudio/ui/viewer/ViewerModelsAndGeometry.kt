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

package me.hlebkukleuski.fullfilestudio.ui.viewer

import android.graphics.Rect
import android.graphics.RectF
import android.view.inputmethod.EditorInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import me.hlebkukleuski.fullfilestudio.ocr.OcrQuad
import me.hlebkukleuski.fullfilestudio.ocr.OcrResultPayload

internal const val BASE_REFLOW_FONT_SIZE_SP = 17f
internal const val MAX_SEARCH_MATCHES = 200

/**
 * Intercepts the Android InputMethod `EditorInfo` and injects
 * `IME_FLAG_NO_EXTRACT_UI` + `IME_FLAG_NO_FULLSCREEN` so the soft keyboard
 * never expands into an opaque fullscreen white box when the device is in landscape mode.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DisableFullscreenImeWrapper(content: @Composable () -> Unit) {
    InterceptPlatformTextInput(
        interceptor = { request, nextHandler ->
            val nonFullscreenRequest = EditorInfo().let {
                PlatformTextInputMethodRequest { outAttrs ->
                    val ic = request.createInputConnection(outAttrs)
                    outAttrs.imeOptions = outAttrs.imeOptions or
                            EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                            EditorInfo.IME_FLAG_NO_FULLSCREEN
                    ic
                }
            }
            nextHandler.startInputMethod(nonFullscreenRequest)
        },
        content = content
    )
}

@Immutable
internal data class TileRenderRequest(
    val page: Int,
    val tileX: Int,
    val tileY: Int,
    val zoomPermille: Int,
    val is3D: Boolean,
    val isLightTheme: Boolean,
    val localeOrdinal: Int,
    val slideAnimationStep: Int = 0,
    val illustrationOnlyIndex: Int = -1,
    val yawDeg: Float = 0f,
    val pitchDeg: Float = 0f,
    val panX: Float = 0f,
    val panY: Float = 0f,
    val isOrtho2d: Boolean = false,
    val modelColorOverride: Int = 0,
    val stateTrigger: Int = 0,
    val bufferWidth: Int = 1080,
    val bufferHeight: Int = 1920,
    val animTimeMs: Int = -1,
    val animClip: Int = 0
)

@Immutable
internal data class SearchMatchItem(
    val pageIndex: Int,
    val occurrenceIndexOnPage: Int,
    val charStartInPage: Int,
    val charEndExclusiveInPage: Int,
    val contextPrefix: String,
    val matchedText: String,
    val contextSuffix: String,
    val sheetIndex: Int = -1,
    val cellRow: Int = -1,
    val cellCol: Int = -1,
    val customBadge: String? = null
)

@Immutable
internal data class TableRowLayoutMeta(
    val charStart: Int,
    val charEndExclusive: Int,
    val isHeaderRow: Boolean,
    val separatorOffsets: List<Int>
)

@Immutable
internal data class OcrCacheEntry(
    val lines: List<RecognizedLineUi>,
    val chars: List<RecognizedCharUi>,
    val fullText: String,
    val includesRasterOcr: Boolean
)

@Immutable
internal data class ImageAnchorMeta(
    val charOffsetInCleanText: Int,
    val imageIndex: Int
)

@Immutable
internal data class StructuredReflowDocument(
    val annotatedText: AnnotatedString,
    val cleanText: String,
    val tableRows: List<TableRowLayoutMeta>,
    val imageAnchors: List<ImageAnchorMeta>
)

@Immutable
internal data class RecognizedLineUi(
    val text: String,
    val rect: Rect,
    val normRect: RectF = RectF(),
    val quad: OcrQuad = OcrQuad.fromRect(rect),
    val normQuad: OcrQuad = OcrQuad.fromRectF(normRect),
    val isRtl: Boolean = false
)

@Immutable
internal data class RecognizedCharUi(
    val text: String,
    val lineIndex: Int,
    val rect: RectF,
    val normRect: RectF = RectF(),
    val quad: OcrQuad = OcrQuad.fromRectF(rect),
    val normQuad: OcrQuad = OcrQuad.fromRectF(normRect),
    val isRtl: Boolean = false
) {
    val char: Char get() = text.firstOrNull() ?: ' '
}

internal fun computeDocumentPageBoundsOnBuffer(
    bufWidth: Float,
    bufHeight: Float,
    docWidth: Float,
    docHeight: Float,
    zoomPermille: Int,
    tileX: Int,
    tileY: Int,
    isHexLayout: Boolean,
    hexLineCount: Int = 1
): RectF {
    val safeBufW = bufWidth.coerceAtLeast(1f)
    val safeBufH = bufHeight.coerceAtLeast(1f)
    val zoom = (zoomPermille / 1000f).coerceIn(0.25f, 10.0f)

    if (isHexLayout) {
        val tableVirtualWidth = 80f * 14.2f + 56f
        val fitScale = (safeBufW / tableVirtualWidth).coerceIn(0.55f, 2.2f)
        val effectiveScale = fitScale * zoom
        val lineHeight = 32f * effectiveScale
        val headerHeight = 76f * effectiveScale
        val padLeft = 24f * effectiveScale
        val charW = 13.8f * effectiveScale
        val tableContentWidth = 78f * charW + padLeft * 2f
        val totalTableW = max(safeBufW, tableContentWidth)
        val safeRows = hexLineCount.coerceIn(1, 64)
        val totalTableH = headerHeight + safeRows * lineHeight + 16f * effectiveScale
        val maxEffX = (totalTableW - safeBufW).coerceAtLeast(0f)
        val maxEffY = (totalTableH - safeBufH).coerceAtLeast(0f)
        val effX = tileX.toFloat().coerceIn(0f, maxEffX)
        val effY = tileY.toFloat().coerceIn(0f, maxEffY)
        val baseCenterX = if (tableContentWidth < safeBufW) (safeBufW - tableContentWidth) / 2f else 0f
        val drawOriginX = baseCenterX - effX
        return RectF(
            drawOriginX,
            -effY,
            drawOriginX + totalTableW.coerceAtLeast(1f),
            -effY + totalTableH.coerceAtLeast(1f)
        )
    }

    val effDocW = if (docWidth > 0f) docWidth else safeBufW
    val effDocH = if (docHeight > 0f) docHeight else safeBufH
    val baseScale = minOf(safeBufW / effDocW, safeBufH / effDocH).coerceAtLeast(0.01f)
    val totalScale = baseScale * zoom
    val pageW = (effDocW * totalScale).coerceAtLeast(1f)
    val pageH = (effDocH * totalScale).coerceAtLeast(1f)
    val pageOriginX = (safeBufW - pageW) / 2f - tileX.toFloat()
    val pageOriginY = (safeBufH - pageH) / 2f - tileY.toFloat()
    return RectF(pageOriginX, pageOriginY, pageOriginX + pageW, pageOriginY + pageH)
}

internal fun normalizeRectToPage(
    bmpRect: RectF,
    pageBounds: RectF
): RectF {
    val pw = pageBounds.width().coerceAtLeast(1f)
    val ph = pageBounds.height().coerceAtLeast(1f)
    return RectF(
        (bmpRect.left - pageBounds.left) / pw,
        (bmpRect.top - pageBounds.top) / ph,
        (bmpRect.right - pageBounds.left) / pw,
        (bmpRect.bottom - pageBounds.top) / ph
    )
}

internal fun projectNormRectToScreen(
    normRect: RectF,
    livePageBoundsBuf: RectF,
    screenScaleX: Float,
    screenScaleY: Float,
    screenOffsetX: Float = 0f,
    screenOffsetY: Float = 0f
): RectF {
    val pw = livePageBoundsBuf.width()
    val ph = livePageBoundsBuf.height()
    return RectF(
        screenOffsetX + (livePageBoundsBuf.left + normRect.left * pw) * screenScaleX,
        screenOffsetY + (livePageBoundsBuf.top + normRect.top * ph) * screenScaleY,
        screenOffsetX + (livePageBoundsBuf.left + normRect.right * pw) * screenScaleX,
        screenOffsetY + (livePageBoundsBuf.top + normRect.bottom * ph) * screenScaleY
    )
}

internal fun normalizeQuadToPage(bmpQuad: OcrQuad, pageBounds: RectF): OcrQuad {
    val pw = pageBounds.width().coerceAtLeast(1f)
    val ph = pageBounds.height().coerceAtLeast(1f)
    val ox = pageBounds.left
    val oy = pageBounds.top
    return OcrQuad(
        tlX = (bmpQuad.tlX - ox) / pw, tlY = (bmpQuad.tlY - oy) / ph,
        trX = (bmpQuad.trX - ox) / pw, trY = (bmpQuad.trY - oy) / ph,
        brX = (bmpQuad.brX - ox) / pw, brY = (bmpQuad.brY - oy) / ph,
        blX = (bmpQuad.blX - ox) / pw, blY = (bmpQuad.blY - oy) / ph
    )
}

internal fun projectNormQuadToScreen(
    normQuad: OcrQuad,
    livePageBoundsBuf: RectF,
    screenScaleX: Float,
    screenScaleY: Float,
    screenOffsetX: Float = 0f,
    screenOffsetY: Float = 0f
): OcrQuad {
    val pw = livePageBoundsBuf.width()
    val ph = livePageBoundsBuf.height()
    val ox = livePageBoundsBuf.left
    val oy = livePageBoundsBuf.top
    return OcrQuad(
        tlX = screenOffsetX + (ox + normQuad.tlX * pw) * screenScaleX,
        tlY = screenOffsetY + (oy + normQuad.tlY * ph) * screenScaleY,
        trX = screenOffsetX + (ox + normQuad.trX * pw) * screenScaleX,
        trY = screenOffsetY + (oy + normQuad.trY * ph) * screenScaleY,
        brX = screenOffsetX + (ox + normQuad.brX * pw) * screenScaleX,
        brY = screenOffsetY + (oy + normQuad.brY * ph) * screenScaleY,
        blX = screenOffsetX + (ox + normQuad.blX * pw) * screenScaleX,
        blY = screenOffsetY + (oy + normQuad.blY * ph) * screenScaleY
    )
}

internal fun mapOcrPayloadToUi(
    payload: OcrResultPayload,
    pageBounds: RectF
): Pair<List<RecognizedLineUi>, List<RecognizedCharUi>> {
    val lines = payload.lines.map { line ->
        val normQuad = normalizeQuadToPage(line.quad, pageBounds)
        RecognizedLineUi(
            text = line.text,
            rect = line.rect,
            normRect = normQuad.boundingRectF(),
            quad = line.quad,
            normQuad = normQuad,
            isRtl = line.isRtl
        )
    }
    val chars = payload.chars.map { ch ->
        val normQuad = normalizeQuadToPage(ch.quad, pageBounds)
        RecognizedCharUi(
            text = ch.text,
            lineIndex = ch.lineIndex,
            rect = ch.quad.boundingRectF(),
            normRect = normQuad.boundingRectF(),
            quad = ch.quad,
            normQuad = normQuad,
            isRtl = ch.isRtl
        )
    }
    return lines to chars
}

/**
 * Signed inter-character gap between two logically consecutive glyphs on the same line,
 * respecting LTR vs RTL run direction (and avoiding false gap injection at Bidi transitions).
 */
internal fun orientedGapBetween(prev: RecognizedCharUi, next: RecognizedCharUi): Float = when {
    prev.isRtl && next.isRtl -> next.quad.orientedGapTo(prev.quad)
    !prev.isRtl && !next.isRtl -> prev.quad.orientedGapTo(next.quad)
    else -> 0f
}

internal fun orientedStartHandleAnchor(quad: OcrQuad, isRtl: Boolean = false): Offset =
    if (isRtl) Offset(quad.brX, quad.brY) else Offset(quad.blX, quad.blY)

internal fun orientedEndHandleAnchor(quad: OcrQuad, isRtl: Boolean = false): Offset =
    if (isRtl) Offset(quad.blX, quad.blY) else Offset(quad.brX, quad.brY)

internal fun orientedStartHandleCenter(quad: OcrQuad, radiusPx: Float, isRtl: Boolean = false): Offset {
    val a = quad.angleRad()
    val cosA = cos(a)
    val sinA = sin(a)
    return if (isRtl) {
        Offset(
            x = quad.brX + radiusPx * cosA - radiusPx * sinA,
            y = quad.brY + radiusPx * sinA + radiusPx * cosA
        )
    } else {
        Offset(
            x = quad.blX + (-radiusPx) * cosA - radiusPx * sinA,
            y = quad.blY + (-radiusPx) * sinA + radiusPx * cosA
        )
    }
}

internal fun orientedEndHandleCenter(quad: OcrQuad, radiusPx: Float, isRtl: Boolean = false): Offset {
    val a = quad.angleRad()
    val cosA = cos(a)
    val sinA = sin(a)
    return if (isRtl) {
        Offset(
            x = quad.blX + (-radiusPx) * cosA - radiusPx * sinA,
            y = quad.blY + (-radiusPx) * sinA + radiusPx * cosA
        )
    } else {
        Offset(
            x = quad.brX + radiusPx * cosA - radiusPx * sinA,
            y = quad.brY + radiusPx * sinA + radiusPx * cosA
        )
    }
}

internal fun clampCanvasOffset(
    rawOffset: Offset,
    scale: Float,
    isSpreadsheet: Boolean,
    isHorizontalLayout: Boolean,
    docWidth: Float,
    docHeight: Float,
    viewportWidth: Float = if (isHorizontalLayout) 1920f else 1080f,
    viewportHeight: Float = if (isHorizontalLayout) 1080f else 1920f
): Offset {
    if (!isSpreadsheet && scale <= 1.02f) {
        return Offset.Zero
    }
    val curW = viewportWidth.coerceAtLeast(100f)
    val curH = viewportHeight.coerceAtLeast(100f)

    if (isSpreadsheet) {
        val effectiveScale = scale.coerceIn(0.5f, 8.0f)
        val baseW = if (docWidth > 0f) maxOf(docWidth, curW) else curW
        val baseH = if (docHeight > 0f) docHeight else curH

        val zoomedW = baseW * effectiveScale
        val zoomedH = baseH * effectiveScale

        val maxScrollX = (zoomedW - curW).coerceAtLeast(0f)
        val maxScrollY = (zoomedH - curH).coerceAtLeast(0f)

        return Offset(
            x = rawOffset.x.coerceIn(-maxScrollX, 0f),
            y = rawOffset.y.coerceIn(-maxScrollY, 0f)
        )
    }

    val (baseW, baseH) = if (docWidth > 0f && docHeight > 0f) {
        val aspect = (docWidth / docHeight.coerceAtLeast(1f)).coerceIn(0.05f, 20f)
        val targetAspect = curW / curH
        if (aspect > targetAspect) {
            curW to (curW / aspect)
        } else {
            (curH * aspect) to curH
        }
    } else {
        curW to curH
    }

    val zoomedW = baseW * scale
    val zoomedH = baseH * scale

    val edgeMarginX = if (zoomedW > curW) baseW * 0.06f else 0f
    val edgeMarginY = if (zoomedH > curH) baseH * 0.06f else 0f

    val maxScrollX = if (zoomedW > curW) (zoomedW - curW) + edgeMarginX else 0f
    val maxScrollY = if (zoomedH > curH) (zoomedH - curH) + edgeMarginY else 0f

    return Offset(
        x = rawOffset.x.coerceIn(-maxScrollX / 2f, maxScrollX / 2f),
        y = rawOffset.y.coerceIn(-maxScrollY / 2f, maxScrollY / 2f)
    )
}

internal fun calculateCentroidAnchoredOffset(
    currentOffset: Offset,
    panChange: Offset,
    oldScale: Float,
    newScale: Float,
    centroid: Offset,
    viewportCenter: Offset,
    isSpreadsheet: Boolean
): Offset {
    val panned = currentOffset + panChange
    if (newScale == oldScale || centroid == Offset.Unspecified) {
        return panned
    }
    val scaleRatio = newScale / oldScale.coerceAtLeast(0.001f)
    return if (isSpreadsheet) {
        val focusFromOrigin = centroid
        (panned - focusFromOrigin) * scaleRatio + focusFromOrigin
    } else {
        val focusDelta = centroid - viewportCenter
        (panned - focusDelta) * scaleRatio + focusDelta
    }
}

/**
 * Computes exact per-page character ranges (`IntRange`) for reflowable documents.
 * Dynamically expands the measurement slice (`windowCap`) whenever all lines fit inside
 * [viewportHeightPx], guaranteeing that every page fills 100% of the vertical screen height
 * even at small font sizes (`50%..100%`). Subtracts [illustrationBoxHeightPx] strictly on pages
 * whose character range `start until tentativeEndExclusive` actually contains an [ImageAnchorMeta].
 */
internal fun computeViewportPageRanges(
    fullText: String,
    measurePageSlice: (startIndex: Int, endCandidate: Int) -> TextLayoutResult,
    viewportHeightPx: Int,
    imageAnchors: List<ImageAnchorMeta> = emptyList(),
    illustrationBoxHeightPx: Int = 0,
    maxPagesToCompute: Int = Int.MAX_VALUE
): List<IntRange> {
    if (fullText.isEmpty()) return listOf(0..0)
    if (viewportHeightPx <= 0) return listOf(0 until fullText.length)

    val ranges = ArrayList<IntRange>()
    var start = 0
    val len = fullText.length
    val baseWindowCap = 8500
    val reducedViewportHeightPx = (viewportHeightPx - illustrationBoxHeightPx).coerceAtLeast(160)

    while (start < len && ranges.size < maxPagesToCompute) {
        var currentWindowCap = baseWindowCap
        var candidateEnd: Int
        var layout: TextLayoutResult? = null
        var lastFullFittingLine = -1

        while (true) {
            candidateEnd = minOf(len, start + currentWindowCap)
            layout = try {
                measurePageSlice(start, candidateEnd)
            } catch (_: Throwable) {
                null
            }
            if (layout == null) break

            val lineCount = layout.lineCount
            lastFullFittingLine = -1
            for (line in 0 until lineCount) {
                if (layout.getLineBottom(line) <= viewportHeightPx.toFloat()) {
                    lastFullFittingLine = line
                } else {
                    break
                }
            }

            if (lastFullFittingLine == lineCount - 1 && candidateEnd < len && currentWindowCap < 32_000) {
                currentWindowCap *= 2
            } else {
                break
            }
        }

        if (layout == null) {
            val fallbackEnd = minOf(len, start + 3500)
            ranges.add(start until fallbackEnd)
            start = fallbackEnd
            continue
        }

        val lineCount = layout.lineCount
        if (lineCount <= 0) {
            ranges.add(start until candidateEnd)
            break
        }

        val fullFitLine = lastFullFittingLine.coerceAtLeast(0)
        val tentativeRelEnd = layout.getLineEnd(fullFitLine, visibleEnd = false).coerceAtLeast(1)
        val tentativeEndExclusive = (start + tentativeRelEnd).coerceIn(start + 1, len)

        val pageHasIllustration = illustrationBoxHeightPx > 0 && imageAnchors.any { anchor ->
            anchor.charOffsetInCleanText in start until tentativeEndExclusive ||
                    (ranges.isEmpty() && anchor.charOffsetInCleanText == 0)
        }

        val actualEndExclusive = if (pageHasIllustration) {
            var lastReducedFittingLine = -1
            for (line in 0 until lineCount) {
                if (layout.getLineBottom(line) <= reducedViewportHeightPx.toFloat()) {
                    lastReducedFittingLine = line
                } else {
                    break
                }
            }
            val redLine = lastReducedFittingLine.coerceAtLeast(0)
            val redRelEnd = layout.getLineEnd(redLine, visibleEnd = false).coerceAtLeast(1)
            (start + redRelEnd).coerceIn(start + 1, len)
        } else {
            tentativeEndExclusive
        }

        ranges.add(start until actualEndExclusive)
        start = actualEndExclusive
    }

    return if (ranges.isEmpty()) listOf(0 until len) else ranges
}

internal fun buildOcrCacheKey(
    page: Int,
    sheetIdx: Int,
    darkTheme: Boolean,
    zoomPermilleVal: Int,
    tileXVal: Int,
    tileYVal: Int
): Long {
    val pagePart = (page.toLong() and 0xFFFFFL)
    val themeBit = if (darkTheme) 1L else 0L
    val sheetPart = (sheetIdx.toLong() and 0x7FL)
    val zoomBucket = ((zoomPermilleVal / 25).toLong() and 0x3FFL)
    val offXBucket = ((tileXVal / 12).toLong() and 0x1FFFL)
    val offYBucket = ((tileYVal / 12).toLong() and 0x1FFFL)
    return (pagePart shl 44) or
            (themeBit shl 43) or
            (sheetPart shl 36) or
            (zoomBucket shl 26) or
            (offXBucket shl 13) or
            offYBucket
}

internal fun findCharIndexAt(
    targetX: Float,
    targetY: Float,
    chars: List<RecognizedCharUi>,
    rectResolver: ((RecognizedCharUi) -> RectF)? = null,
    quadResolver: ((RecognizedCharUi) -> OcrQuad)? = null,
    maxDistance: Float = Float.MAX_VALUE,
    preferredLineIndex: Int = -1
): Int {
    if (chars.isEmpty()) return -1
    val resolvedQuads = Array(chars.size) { idx ->
        when {
            quadResolver != null -> quadResolver(chars[idx])
            rectResolver != null -> OcrQuad.fromRectF(rectResolver(chars[idx]))
            else -> chars[idx].quad
        }
    }

    val localU = FloatArray(chars.size)
    val localV = FloatArray(chars.size)
    val lenU = FloatArray(chars.size)
    val lenV = FloatArray(chars.size)
    val duArr = FloatArray(chars.size)
    val dvArr = FloatArray(chars.size)
    val scratch = FloatArray(4)

    val tolerantLineChars = ArrayList<Int>(chars.size.coerceAtMost(64))
    val lineDistance = HashMap<Int, Float>()

    for (idx in chars.indices) {
        resolvedQuads[idx].projectPointLocal(targetX, targetY, scratch)
        val u = scratch[0]
        val v = scratch[1]
        val lu = scratch[2]
        val lv = scratch[3]
        localU[idx] = u
        localV[idx] = v
        lenU[idx] = lu
        lenV[idx] = lv

        val du = when {
            u < 0f -> -u
            u > lu -> u - lu
            else -> 0f
        }
        val dv = when {
            v < 0f -> -v
            v > lv -> v - lv
            else -> 0f
        }
        duArr[idx] = du
        dvArr[idx] = dv

        val padV = (lv * 0.45f).coerceIn(8f, 28f)
        if (dv <= padV) {
            tolerantLineChars.add(idx)
            val line = chars[idx].lineIndex
            val prev = lineDistance[line]
            if (prev == null || dv < prev) lineDistance[line] = dv
        }
    }

    // Direct hit when touch lands inside an oriented character quad
    var bestInsideIdx = -1
    var bestInsideScore = Float.MAX_VALUE
    for (idx in tolerantLineChars) {
        if (duArr[idx] == 0f && dvArr[idx] == 0f) {
            val score = if (chars[idx].lineIndex == preferredLineIndex) 0f else abs(localV[idx] - lenV[idx] * 0.5f)
            if (score < bestInsideScore) {
                bestInsideScore = score
                bestInsideIdx = idx
            }
        }
    }
    if (bestInsideIdx >= 0) return bestInsideIdx

    val bestDistance = lineDistance.values.minOrNull()
    val nearestLines = if (bestDistance == null) emptySet() else lineDistance.filterValues { it <= bestDistance + 0.5f }.keys
    val lineChars = if (preferredLineIndex >= 0 &&
        preferredLineIndex in lineDistance.keys &&
        (lineDistance[preferredLineIndex] ?: Float.MAX_VALUE) <= (bestDistance ?: 0f) + 0.5f
    ) {
        tolerantLineChars.filter { chars[it].lineIndex == preferredLineIndex }
    } else {
        tolerantLineChars.filter { chars[it].lineIndex in nearestLines }
    }

    if (lineChars.isNotEmpty()) {
        if (preferredLineIndex >= 0) {
            val sameLineClosest = lineChars
                .filter { idx -> chars[idx].lineIndex == preferredLineIndex }
                .minByOrNull { idx -> abs(localU[idx] - lenU[idx] * 0.5f) }
            if (sameLineClosest != null) {
                val dist = hypot(duArr[sameLineClosest], dvArr[sameLineClosest])
                if (dist <= maxDistance) return sameLineClosest
            }
        }

        val closestInLine = lineChars.minByOrNull { idx ->
            duArr[idx] + abs(localV[idx] - lenV[idx] * 0.5f) * 1.5f
        }
        if (closestInLine != null && hypot(duArr[closestInLine], dvArr[closestInLine]) <= maxDistance) {
            return closestInLine
        }
    }

    val closestChar = chars.indices.minByOrNull { idx ->
        dvArr[idx] * 3f + duArr[idx]
    } ?: return -1

    return if (hypot(duArr[closestChar], dvArr[closestChar]) <= maxDistance) closestChar else -1
}

internal fun findWordRangeAt(index: Int, chars: List<RecognizedCharUi>): IntRange {
    if (index !in chars.indices) return index..index
    val target = chars[index]
    if (target.text.isBlank()) return index..index
    val lineIdx = target.lineIndex
    var start = index
    while (start > 0 && chars[start - 1].lineIndex == lineIdx && chars[start - 1].text.isNotBlank()) {
        val gap = orientedGapBetween(chars[start - 1], chars[start])
        val lineH = max(chars[start].quad.height(), chars[start - 1].quad.height()).coerceAtLeast(0.005f)
        if (gap > lineH * 0.30f) break
        start--
    }
    var end = index
    while (end < chars.lastIndex && chars[end + 1].lineIndex == lineIdx && chars[end + 1].text.isNotBlank()) {
        val gap = orientedGapBetween(chars[end], chars[end + 1])
        val lineH = max(chars[end].quad.height(), chars[end + 1].quad.height()).coerceAtLeast(0.005f)
        if (gap > lineH * 0.30f) break
        end++
    }
    return start..end
}
