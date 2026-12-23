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

import android.graphics.Color
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import androidx.core.graphics.createBitmap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.core.engine.PackedTileKey
import me.hlebkukleuski.fullfilestudio.core.engine.SessionRenderOptions
import me.hlebkukleuski.fullfilestudio.core.engine.grid.SpreadsheetCoordinateUtils
import me.hlebkukleuski.fullfilestudio.ocr.PaddleOcrManager

@Composable
internal fun ViewerReflowPaginationEffect(
    controller: ViewerCanvasController,
    useReflowLayout: Boolean,
    fullReflowText: String,
    textMeasurer: TextMeasurer,
    reflowTextStyle: TextStyle,
    availWidthPx: Int,
    availHeightPx: Int,
    illustrationReservedHeightPx: Int
) {
    val reflow = controller.reflow
    LaunchedEffect(
        reflow.structuredDoc.annotatedText,
        reflow.structuredDoc.imageAnchors,
        availWidthPx,
        availHeightPx,
        illustrationReservedHeightPx,
        reflowTextStyle,
        useReflowLayout
    ) {
        if (useReflowLayout && fullReflowText.isNotEmpty()) {
            val curRanges = controller.reflow.viewportPageRanges
            val curTr = controller.transform
            val savedAnchorOffset = curRanges.getOrNull(curTr.currentPage.coerceIn(0, (curRanges.size - 1).coerceAtLeast(0)))?.first
                ?: curTr.anchorCharOffset
            if (curRanges.isEmpty() && fullReflowText.length > 35_000) {
                val quickInitial = withContext(Dispatchers.Default) {
                    computeViewportPageRanges(
                        fullReflowText,
                        { s, e ->
                            textMeasurer.measure(
                                text = reflow.structuredDoc.annotatedText.subSequence(s, e),
                                style = reflowTextStyle,
                                constraints = Constraints(maxWidth = availWidthPx)
                            )
                        },
                        availHeightPx,
                        reflow.structuredDoc.imageAnchors,
                        illustrationReservedHeightPx,
                        20
                    )
                }
                if (quickInitial.isNotEmpty()) {
                    controller.updateReflow { it.copy(viewportPageRanges = quickInitial) }
                    controller.updateTransform { it.copy(totalPages = maxOf(quickInitial.size, fullReflowText.length / 2600)) }
                }
            } else if (curRanges.isNotEmpty()) {
                delay(25)
            }

            val computed = withContext(Dispatchers.Default) {
                computeViewportPageRanges(
                    fullReflowText,
                    { s, e ->
                        textMeasurer.measure(
                            text = reflow.structuredDoc.annotatedText.subSequence(s, e),
                            style = reflowTextStyle,
                            constraints = Constraints(maxWidth = availWidthPx)
                        )
                    },
                    availHeightPx,
                    reflow.structuredDoc.imageAnchors,
                    illustrationReservedHeightPx
                )
            }
            val nextTotal = computed.size.coerceAtLeast(1)
            val restoredPage = computed.indexOfFirst { savedAnchorOffset in it }.takeIf { it >= 0 }
                ?: controller.transform.currentPage.coerceIn(0, (nextTotal - 1).coerceAtLeast(0))
            controller.updateReflow { it.copy(viewportPageRanges = computed) }
            controller.updateTransform {
                it.copy(
                    totalPages = nextTotal,
                    currentPage = restoredPage,
                    anchorCharOffset = computed.getOrNull(restoredPage)?.first ?: 0
                )
            }
        } else if (!useReflowLayout) {
            controller.updateReflow { it.copy(viewportPageRanges = emptyList()) }
        }
    }
}

internal fun applyViewerZoomStep(
    controller: ViewerCanvasController,
    flags: ViewerSessionFlags,
    delta: Float
) {
    val tr = controller.transform
    val fr = controller.frame
    val oldScale = tr.scale
    if (flags.is3D) {
        val orb = controller.orbit3d
        val maxScale = if (orb.is2dMode) 40.0f else 16.0f
        val factor = if (delta >= 0f) 1.25f else 0.8f
        val newScale = (oldScale * factor).coerceIn(0.2f, maxScale)
        val ratio = if (oldScale > 1e-4f) newScale / oldScale else 1f
        val maxPan = maxOf(1.2f, newScale * 1.35f)
        controller.updateOrbit3d { cur ->
            cur.copy(
                panX = (cur.panX * ratio).coerceIn(-maxPan, maxPan),
                panY = (cur.panY * ratio).coerceIn(-maxPan, maxPan)
            )
        }
        controller.updateTransform { it.copy(scale = newScale) }
        return
    }
    val newScale = (oldScale + delta).coerceIn(1.0f, if (flags.isSpreadsheet) 4.0f else 8.0f)
    val scaledOffset = if (oldScale > 0.001f) tr.offset * (newScale / oldScale) else tr.offset
    val clamped = if (newScale <= 1.02f && !flags.isTableBoundedLayout) {
        Offset.Zero
    } else {
        clampCanvasOffset(
            scaledOffset,
            newScale,
            flags.isTableBoundedLayout,
            flags.isHorizontalLayout,
            fr.cachedDocWidth,
            fr.cachedDocHeight,
            fr.activeBufferWidth.toFloat(),
            fr.activeBufferHeight.toFloat()
        )
    }
    controller.updateTransform { it.copy(scale = newScale, offset = clamped) }
}

internal fun triggerViewerDocumentSearch(
    session: DocumentSession,
    flags: ViewerSessionFlags,
    controller: ViewerCanvasController,
    htmlController: HtmlViewerController,
    focusManager: FocusManager,
    coroutineScope: CoroutineScope,
    searchDropdownListState: LazyListState,
    useReflowLayout: Boolean,
    fullReflowText: String,
    ocrCache: MutableMap<Long, OcrCacheEntry>,
    ocrDispatcher: CoroutineDispatcher,
    isDarkTheme: Boolean,
    langCode: String,
    langOrdinal: Int,
    htmlSourceText: String = "",
    reflowIllustrationAnchors: List<ImageAnchorMeta> = emptyList()
) {
    val curSearch = controller.search
    val trimmed = curSearch.query.trim()
    if (trimmed.isEmpty()) return
    focusManager.clearFocus()
    if (flags.isHtmlSession && controller.transform.isHtmlBrowserMode) {
        controller.updateSearch { it.copy(lastExecutedQuery = trimmed, hasExecuted = true, isSearching = true) }
        htmlController.findAndAdvance(trimmed)
        val htmlJob = coroutineScope.launch(Dispatchers.IO) {
            val imgMatches = ArrayList<SearchMatchItem>()
            if (!session.isCopyRestricted && htmlSourceText.contains("data:image/", ignoreCase = true)) {
                val proxy = session as? me.hlebkukleuski.fullfilestudio.ui.reader.ProxyDocumentSession
                val bitmaps = extractHtmlEmbeddedDataImages(
                    htmlSource = htmlSourceText,
                    isolatedDecoder = proxy?.let { p -> { raw, maxDim -> p.decodeImageBlobIsolated(raw, maxDim) } }
                )
                try {
                    for ((imgIdx, bmp) in bitmaps.withIndex()) {
                        coroutineContext.ensureActive()
                        if (imgMatches.size >= MAX_SEARCH_MATCHES) break
                        val payload = withContext(ocrDispatcher) {
                            PaddleOcrManager.recognize(
                                bitmap = bmp,
                                pageTextHint = "",
                                zoomPermille = 1000,
                                tileX = 0,
                                tileY = 0,
                                docWidth = bmp.width.toFloat(),
                                docHeight = bmp.height.toFloat(),
                                preferredLanguageCode = langCode
                            )
                        }
                        val ocrText = payload.lines.joinToString(" ") { it.text }.trim()
                        if (ocrText.isEmpty()) continue
                        var pos = 0
                        var occ = 0
                        while (pos < ocrText.length && imgMatches.size < MAX_SEARCH_MATCHES) {
                            val idx = ocrText.indexOf(trimmed, pos, ignoreCase = true)
                            if (idx < 0) break
                            val endIdx = (idx + trimmed.length).coerceAtMost(ocrText.length)
                            val (prefix, matched, suffix) = buildSnippetAroundMatch(ocrText, idx, endIdx)
                            imgMatches.add(
                                SearchMatchItem(
                                    pageIndex = 0,
                                    occurrenceIndexOnPage = occ++,
                                    charStartInPage = idx,
                                    charEndExclusiveInPage = endIdx,
                                    contextPrefix = prefix,
                                    matchedText = matched,
                                    contextSuffix = suffix,
                                    customBadge = "OCR • #${imgIdx + 1}"
                                )
                            )
                            pos = endIdx
                        }
                    }
                } finally {
                    bitmaps.forEach { if (!it.isRecycled) it.recycle() }
                }
            }
            val shouldScanCanvasSnapshot = !session.isCopyRestricted && imgMatches.size < MAX_SEARCH_MATCHES && (
                imgMatches.isEmpty() ||
                    htmlSourceText.contains("<canvas", ignoreCase = true) ||
                    htmlSourceText.contains("background-image", ignoreCase = true) ||
                    htmlSourceText.contains("<svg", ignoreCase = true)
                )
            if (shouldScanCanvasSnapshot) {
                val snapshotBmp = htmlController.captureRenderedSnapshot()
                if (snapshotBmp != null) {
                    try {
                        val payload = withContext(ocrDispatcher) {
                            PaddleOcrManager.recognize(
                                bitmap = snapshotBmp,
                                pageTextHint = "",
                                zoomPermille = 1000,
                                tileX = 0,
                                tileY = 0,
                                docWidth = snapshotBmp.width.toFloat(),
                                docHeight = snapshotBmp.height.toFloat(),
                                preferredLanguageCode = langCode
                            )
                        }
                        val ocrText = payload.lines.joinToString(" ") { it.text }.trim()
                        if (ocrText.isNotEmpty()) {
                            var pos = 0
                            var occ = 0
                            while (pos < ocrText.length && imgMatches.size < MAX_SEARCH_MATCHES) {
                                val idx = ocrText.indexOf(trimmed, pos, ignoreCase = true)
                                if (idx < 0) break
                                val endIdx = (idx + trimmed.length).coerceAtMost(ocrText.length)
                                val (prefix, matched, suffix) = buildSnippetAroundMatch(ocrText, idx, endIdx)
                                imgMatches.add(
                                    SearchMatchItem(
                                        pageIndex = 0,
                                        occurrenceIndexOnPage = occ++,
                                        charStartInPage = idx,
                                        charEndExclusiveInPage = endIdx,
                                        contextPrefix = prefix,
                                        matchedText = matched,
                                        contextSuffix = suffix,
                                        customBadge = "OCR • HTML"
                                    )
                                )
                                pos = endIdx
                            }
                        }
                    } finally {
                        if (!snapshotBmp.isRecycled) snapshotBmp.recycle()
                    }
                }
            }
            withContext(Dispatchers.Main) {
                controller.updateSearch {
                    it.copy(
                        results = imgMatches,
                        isSearching = false,
                        hasExecuted = true,
                        isDropdownExpanded = imgMatches.isNotEmpty()
                    )
                }
            }
        }
        controller.replaceSearchJob(htmlJob)
        return
    }
    if (trimmed == curSearch.lastExecutedQuery && curSearch.hasExecuted && !curSearch.isSearching) {
        controller.updateSearch { it.copy(isDropdownExpanded = true) }
        return
    }
    controller.updateSearch { it.copy(isSearching = true, isDropdownExpanded = true) }
    val snapRanges = controller.reflow.viewportPageRanges
    val snapTotalPages = controller.transform.totalPages
    val snapSheetNames = controller.frame.sheetNames
    val snapBufW = controller.frame.activeBufferWidth.coerceIn(720, 1440)
    val snapBufH = controller.frame.activeBufferHeight.coerceIn(960, 1440)
    val job = coroutineScope.launch(Dispatchers.IO) {
        val pageOcrProvider: (suspend (Int) -> String)? = if (!session.isCopyRestricted && !useReflowLayout && !flags.is3D && !flags.isHexSession && !flags.isSpreadsheet) {
            { pageIdx ->
                recognizeSessionPageText(
                    session = session,
                    pageIdx = pageIdx,
                    ocrCache = ocrCache,
                    ocrDispatcher = ocrDispatcher,
                    isDarkTheme = isDarkTheme,
                    langOrdinal = langOrdinal,
                    langCode = langCode,
                    maxBufWidth = snapBufW,
                    maxBufHeight = snapBufH
                )
            }
        } else {
            null
        }

        val reflowIllustrationProvider: (suspend (Int) -> String)? = if (!session.isCopyRestricted && useReflowLayout && reflowIllustrationAnchors.isNotEmpty()) {
            { imgIdx ->
                val bmp = try { createBitmap(1080, 1080) } catch (_: Throwable) { null }
                if (bmp == null) {
                    ""
                } else {
                    try {
                        bmp.eraseColor(Color.TRANSPARENT)
                        val opts = SessionRenderOptions(isLightTheme = !isDarkTheme, localeOrdinal = langOrdinal, illustrationOnlyIndex = imgIdx)
                        renderSessionTileTyped(session, opts, PackedTileKey.create(imgIdx, 0, 0, 1000), bmp)
                        val payload = withContext(ocrDispatcher) {
                            PaddleOcrManager.recognize(
                                bitmap = bmp,
                                pageTextHint = "",
                                zoomPermille = 1000,
                                tileX = 0,
                                tileY = 0,
                                docWidth = bmp.width.toFloat(),
                                docHeight = bmp.height.toFloat(),
                                preferredLanguageCode = langCode
                            )
                        }
                        payload.lines.joinToString(" ") { it.text }
                    } finally {
                        if (!bmp.isRecycled) bmp.recycle()
                    }
                }
            }
        } else {
            null
        }

        val matches = collectDocumentSearchMatches(
            query = trimmed,
            useReflowLayout = useReflowLayout,
            fullReflowText = fullReflowText,
            viewportPageRanges = snapRanges,
            totalPages = snapTotalPages,
            isHexSession = flags.isHexSession,
            isSpreadsheet = flags.isSpreadsheet,
            sheetNames = snapSheetNames,
            session = session,
            pageOcrProvider = pageOcrProvider,
            reflowIllustrationAnchors = reflowIllustrationAnchors,
            reflowIllustrationOcrProvider = reflowIllustrationProvider,
            includeHybridRasterSearch = !flags.isHexSession && !flags.isSpreadsheet,
            onIncrementalResults = { partial ->
                withContext(Dispatchers.Main) {
                    controller.updateSearch {
                        it.copy(
                            results = partial,
                            hasExecuted = true
                        )
                    }
                }
            }
        )
        withContext(Dispatchers.Main) {
            controller.updateSearch {
                it.copy(
                    lastExecutedQuery = trimmed,
                    results = matches,
                    hasExecuted = true,
                    isSearching = false,
                    selectedMatchIndex = -1,
                    isDropdownExpanded = true
                )
            }
            searchDropdownListState.scrollToItem(0)
        }
    }
    controller.replaceSearchJob(job)
}

internal fun selectViewerSearchResult(
    idx: Int,
    item: SearchMatchItem,
    session: DocumentSession,
    flags: ViewerSessionFlags,
    controller: ViewerCanvasController,
    htmlController: HtmlViewerController,
    focusManager: FocusManager,
    coroutineScope: CoroutineScope,
    useReflowLayout: Boolean,
    onNavigateToPageSmoothly: (Int) -> Unit
) {
    focusManager.clearFocus()
    controller.updateSearch { it.copy(selectedMatchIndex = idx, isDropdownExpanded = false) }
    if (flags.isHtmlSession && controller.transform.isHtmlBrowserMode && item.matchedText.isNotBlank()) {
        htmlController.findAndAdvance(item.matchedText)
    }
    if (flags.isSpreadsheet && item.cellRow >= 0 && item.cellCol >= 0) {
        val targetSheet = item.sheetIndex.coerceAtLeast(0)
        coroutineScope.launch(Dispatchers.IO) {
            val sheetChanged = (targetSheet != controller.transform.activeSheetIndex)
            if (sheetChanged) try { session.setActiveSheetIndex(targetSheet) } catch (_: Exception) {}
            val curFr = controller.frame
            val newDocW = try { session.getDocumentWidth() } catch (_: Exception) { curFr.cachedDocWidth }
            val newDocH = try { session.getDocumentHeight() } catch (_: Exception) { curFr.cachedDocHeight }
            val newColWidths = try { session.getColumnWidths().takeIf { it.isNotEmpty() } } catch (_: Exception) { curFr.cachedColWidthsPx }
            val newRowHeights = try { session.getRowHeights().takeIf { it.isNotEmpty() } } catch (_: Exception) { curFr.cachedRowHeightsPx }
            withContext(Dispatchers.Main) {
                val curTr = controller.transform
                val latestFr = controller.frame
                val zoom = curTr.scale.coerceIn(0.5f, 4.0f)
                val colCount = SpreadsheetCoordinateUtils.resolveColumnCount(newDocW, newColWidths, item.cellCol + 1)
                val bufW = latestFr.activeBufferWidth.toFloat()
                val bufH = latestFr.activeBufferHeight.toFloat()
                val colOffsets = SpreadsheetCoordinateUtils.computeScaledColumnOffsets(colCount, newColWidths, bufW, zoom)
                val safeCol = item.cellCol.coerceIn(0, colCount - 1)
                val colLeft = colOffsets[safeCol]
                val colW = (colOffsets[safeCol + 1] - colLeft).coerceAtLeast(40f)
                val targetRect = SpreadsheetCoordinateUtils.computeCellRectOnBitmap(
                    item.cellRow, safeCol, item.cellRow, safeCol, colOffsets, zoom, 0f, 0f, newRowHeights
                )
                val targetTop = targetRect.top - SpreadsheetCoordinateUtils.BASE_HEADER_HEIGHT * zoom
                val desiredEffX = (colLeft - (bufW - SpreadsheetCoordinateUtils.BASE_HEADER_WIDTH * zoom - colW) / 2f).coerceAtLeast(0f)
                val desiredEffY = (targetTop - (bufH - SpreadsheetCoordinateUtils.BASE_HEADER_HEIGHT * zoom - targetRect.height().coerceAtLeast(1f)) / 2f).coerceAtLeast(0f)
                val newOffset = clampCanvasOffset(
                    Offset(-desiredEffX, -desiredEffY), zoom, true, flags.isHorizontalLayout, newDocW, newDocH, bufW, bufH
                )
                val offsetChanged = (newOffset.x.toInt() != curTr.offset.x.toInt() || newOffset.y.toInt() != curTr.offset.y.toInt())
                val minVer = if (sheetChanged || offsetChanged) latestFr.renderVersion + 1 else latestFr.renderVersion
                controller.updateFrame {
                    it.copy(
                        cachedDocWidth = newDocW,
                        cachedDocHeight = newDocH,
                        cachedColWidthsPx = newColWidths,
                        cachedRowHeightsPx = newRowHeights,
                        stateChangeTrigger = if (sheetChanged) it.stateChangeTrigger + 1 else it.stateChangeTrigger
                    )
                }
                controller.updateTransform {
                    it.copy(
                        offset = newOffset,
                        activeSheetIndex = if (sheetChanged) targetSheet else it.activeSheetIndex
                    )
                }
                controller.updateSearch {
                    it.copy(
                        highlightMinRenderVersion = minVer,
                        highlightSheet = targetSheet,
                        highlightRow = item.cellRow,
                        highlightCol = item.cellCol,
                        highlightTrigger = it.highlightTrigger + 1
                    )
                }
            }
        }
    } else {
        val curTr = controller.transform
        val targetPage = item.pageIndex.coerceIn(0, (curTr.totalPages - 1).coerceAtLeast(0))
        val pageChanged = (targetPage != curTr.currentPage || curTr.offset != Offset.Zero)
        val minVer = if (!useReflowLayout && pageChanged) controller.frame.renderVersion + 1 else controller.frame.renderVersion
        onNavigateToPageSmoothly(targetPage)
        controller.updateSearch {
            it.copy(
                highlightMinRenderVersion = minVer,
                highlightPage = targetPage,
                highlightStart = item.charStartInPage,
                highlightEnd = item.charEndExclusiveInPage,
                highlightOccurrence = item.occurrenceIndexOnPage,
                highlightText = item.matchedText,
                highlightTrigger = it.highlightTrigger + 1
            )
        }
    }
}
