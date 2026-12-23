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

import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt
import me.hlebkukleuski.fullfilestudio.core.engine.PackedTileKey
import me.hlebkukleuski.fullfilestudio.core.engine.grid.SpreadsheetCoordinateUtils
import me.hlebkukleuski.fullfilestudio.ocr.OcrQuad
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppPalette
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppStrings

@Composable
internal fun BitmapTileCanvasViewport(
    flags: ViewerSessionFlags,
    gestureContext: BitmapGestureContext,
    controller: ViewerCanvasController,
    tileCache: ViewerTileGridCache,
    pageTransitionProgress: Float,
    searchHighlightAlpha: Float,
    modifier: Modifier = Modifier
) {
    val palette = LocalAppPalette.current
    val transform = controller.transform
    val frame = controller.frame
    val search = controller.search
    val selection = controller.selection
    val slide = controller.slide

    val activeBitmap = frame.activeBitmap
    val previousPageBitmap = frame.previousPageBitmap
    val renderVersion = frame.renderVersion
    val currentPage = transform.currentPage
    val renderedPage = frame.renderedPage
    val renderedZoomPermille = frame.renderedZoomPermille
    val renderedTileX = frame.renderedTileX
    val renderedTileY = frame.renderedTileY
    val scale = transform.scale
    val offset = transform.offset
    val pageTransitionDirection = transform.pageTransitionDirection
    val activeSlideTransitionType = slide.transitionType
    val cachedDocWidth = frame.cachedDocWidth
    val cachedDocHeight = frame.cachedDocHeight
    val cachedColWidthsPx = frame.cachedColWidthsPx
    val cachedRowHeightsPx = frame.cachedRowHeightsPx
    val activeSheetIndex = transform.activeSheetIndex
    val strings = LocalAppStrings.current

    val ocrSelectionOnGreenBg = remember(
        activeBitmap,
        renderVersion,
        flags.isSpreadsheet,
        flags.is3D,
        flags.isHexSession,
        cachedDocWidth,
        cachedDocHeight,
        renderedZoomPermille,
        renderedTileX,
        renderedTileY,
        selection.ocrChars,
        selection.ocrLines.size,
        selection.selStartChar,
        selection.selEndChar
    ) {
        val bmp = activeBitmap ?: return@remember false
        if (bmp.isRecycled || flags.isSpreadsheet || flags.is3D ||
            selection.selStartChar < 0 || selection.selEndChar < 0 || selection.ocrChars.isEmpty()
        ) {
            return@remember false
        }
        val boundsBuf = computeDocumentPageBoundsOnBuffer(
            bufWidth = bmp.width.toFloat(),
            bufHeight = bmp.height.toFloat(),
            docWidth = cachedDocWidth,
            docHeight = cachedDocHeight,
            zoomPermille = renderedZoomPermille,
            tileX = renderedTileX,
            tileY = renderedTileY,
            isHexLayout = flags.isHexSession,
            hexLineCount = selection.ocrLines.size.coerceAtLeast(1)
        )
        if (boundsBuf.width() <= 0f || boundsBuf.height() <= 0f) return@remember false
        val minC = minOf(selection.selStartChar, selection.selEndChar).coerceIn(0, selection.ocrChars.size - 1)
        val maxC = maxOf(selection.selStartChar, selection.selEndChar).coerceIn(0, selection.ocrChars.size - 1)
        val selectedChars = selection.ocrChars.subList(minC, maxC + 1)
        val sampleBmpQuads = collectBitmapSelectionSampleQuads(selectedChars, boundsBuf)
        SelectionColors.isBitmapQuadsGreen(bmp, sampleBmpQuads, expandByMargin = true)
    }

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .semantics {
                contentDescription =
                    "${strings.pageLabel} ${transform.currentPage + 1}, ${(transform.scale * 100f).roundToInt()}%"
            }
            .viewerBitmapGestureInput(gestureContext)
    ) {
        activeBitmap?.let { bmp ->
            if (!bmp.isRecycled) {
                try {
                    renderVersion.hashCode()
                    tileCache.tileCacheVersion.hashCode()
                    val screenWInt = size.width.toInt()
                    val screenHInt = size.height.toInt()
                    val transKind = if (flags.isPresentation) activeSlideTransitionType else "vertical_slide"

                    if (previousPageBitmap != null && !previousPageBitmap.isRecycled &&
                        pageTransitionProgress < 0.999f && !flags.is3D && !flags.isTableBoundedLayout
                    ) {
                        val prevOffX = when {
                            !flags.isPresentation -> 0
                            transKind in setOf("fade", "dissolve", "wipe", "split", "zoom", "cover") -> 0
                            else -> (-pageTransitionDirection * size.width * pageTransitionProgress).roundToInt()
                        }
                        val prevOffY = if (!flags.isPresentation) (-pageTransitionDirection * size.height * pageTransitionProgress).roundToInt() else 0
                        val prevAlpha = when (transKind) {
                            "fade", "dissolve" -> (1f - pageTransitionProgress).coerceIn(0f, 1f)
                            else -> (1f - pageTransitionProgress * 0.25f).coerceIn(0f, 1f)
                        }
                        drawImage(
                            image = previousPageBitmap.asImageBitmap(),
                            dstOffset = IntOffset(prevOffX, prevOffY),
                            dstSize = IntSize(screenWInt, screenHInt),
                            alpha = prevAlpha
                        )
                    }

                    val isLivePageMatch = (renderedPage == currentPage && !flags.is3D && !flags.isTableBoundedLayout)
                    val minRenderedScale = if (flags.isGraphicSession) 0.25f else 0.5f
                    val renderedScale = (renderedZoomPermille / 1000f).coerceAtLeast(minRenderedScale)
                    val liveScaleRatio = if (isLivePageMatch && abs(scale - renderedScale) > 0.005f) {
                        (scale / renderedScale).coerceIn(0.125f, 8.0f)
                    } else {
                        1f
                    }
                    val scaleX = size.width / bmp.width.toFloat().coerceAtLeast(1f)
                    val scaleY = size.height / bmp.height.toFloat().coerceAtLeast(1f)
                    val livePanDeltaX = if (isLivePageMatch) (offset.x + renderedTileX * liveScaleRatio) * scaleX else 0f
                    val livePanDeltaY = if (isLivePageMatch) (offset.y + renderedTileY * liveScaleRatio) * scaleY else 0f

                    val enterScaleFactor = if (pageTransitionProgress < 0.999f && flags.isPresentation && transKind == "zoom") {
                        0.78f + 0.22f * pageTransitionProgress
                    } else {
                        1f
                    }
                    val enterTransX = if (pageTransitionProgress < 0.999f && flags.isPresentation && transKind in setOf("push", "cover", "pull")) {
                        pageTransitionDirection * size.width * (1f - pageTransitionProgress)
                    } else {
                        0f
                    }
                    val enterTransY = if (pageTransitionProgress < 0.999f && !flags.isPresentation && !flags.is3D && !flags.isTableBoundedLayout) {
                        pageTransitionDirection * size.height * (1f - pageTransitionProgress)
                    } else {
                        0f
                    }

                    val dstW = (size.width * liveScaleRatio * enterScaleFactor).roundToInt().coerceAtLeast(1)
                    val dstH = (size.height * liveScaleRatio * enterScaleFactor).roundToInt().coerceAtLeast(1)
                    val dstX = ((size.width - dstW) / 2f + livePanDeltaX + enterTransX).roundToInt()
                    val dstY = ((size.height - dstH) / 2f + livePanDeltaY + enterTransY).roundToInt()

                    val dstOffset = IntOffset(dstX, dstY)
                    val dstSize = IntSize(dstW, dstH)

                    val enterAlpha = if (pageTransitionProgress < 0.999f && flags.isPresentation) {
                        when (transKind) {
                            "fade", "dissolve", "zoom" -> pageTransitionProgress.coerceIn(0f, 1f)
                            else -> (0.45f + 0.55f * pageTransitionProgress).coerceIn(0f, 1f)
                        }
                    } else {
                        1f
                    }

                    drawImage(
                        image = bmp.asImageBitmap(),
                        dstOffset = dstOffset,
                        dstSize = dstSize,
                        alpha = enterAlpha
                    )

                    val activeTileZoom = tileCache.activeTileZoomPermille
                    if (isLivePageMatch && pageTransitionProgress >= 0.999f &&
                        scale >= 1.45f && activeTileZoom > 0 &&
                        cachedDocWidth > 0f && cachedDocHeight > 0f
                    ) {
                        val window = ViewerTileGridCache.computeVisibleWindow(
                            tileZoomPermille = activeTileZoom,
                            liveScale = scale,
                            offset = offset,
                            overviewBufW = bmp.width,
                            overviewBufH = bmp.height,
                            docWidth = cachedDocWidth,
                            docHeight = cachedDocHeight
                        )
                        if (window != null) {
                            val pageCenterScreenX = dstX + dstW * 0.5f
                            val pageCenterScreenY = dstY + dstH * 0.5f
                            val pxPerTileUnitX = dstW.toFloat() / (bmp.width.toFloat().coerceAtLeast(1f) * window.effectiveScaleS)
                            val pxPerTileUnitY = dstH.toFloat() / (bmp.height.toFloat().coerceAtLeast(1f) * window.effectiveScaleS)
                            for (gy in window.gyMin..window.gyMax) {
                                val topEdgePx = (pageCenterScreenY + (gy * ViewerTileGridCache.TILE_SIZE_PX - ViewerTileGridCache.HALF_TILE_PX) * pxPerTileUnitY).roundToInt()
                                val botEdgePx = (pageCenterScreenY + ((gy + 1) * ViewerTileGridCache.TILE_SIZE_PX - ViewerTileGridCache.HALF_TILE_PX) * pxPerTileUnitY).roundToInt()
                                val tileScreenH = botEdgePx - topEdgePx
                                if (tileScreenH <= 0) continue
                                for (gx in window.gxMin..window.gxMax) {
                                    val key = PackedTileKey.create(
                                        pageIndex = currentPage,
                                        tileX = gx * ViewerTileGridCache.TILE_SIZE_PX,
                                        tileY = gy * ViewerTileGridCache.TILE_SIZE_PX,
                                        zoomPermille = window.tileZoomPermille
                                    )
                                    val tileBmp = tileCache.get(key) ?: continue
                                    val leftEdgePx = (pageCenterScreenX + (gx * ViewerTileGridCache.TILE_SIZE_PX - ViewerTileGridCache.HALF_TILE_PX) * pxPerTileUnitX).roundToInt()
                                    val rightEdgePx = (pageCenterScreenX + ((gx + 1) * ViewerTileGridCache.TILE_SIZE_PX - ViewerTileGridCache.HALF_TILE_PX) * pxPerTileUnitX).roundToInt()
                                    val tileScreenW = rightEdgePx - leftEdgePx
                                    if (tileScreenW > 0) {
                                        drawImage(
                                            image = tileBmp.asImageBitmap(),
                                            dstOffset = IntOffset(leftEdgePx, topEdgePx),
                                            dstSize = IntSize(tileScreenW, tileScreenH)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    val offsetX = dstOffset.x.toFloat()
                    val offsetY = dstOffset.y.toFloat()
                    val effScaleX = dstSize.width.toFloat() / bmp.width.toFloat().coerceAtLeast(1f)
                    val effScaleY = dstSize.height.toFloat() / bmp.height.toFloat().coerceAtLeast(1f)

                    // Page bounds inside `bmp` at its rendered zoom/tile; live zoom/pan is applied
                    // once via (effScaleX, effScaleY, offsetX, offsetY) without double-scaling.
                    val livePageBoundsBuf = if (!flags.isSpreadsheet && !flags.is3D) {
                        computeDocumentPageBoundsOnBuffer(
                            bufWidth = bmp.width.toFloat(),
                            bufHeight = bmp.height.toFloat(),
                            docWidth = cachedDocWidth,
                            docHeight = cachedDocHeight,
                            zoomPermille = renderedZoomPermille,
                            tileX = renderedTileX,
                            tileY = renderedTileY,
                            isHexLayout = flags.isHexSession,
                            hexLineCount = selection.ocrLines.size.coerceAtLeast(1)
                        )
                    } else {
                        null
                    }

                    if (flags.isSpreadsheet &&
                        renderVersion >= search.highlightMinRenderVersion &&
                        searchHighlightAlpha > 0.005f &&
                        search.highlightSheet == activeSheetIndex &&
                        search.highlightRow >= 0 &&
                        search.highlightCol >= 0
                    ) {
                        val zoom = scale.coerceIn(0.5f, 4.0f)
                        val colCount = SpreadsheetCoordinateUtils.resolveColumnCount(
                            docWidth = cachedDocWidth,
                            customColWidthsPx = cachedColWidthsPx,
                            minRequiredCols = search.highlightCol + 1
                        )
                        val colOffsets = SpreadsheetCoordinateUtils.computeScaledColumnOffsets(
                            colCount = colCount,
                            customColWidthsPx = cachedColWidthsPx,
                            viewportWidth = bmp.width.toFloat(),
                            zoom = zoom
                        )
                        val rawCellRect = SpreadsheetCoordinateUtils.computeCellRectOnBitmap(
                            startRow = search.highlightRow,
                            startCol = search.highlightCol,
                            colOffsets = colOffsets,
                            zoom = zoom,
                            effScrollX = (-offset.x).coerceAtLeast(0f),
                            effScrollY = (-offset.y).coerceAtLeast(0f),
                            customRowHeightsPx = cachedRowHeightsPx
                        )
                        val headerW = SpreadsheetCoordinateUtils.BASE_HEADER_WIDTH * zoom
                        val headerH = SpreadsheetCoordinateUtils.BASE_HEADER_HEIGHT * zoom
                        val cellLeftBmp = rawCellRect.left.coerceAtLeast(headerW)
                        val cellTopBmp = rawCellRect.top.coerceAtLeast(headerH)
                        val cellRightBmp = rawCellRect.right.coerceAtMost(bmp.width.toFloat())
                        val cellBotBmp = rawCellRect.bottom.coerceAtMost(bmp.height.toFloat())

                        if (cellRightBmp > cellLeftBmp && cellBotBmp > cellTopBmp) {
                            drawRect(
                                color = Color(0xFFFFEB3B).copy(alpha = 0.45f * searchHighlightAlpha),
                                topLeft = Offset(offsetX + cellLeftBmp * effScaleX, offsetY + cellTopBmp * effScaleY),
                                size = Size(
                                    (cellRightBmp - cellLeftBmp) * effScaleX,
                                    (cellBotBmp - cellTopBmp) * effScaleY
                                )
                            )
                        }
                    } else if (!flags.isSpreadsheet &&
                        renderVersion >= search.highlightMinRenderVersion &&
                        search.highlightPage == currentPage &&
                        searchHighlightAlpha > 0.005f &&
                        search.highlightText.isNotEmpty() &&
                        selection.ocrChars.isNotEmpty()
                    ) {
                        val matchedCharRange = findOcrSearchHighlightRange(
                            ocrChars = selection.ocrChars,
                            query = search.highlightText,
                            occurrenceIndex = search.highlightOccurrence
                        )
                        if (matchedCharRange != null && !matchedCharRange.isEmpty() && livePageBoundsBuf != null) {
                            val matchedChars = selection.ocrChars.subList(
                                matchedCharRange.first.coerceIn(0, selection.ocrChars.lastIndex),
                                (matchedCharRange.last + 1).coerceIn(1, selection.ocrChars.size)
                            )
                            matchedChars.groupBy { it.lineIndex }.values.forEach { charsInLine ->
                                val nonBlankInLine = charsInLine.filter { it.text.isNotBlank() }.ifEmpty { charsInLine }
                                val lineScreenQuads = nonBlankInLine.map {
                                    projectNormQuadToScreen(it.normQuad, livePageBoundsBuf, effScaleX, effScaleY, offsetX, offsetY)
                                }
                                drawOrientedLineCharsHighlight(
                                    charsInLine = nonBlankInLine,
                                    screenQuads = lineScreenQuads,
                                    color = Color(0xFFFFEB3B).copy(alpha = 0.45f * searchHighlightAlpha),
                                    cornerRadiusPx = 4.dp.toPx()
                                )
                            }
                        }
                    }

                    if (flags.isSpreadsheet && selection.sheetSelStartRow >= 0 && selection.sheetSelStartCol >= 0) {
                        val r0 = minOf(selection.sheetSelStartRow, selection.sheetSelEndRow).coerceAtLeast(0)
                        val c0 = minOf(selection.sheetSelStartCol, selection.sheetSelEndCol).coerceAtLeast(0)
                        val r1 = maxOf(selection.sheetSelStartRow, selection.sheetSelEndRow).coerceAtLeast(r0)
                        val c1 = maxOf(selection.sheetSelStartCol, selection.sheetSelEndCol).coerceAtLeast(c0)

                        val zoom = scale.coerceIn(0.5f, 4.0f)
                        val colCount = SpreadsheetCoordinateUtils.resolveColumnCount(
                            docWidth = cachedDocWidth,
                            customColWidthsPx = cachedColWidthsPx,
                            minRequiredCols = c1 + 1
                        )
                        val colOffsets = SpreadsheetCoordinateUtils.computeScaledColumnOffsets(
                            colCount = colCount,
                            customColWidthsPx = cachedColWidthsPx,
                            viewportWidth = bmp.width.toFloat(),
                            zoom = zoom
                        )
                        val rawCellRect = SpreadsheetCoordinateUtils.computeCellRectOnBitmap(
                            startRow = r0, startCol = c0, endRow = r1, endCol = c1,
                            colOffsets = colOffsets, zoom = zoom,
                            effScrollX = (-offset.x).coerceAtLeast(0f),
                            effScrollY = (-offset.y).coerceAtLeast(0f),
                            customRowHeightsPx = cachedRowHeightsPx
                        )
                        val headerW = SpreadsheetCoordinateUtils.BASE_HEADER_WIDTH * zoom
                        val headerH = SpreadsheetCoordinateUtils.BASE_HEADER_HEIGHT * zoom
                        val cLeftBmp = rawCellRect.left.coerceAtLeast(headerW)
                        val cTopBmp = rawCellRect.top.coerceAtLeast(headerH)
                        val cRightBmp = rawCellRect.right.coerceAtMost(bmp.width.toFloat())
                        val cBotBmp = rawCellRect.bottom.coerceAtMost(bmp.height.toFloat())

                        if (cRightBmp > cLeftBmp && cBotBmp > cTopBmp) {
                            val sLeft = offsetX + cLeftBmp * effScaleX
                            val sTop = offsetY + cTopBmp * effScaleY
                            val sRight = offsetX + cRightBmp * effScaleX
                            val sBot = offsetY + cBotBmp * effScaleY
                            val selColors = SelectionColors.resolve(
                                isDarkTheme = palette.isDark,
                                onGreenBackground = SelectionColors.isBitmapRegionGreen(bmp, cLeftBmp, cTopBmp, cRightBmp, cBotBmp),
                                fillAlpha = 0.34f
                            )
                            val handleColor = selColors.handle
                            val handleRadius = 9.dp.toPx()

                            drawRect(
                                color = selColors.fill,
                                topLeft = Offset(sLeft, sTop),
                                size = Size(sRight - sLeft, sBot - sTop)
                            )
                            drawRect(
                                color = handleColor,
                                topLeft = Offset(sLeft, sTop),
                                size = Size(sRight - sLeft, sBot - sTop),
                                style = Stroke(width = 2.5f.dp.toPx())
                            )
                            drawCircle(handleColor, handleRadius, Offset(sLeft, sBot))
                            drawCircle(handleColor, handleRadius, Offset(sRight, sBot))
                        }
                    }

                    if (!flags.isSpreadsheet && selection.selStartChar >= 0 && selection.selEndChar >= 0 &&
                        selection.ocrChars.isNotEmpty() && livePageBoundsBuf != null
                    ) {
                        val minC = minOf(selection.selStartChar, selection.selEndChar).coerceIn(0, selection.ocrChars.size - 1)
                        val maxC = maxOf(selection.selStartChar, selection.selEndChar).coerceIn(0, selection.ocrChars.size - 1)
                        val selectedChars = selection.ocrChars.subList(minC, maxC + 1)
                        val groupedLines = selectedChars.groupBy { it.lineIndex }.values
                        val groupedLineQuads = groupedLines.map { charsInLine ->
                            charsInLine to charsInLine.map {
                                projectNormQuadToScreen(it.normQuad, livePageBoundsBuf, effScaleX, effScaleY, offsetX, offsetY)
                            }
                        }
                        val selColors = SelectionColors.resolve(
                            isDarkTheme = palette.isDark,
                            onGreenBackground = ocrSelectionOnGreenBg,
                            fillAlpha = 0.40f
                        )

                        groupedLineQuads.forEach { (charsInLine, lineScreenQuads) ->
                            drawOrientedLineCharsHighlight(
                                charsInLine = charsInLine,
                                screenQuads = lineScreenQuads,
                                color = selColors.fill,
                                cornerRadiusPx = 4.dp.toPx()
                            )
                        }

                        val startChar = selection.ocrChars[minC]
                        val endChar = selection.ocrChars[maxC]
                        val startQuad = projectNormQuadToScreen(startChar.normQuad, livePageBoundsBuf, effScaleX, effScaleY, offsetX, offsetY)
                        val endQuad = projectNormQuadToScreen(endChar.normQuad, livePageBoundsBuf, effScaleX, effScaleY, offsetX, offsetY)
                        val handleRadius = 9.dp.toPx()
                        val handleColor = selColors.handle

                        val startAnchor = orientedStartHandleAnchor(startQuad, startChar.isRtl)
                        drawOrientedSelectionHandle(
                            anchor = startAnchor,
                            angleDeg = startQuad.angleDeg(),
                            radiusPx = handleRadius,
                            isLeading = true,
                            isRtl = startChar.isRtl,
                            color = handleColor
                        )

                        val endAnchor = orientedEndHandleAnchor(endQuad, endChar.isRtl)
                        drawOrientedSelectionHandle(
                            anchor = endAnchor,
                            angleDeg = endQuad.angleDeg(),
                            radiusPx = handleRadius,
                            isLeading = false,
                            isRtl = endChar.isRtl,
                            color = handleColor
                        )
                    }
                } catch (_: Throwable) {}
            }
        }
    }
}

/**
 * Projects selected characters into bitmap pixel space and extracts tight, pixel-scale sample quads
 * for adaptive green-background detection (never running pixel-threshold geometry in `[0..1]` space).
 */
internal fun collectBitmapSelectionSampleQuads(
    selectedChars: List<RecognizedCharUi>,
    pageBoundsOnBitmap: RectF
): List<OcrQuad> {
    if (selectedChars.isEmpty() || pageBoundsOnBitmap.width() <= 0f || pageBoundsOnBitmap.height() <= 0f) {
        return emptyList()
    }
    val groupedLines = selectedChars.groupBy { it.lineIndex }.values
    val sampleBmpQuads = ArrayList<OcrQuad>(groupedLines.size * 2)
    for (charsInLine in groupedLines) {
        val lineBmpQuads = charsInLine.map {
            projectNormQuadToScreen(it.normQuad, pageBoundsOnBitmap, 1f, 1f)
        }
        if (lineBmpQuads.size >= 3 && isCurvedCharQuadSequence(lineBmpQuads)) {
            val sampleCount = minOf(7, lineBmpQuads.size)
            for (s in 0 until sampleCount) {
                val idx = if (sampleCount == 1) 0 else (s * lineBmpQuads.lastIndex) / (sampleCount - 1)
                sampleBmpQuads.add(lineBmpQuads[idx])
            }
        } else {
            val visualRuns = splitLineQuadsIntoVisualRuns(charsInLine, lineBmpQuads)
            for (run in visualRuns) {
                if (run.isNotEmpty()) {
                    sampleBmpQuads.add(OcrQuad.enclosingSpan(run))
                }
            }
        }
    }
    return sampleBmpQuads
}

/**
 * Splits a logically contiguous selection on a single line into visually contiguous runs so mixed
 * Bidi selections crossing an LTR/RTL boundary never paint unselected characters in between.
 */
internal fun splitLineQuadsIntoVisualRuns(
    charsInLine: List<RecognizedCharUi>,
    screenQuads: List<OcrQuad>
): List<List<OcrQuad>> {
    if (screenQuads.isEmpty()) return emptyList()
    if (screenQuads.size == 1 || charsInLine.size != screenQuads.size) return listOf(screenQuads)
    val firstRtl = charsInLine[0].isRtl
    var hasMixedBidi = false
    for (i in 1 until charsInLine.size) {
        if (charsInLine[i].isRtl != firstRtl) {
            hasMixedBidi = true
            break
        }
    }
    if (!hasMixedBidi) return listOf(screenQuads)

    // Group into contiguous directional runs in logical order
    val dirRuns = ArrayList<ArrayList<OcrQuad>>()
    var curRun = ArrayList<OcrQuad>()
    var curRtl = firstRtl
    for (i in charsInLine.indices) {
        if (charsInLine[i].isRtl != curRtl && curRun.isNotEmpty()) {
            dirRuns.add(curRun)
            curRun = ArrayList()
            curRtl = charsInLine[i].isRtl
        }
        curRun.add(screenQuads[i])
    }
    if (curRun.isNotEmpty()) dirRuns.add(curRun)
    if (dirRuns.size <= 1) return dirRuns

    // On curved text ribbons (especially circular seals sweeping > 180°), projecting runs onto a
    // single global chord collapses opposite sides of the arc. Keep each directional run distinct
    // and ordered along its local tangent.
    if (screenQuads.size >= 3 && isCurvedCharQuadSequence(screenQuads)) {
        return dirRuns.map { orderCurvedRibbonQuads(it) }
    }

    // Project each directional run onto the line's visual reading axis (TL -> TR)
    var sumDx = 0f
    var sumDy = 0f
    var sumH = 0f
    for (q in screenQuads) {
        sumDx += (q.trX - q.tlX) + (q.brX - q.blX)
        sumDy += (q.trY - q.tlY) + (q.brY - q.blY)
        sumH += q.height()
    }
    val axisLen = kotlin.math.hypot(sumDx, sumDy).coerceAtLeast(1e-4f)
    val ux = sumDx / axisLen
    val uy = sumDy / axisLen
    val avgH = (sumH / screenQuads.size).coerceAtLeast(4f)
    val maxContiguousGap = avgH * 0.35f

    data class ProjectedRun(val minU: Float, val maxU: Float, val quads: MutableList<OcrQuad>)
    val projected = dirRuns.map { run ->
        var minU = Float.MAX_VALUE
        var maxU = -Float.MAX_VALUE
        for (q in run) {
            val u0 = q.tlX * ux + q.tlY * uy
            val u1 = q.trX * ux + q.trY * uy
            val u2 = q.brX * ux + q.brY * uy
            val u3 = q.blX * ux + q.blY * uy
            minU = minOf(minU, u0, u1, u2, u3)
            maxU = maxOf(maxU, u0, u1, u2, u3)
        }
        val visualOrdered = if (run.size > 1) {
            val firstU = run.first().centerX * ux + run.first().centerY * uy
            val lastU = run.last().centerX * ux + run.last().centerY * uy
            if (lastU < firstU) ArrayList(run.asReversed()) else ArrayList(run)
        } else {
            ArrayList(run)
        }
        ProjectedRun(minU, maxU, visualOrdered)
    }.sortedBy { it.minU }

    val merged = ArrayList<ProjectedRun>(projected.size)
    for (run in projected) {
        val prev = merged.lastOrNull()
        if (prev != null && run.minU - prev.maxU <= maxContiguousGap) {
            prev.quads.addAll(run.quads)
            merged[merged.lastIndex] = prev.copy(maxU = maxOf(prev.maxU, run.maxU))
        } else {
            merged.add(run)
        }
    }
    return merged.map { it.quads }
}

internal fun DrawScope.drawOrientedSelectionHandle(
    anchor: Offset,
    angleDeg: Float,
    radiusPx: Float,
    isLeading: Boolean,
    isRtl: Boolean,
    color: Color
) {
    val sign = if (isLeading) {
        if (isRtl) 1f else -1f
    } else {
        if (isRtl) -1f else 1f
    }
    withTransform({
        translate(anchor.x, anchor.y)
        rotate(angleDeg, pivot = Offset.Zero)
    }) {
        drawCircle(color = color, radius = radiusPx, center = Offset(sign * radiusPx, radiusPx))
        val tipPath = Path().apply {
            moveTo(0f, 0f)
            lineTo(sign * radiusPx * 2f, radiusPx)
            lineTo(sign * radiusPx, radiusPx * 2f)
            close()
        }
        drawPath(path = tipPath, color = color)
    }
}

internal fun DrawScope.drawOrientedLineCharsHighlight(
    charsInLine: List<RecognizedCharUi>,
    screenQuads: List<OcrQuad>,
    color: Color,
    cornerRadiusPx: Float
) {
    val visualRuns = splitLineQuadsIntoVisualRuns(charsInLine, screenQuads)
    for (run in visualRuns) {
        drawOrientedLineSpanHighlight(
            charQuads = run,
            color = color,
            cornerRadiusPx = cornerRadiusPx
        )
    }
}

internal fun orderCurvedRibbonQuads(charQuads: List<OcrQuad>): List<OcrQuad> {
    if (charQuads.size < 2) return charQuads
    // Sum adjacent step dot-products along local TL -> TR tangents so monotonic LTR/RTL direction
    // stays exact even on circular arches sweeping past 180° where chord direction reverses.
    var progressDot = 0f
    for (i in 0 until charQuads.lastIndex) {
        val a = charQuads[i]
        val b = charQuads[i + 1]
        val stepDx = b.centerX - a.centerX
        val stepDy = b.centerY - a.centerY
        val tanDx = (a.trX - a.tlX) + (b.trX - b.tlX)
        val tanDy = (a.trY - a.tlY) + (b.trY - b.tlY)
        progressDot += stepDx * tanDx + stepDy * tanDy
    }
    return if (progressDot < 0f) charQuads.asReversed() else charQuads
}

internal fun DrawScope.drawOrientedLineSpanHighlight(
    charQuads: List<OcrQuad>,
    color: Color,
    cornerRadiusPx: Float
) {
    if (charQuads.isEmpty()) return
    if (charQuads.size >= 3 && isCurvedCharQuadSequence(charQuads)) {
        val ordered = orderCurvedRibbonQuads(charQuads)
        val ribbonPath = Path().apply {
            moveTo(ordered[0].tlX, ordered[0].tlY)
            for (q in ordered) {
                lineTo(q.trX, q.trY)
            }
            lineTo(ordered.last().brX, ordered.last().brY)
            for (i in ordered.lastIndex downTo 0) {
                lineTo(ordered[i].blX, ordered[i].blY)
            }
            close()
        }
        drawPath(path = ribbonPath, color = color)
        return
    }
    drawOrientedSpanHighlight(
        spanQuad = OcrQuad.enclosingSpan(charQuads),
        color = color,
        cornerRadiusPx = cornerRadiusPx
    )
}

internal fun isCurvedCharQuadSequence(charQuads: List<OcrQuad>): Boolean {
    if (charQuads.size < 3) return false
    val first = charQuads.first()
    val last = charQuads.last()
    val chordDx = last.centerX - first.centerX
    val chordDy = last.centerY - first.centerY
    val chordLen = kotlin.math.hypot(chordDx, chordDy)
    val avgH = charQuads.map { it.height() }.average().toFloat().coerceAtLeast(4f)

    if (chordLen >= 12f) {
        var maxDev = 0f
        for (i in 1 until charQuads.lastIndex) {
            val c = charQuads[i]
            val dev = kotlin.math.abs((c.centerX - first.centerX) * chordDy - (c.centerY - first.centerY) * chordDx) / chordLen
            if (dev > maxDev) maxDev = dev
        }
        if (maxDev >= avgH * 0.28f) return true
    }

    // Near-closed / >180° circular seals have a small or zero first-to-last chord while accumulating
    // large arc length and monotonic tangent rotation around the ring.
    var arcLen = 0f
    var totalTurnDeg = 0f
    for (i in 0 until charQuads.lastIndex) {
        val a = charQuads[i]
        val b = charQuads[i + 1]
        arcLen += kotlin.math.hypot(b.centerX - a.centerX, b.centerY - a.centerY)
        var dAng = b.angleDeg() - a.angleDeg()
        while (dAng > 180f) dAng -= 360f
        while (dAng < -180f) dAng += 360f
        totalTurnDeg += kotlin.math.abs(dAng)
    }
    return arcLen >= avgH * 2.5f && arcLen > chordLen * 1.35f && totalTurnDeg >= 45f
}

internal fun DrawScope.drawOrientedSpanHighlight(
    spanQuad: OcrQuad,
    color: Color,
    cornerRadiusPx: Float
) {
    if (spanQuad.isAxisAligned()) {
        val r = spanQuad.boundingRectF()
        drawRoundRect(
            color = color,
            topLeft = Offset(r.left, r.top),
            size = Size(r.width().coerceAtLeast(4f), r.height().coerceAtLeast(4f)),
            cornerRadius = CornerRadius(cornerRadiusPx)
        )
        return
    }
    if (spanQuad.isSheared() || spanQuad.isPerspective()) {
        val quadPath = Path().apply {
            moveTo(spanQuad.tlX, spanQuad.tlY)
            lineTo(spanQuad.trX, spanQuad.trY)
            lineTo(spanQuad.brX, spanQuad.brY)
            lineTo(spanQuad.blX, spanQuad.blY)
            close()
        }
        drawPath(path = quadPath, color = color)
        return
    }
    val w = spanQuad.width().coerceAtLeast(4f)
    val h = spanQuad.height().coerceAtLeast(4f)
    withTransform({
        translate(spanQuad.centerX, spanQuad.centerY)
        rotate(spanQuad.angleDeg(), pivot = Offset.Zero)
    }) {
        drawRoundRect(
            color = color,
            topLeft = Offset(-w * 0.5f, -h * 0.5f),
            size = Size(w, h),
            cornerRadius = CornerRadius(cornerRadiusPx)
        )
    }
}

private fun findOcrSearchHighlightRange(
    ocrChars: List<RecognizedCharUi>,
    query: String,
    occurrenceIndex: Int
): IntRange? {
    val totalCodeUnits = ocrChars.sumOf { it.text.length.coerceAtLeast(1) } + ocrChars.size * 2 + 8
    val charIndexByCodeUnit = IntArray(totalCodeUnits)
    val fullOcrSb = StringBuilder(totalCodeUnits)
    val spacelessIndexByCodeUnit = IntArray(totalCodeUnits)
    val spacelessSb = StringBuilder(totalCodeUnits)

    var prevLineIdx = -1
    var prevChar: RecognizedCharUi? = null
    var prevWasSpace = false

    for (cIdx in ocrChars.indices) {
        val chObj = ocrChars[cIdx]
        val isBlankToken = chObj.text.isBlank()
        if (prevLineIdx != -1 && chObj.lineIndex != prevLineIdx && fullOcrSb.isNotEmpty() && !prevWasSpace) {
            charIndexByCodeUnit[fullOcrSb.length] = cIdx
            fullOcrSb.append(' ')
            prevWasSpace = true
        } else if (prevLineIdx == chObj.lineIndex && prevChar != null && !prevWasSpace && !isBlankToken) {
            val avgH = chObj.quad.height().coerceAtLeast(8f)
            if (orientedGapBetween(prevChar, chObj) > avgH * 0.30f) {
                charIndexByCodeUnit[fullOcrSb.length] = cIdx
                fullOcrSb.append(' ')
                prevWasSpace = true
            }
        }

        if (isBlankToken) {
            if (!prevWasSpace && fullOcrSb.isNotEmpty()) {
                charIndexByCodeUnit[fullOcrSb.length] = cIdx
                fullOcrSb.append(' ')
                prevWasSpace = true
            }
        } else {
            val g = chObj.text
            for (k in g.indices) {
                charIndexByCodeUnit[fullOcrSb.length] = cIdx
                fullOcrSb.append(g[k])
                spacelessIndexByCodeUnit[spacelessSb.length] = cIdx
                spacelessSb.append(g[k])
            }
            prevWasSpace = false
        }
        prevLineIdx = chObj.lineIndex
        prevChar = chObj
    }
    val fullOcrStr = fullOcrSb.toString()

    var searchPos = 0
    var curOcc = 0
    var matchedCharRange: IntRange? = null
    while (searchPos < fullOcrStr.length) {
        val found = fullOcrStr.indexOf(query, searchPos, ignoreCase = true)
        if (found < 0) break
        val endExc = (found + query.length).coerceAtMost(fullOcrStr.length)
        val startCharIdx = charIndexByCodeUnit[found]
        val endCharIdx = charIndexByCodeUnit[(endExc - 1).coerceAtLeast(found)]
        matchedCharRange = startCharIdx..endCharIdx
        if (curOcc == occurrenceIndex) break
        curOcc++
        searchPos = endExc
    }

    if (matchedCharRange == null) {
        val cleanQueryNoSpaces = query.filter { !it.isWhitespace() }
        val spacelessStr = spacelessSb.toString()
        if (cleanQueryNoSpaces.isNotEmpty() && spacelessStr.isNotEmpty()) {
            var spPos = 0
            var spOcc = 0
            while (spPos < spacelessStr.length) {
                val found = spacelessStr.indexOf(cleanQueryNoSpaces, spPos, ignoreCase = true)
                if (found < 0) break
                val endExc = (found + cleanQueryNoSpaces.length).coerceAtMost(spacelessStr.length)
                matchedCharRange = spacelessIndexByCodeUnit[found]..spacelessIndexByCodeUnit[(endExc - 1).coerceAtLeast(found)]
                if (spOcc == occurrenceIndex) break
                spOcc++
                spPos = endExc
            }
        }
    }
    return matchedCharRange
}
