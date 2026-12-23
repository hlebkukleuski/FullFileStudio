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

import android.graphics.Bitmap
import android.graphics.RectF
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector2D
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.Stable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.snapshotFlow
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.core.engine.PackedTileKey
import me.hlebkukleuski.fullfilestudio.core.engine.SessionRenderOptions
import me.hlebkukleuski.fullfilestudio.core.engine.grid.SpreadsheetCoordinateUtils
import me.hlebkukleuski.fullfilestudio.ocr.OcrQuad
import me.hlebkukleuski.fullfilestudio.ocr.PaddleOcrManager

@Stable
internal class BitmapGestureContext(
    val session: DocumentSession,
    val flags: ViewerSessionFlags,
    val controller: ViewerCanvasController,
    val coroutineScope: CoroutineScope,
    val ocrDispatcher: CoroutineDispatcher,
    val ocrCache: MutableMap<Long, OcrCacheEntry>,
    val haptic: HapticFeedback,
    val selectionMenu: SelectionActionMenu,
    val rootOffset: () -> Offset,
    val focusManager: FocusManager,
    val flingAnimatable: Animatable<Offset, AnimationVector2D>,
    val isDarkTheme: () -> Boolean,
    val activeLangCode: () -> String,
    val activeLangOrdinal: () -> Int,
    val rawNativePageText: () -> String,
    val onCopySelection: () -> Unit,
    val onFindInDocument: (String) -> Unit,
    val onTextRecognized: (Int) -> Unit,
    val onNavigateToPage: (Int) -> Unit,
    val spreadsheetFilterRange: () -> me.hlebkukleuski.fullfilestudio.core.engine.grid.CellRange? = { null },
    val onSpreadsheetFilterHeaderTap: ((Int) -> Unit)? = null
)

private const val OCR_WAIT_TIMEOUT_MS = 20_000L

internal fun Modifier.viewerBitmapGestureInput(
    ctx: BitmapGestureContext
): Modifier = pointerInput(
    ctx.session,
    ctx.flags.is3D,
    ctx.flags.isHorizontalLayout,
    ctx.flags.isSpreadsheet,
    ctx.flags.isHexSession,
    ctx.flags.isPresentation
) {
    val ctrl = ctx.controller
    val decay = exponentialDecay<Offset>(frictionMultiplier = 1.8f)

    fun setDragPoints(active: Offset?, last: Offset?) {
        ctrl.updateSelection { sel ->
            sel.copy(
                activeDragPoint = active,
                lastDragPoint = last ?: sel.lastDragPoint
            )
        }
    }

    fun updateSheetRange(r0: Int, c0: Int, r1: Int, c1: Int) {
        ctrl.updateSelection {
            it.copy(
                sheetSelStartRow = r0,
                sheetSelStartCol = c0,
                sheetSelEndRow = r1,
                sheetSelEndCol = c1
            )
        }
    }

    fun updateCharRange(start: Int, end: Int) {
        ctrl.updateSelection { it.copy(selStartChar = start, selEndChar = end) }
    }

    suspend fun acquireCharsForLongPress(
        curBmp: Bitmap,
        fr: RenderedFrameSnapshot,
        bmpX: Float,
        bmpY: Float,
        gestureDocW: Float,
        gestureDocH: Float
    ): List<RecognizedCharUi> {
        var curChars = ctrl.selection.ocrChars
        if (curChars.isNotEmpty()) return curChars
        if (ctrl.selection.isRecognizingText) {
            withTimeoutOrNull(OCR_WAIT_TIMEOUT_MS) {
                snapshotFlow { ctrl.selection }.first { !it.isRecognizingText || it.ocrChars.isNotEmpty() }
            }
            curChars = ctrl.selection.ocrChars
            if (curChars.isNotEmpty()) return curChars
        }
        val rawNative = ctx.rawNativePageText()
        val isFontSpecimenOrGrid = (rawNative.startsWith("[U+", ignoreCase = true) && rawNative.contains("]")) ||
            (rawNative.contains("UnitsPerEm:") && rawNative.contains("SFNT Tables"))
        val preferOcrEngine = !ctx.flags.isHexSession && (
            rawNative.isBlank() ||
                isFontSpecimenOrGrid
            )
        if (rawNative.isNotBlank() && !preferOcrEngine) {
            val (fbLines, fbChars) = buildFallbackCharsFromPageText(
                rawPageText = rawNative,
                bmpWidth = curBmp.width,
                bmpHeight = curBmp.height,
                isHexLayout = ctx.flags.isHexSession,
                docWidth = gestureDocW,
                docHeight = gestureDocH,
                zoomPermille = fr.renderedZoomPermille,
                tileX = fr.renderedTileX,
                tileY = fr.renderedTileY
            )
            if (fbChars.isNotEmpty()) {
                ctrl.updateSelection { it.copy(ocrLines = fbLines, ocrChars = fbChars) }
                return fbChars
            }
        }
        if (curBmp.isRecycled || ctx.flags.isHexSession) return emptyList()
        val trSnap = ctrl.transform
        val useZoomedRegion = trSnap.scale >= 1.35f &&
            fr.renderedZoomPermille < 1200 &&
            trSnap.currentPage == fr.renderedPage
        var snapZ = fr.renderedZoomPermille
        var snapTX = fr.renderedTileX
        var snapTY = fr.renderedTileY
        var isZoomedRegionOcr = false
        val snapCopy = if (useZoomedRegion) {
            val ovBounds = computeDocumentPageBoundsOnBuffer(
                curBmp.width.toFloat(), curBmp.height.toFloat(),
                gestureDocW, gestureDocH, 1000, 0, 0, false
            )
            val u = ((bmpX - ovBounds.left) / ovBounds.width().coerceAtLeast(1f)).coerceIn(0f, 1f)
            val v = ((bmpY - ovBounds.top) / ovBounds.height().coerceAtLeast(1f)).coerceIn(0f, 1f)
            val targetZ = (trSnap.scale * 1000f).roundToInt().coerceIn(1400, 4000)
            val zFactor = targetZ / 1000f
            val regTX = ((u - 0.5f) * ovBounds.width() * zFactor).roundToInt()
            val regTY = ((v - 0.5f) * ovBounds.height() * zFactor).roundToInt()
            val regionBmp = try { createBitmap(curBmp.width, curBmp.height) } catch (_: Throwable) { null }
            if (regionBmp != null) {
                val opts = SessionRenderOptions(
                    isLightTheme = !ctx.isDarkTheme(),
                    localeOrdinal = ctx.activeLangOrdinal(),
                    slideAnimationStep = ctrl.slide.currentAnimStep
                )
                val rendered = try {
                    withContext(ctx.ocrDispatcher) {
                        try {
                            renderSessionTileTyped(ctx.session, opts, PackedTileKey.create(fr.renderedPage, regTX, regTY, targetZ), regionBmp)
                            true
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            false
                        }
                    }
                } catch (t: Throwable) {
                    if (!regionBmp.isRecycled) regionBmp.recycle()
                    throw t
                }
                if (rendered) {
                    snapZ = targetZ
                    snapTX = regTX
                    snapTY = regTY
                    isZoomedRegionOcr = true
                    regionBmp
                } else {
                    if (!regionBmp.isRecycled) regionBmp.recycle()
                    try { curBmp.copy(Bitmap.Config.ARGB_8888, false) } catch (_: Throwable) { null }
                }
            } else {
                try { curBmp.copy(Bitmap.Config.ARGB_8888, false) } catch (_: Throwable) { null }
            }
        } else {
            try { curBmp.copy(Bitmap.Config.ARGB_8888, false) } catch (_: Throwable) { null }
        } ?: return emptyList()
        val snapW = snapCopy.width.toFloat()
        val snapH = snapCopy.height.toFloat()

        ctrl.updateSelection { it.copy(isRecognizingText = true) }
        val payload = try {
            withContext(ctx.ocrDispatcher) {
                PaddleOcrManager.recognize(
                    bitmap = snapCopy,
                    pageTextHint = rawNative,
                    zoomPermille = snapZ,
                    tileX = snapTX,
                    tileY = snapTY,
                    docWidth = gestureDocW,
                    docHeight = gestureDocH,
                    preferredLanguageCode = ctx.activeLangCode()
                )
            }
        } finally {
            if (!snapCopy.isRecycled) snapCopy.recycle()
            ctrl.updateSelection { it.copy(isRecognizingText = false) }
        }
        if (payload.chars.isEmpty() || ctrl.frame.renderedPage != fr.renderedPage) return emptyList()
        val snapPageBounds = computeDocumentPageBoundsOnBuffer(
            bufWidth = snapW,
            bufHeight = snapH,
            docWidth = gestureDocW,
            docHeight = gestureDocH,
            zoomPermille = snapZ,
            tileX = snapTX,
            tileY = snapTY,
            isHexLayout = false
        )
        val (lList, cList) = mapOcrPayloadToUi(payload, snapPageBounds)
        if (!isZoomedRegionOcr) {
            val cacheKey = buildOcrCacheKey(fr.renderedPage, trSnap.activeSheetIndex, ctx.isDarkTheme(), snapZ, snapTX, snapTY)
            if (ctx.ocrCache.size > 24) ctx.ocrCache.clear()
            ctx.ocrCache[cacheKey] = OcrCacheEntry(lList, cList, lList.joinToString(" ") { it.text }, includesRasterOcr = true)
        }
        ctrl.updateSelection { it.copy(ocrLines = lList, ocrChars = cList) }
        ctx.onTextRecognized(cList.size)
        return cList
    }

    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        ctrl.updateTransform { it.copy(isGestureActive = true) }
        ctx.coroutineScope.launch { ctx.flingAnimatable.stop() }
        val velocityTracker = VelocityTracker()
        var accPanX = 0f
        var accPanY = 0f
        var panStarted = false
        var pinchStarted = false
        val touchSlop = viewConfiguration.touchSlop
        val longPressTimeout = viewConfiguration.longPressTimeoutMillis

        val downScreenPos = down.position
        val handleHitRadiusPx = 38.dp.toPx()

        val initialFrame = ctrl.frame
        val initialSel = ctrl.selection
        val bmp = initialFrame.activeBitmap
        var charsNow = initialSel.ocrChars
        val screenW = size.width.toFloat().coerceAtLeast(1f)
        val screenH = size.height.toFloat().coerceAtLeast(1f)
        val bufW = (bmp?.width ?: initialFrame.activeBufferWidth).toFloat().coerceAtLeast(1f)
        val bufH = (bmp?.height ?: initialFrame.activeBufferHeight).toFloat().coerceAtLeast(1f)
        val screenToBufX = bufW / screenW
        val screenToBufY = bufH / screenH
        val viewportCenterBuf = Offset(bufW / 2f, bufH / 2f)

        val hadPreviousCharSelection = !ctx.flags.isSpreadsheet && initialSel.selStartChar >= 0 && initialSel.selEndChar >= 0
        val hadPreviousSheetSelection = ctx.flags.isSpreadsheet && initialSel.sheetSelStartRow >= 0 && initialSel.sheetSelStartCol >= 0
        var isDraggingLeftHandle = false
        var isDraggingRightHandle = false
        var handleDragOffset = Offset.Zero
        var isLongPressActive = false

        val gestureDocW = initialFrame.cachedDocWidth
        val gestureDocH = initialFrame.cachedDocHeight
        val gestureColWidths = initialFrame.cachedColWidthsPx
        val gestureRowHeights = initialFrame.cachedRowHeightsPx

        fun computeBitmapPlacement(curBmp: Bitmap): FloatArray {
            val tr = ctrl.transform
            val fr = ctrl.frame
            val curScale = tr.scale
            val curOff = tr.offset
            val isLiveMatch = (fr.renderedPage == tr.currentPage && !ctx.flags.is3D && !ctx.flags.isTableBoundedLayout)
            val minRenderedScale = if (ctx.flags.isGraphicSession) 0.25f else 0.5f
            val rScale = (fr.renderedZoomPermille / 1000f).coerceAtLeast(minRenderedScale)
            val liveRatio = if (isLiveMatch && abs(curScale - rScale) > 0.005f) {
                (curScale / rScale).coerceIn(0.125f, 8.0f)
            } else {
                1f
            }
            val baseScaleX = screenW / curBmp.width.toFloat().coerceAtLeast(1f)
            val baseScaleY = screenH / curBmp.height.toFloat().coerceAtLeast(1f)
            val panDeltaX = if (isLiveMatch) (curOff.x + fr.renderedTileX * liveRatio) * baseScaleX else 0f
            val panDeltaY = if (isLiveMatch) (curOff.y + fr.renderedTileY * liveRatio) * baseScaleY else 0f
            val dstW = (screenW * liveRatio).coerceAtLeast(1f)
            val dstH = (screenH * liveRatio).coerceAtLeast(1f)
            val dstX = (screenW - dstW) / 2f + panDeltaX
            val dstY = (screenH - dstH) / 2f + panDeltaY
            return floatArrayOf(dstX, dstY, dstW, dstH, baseScaleX * liveRatio, baseScaleY * liveRatio)
        }

        fun resolveCharScreenQuad(ch: RecognizedCharUi, curBufW: Float, curBufH: Float): OcrQuad {
            val fr = ctrl.frame
            val renderedPageBoundsBuf = computeDocumentPageBoundsOnBuffer(
                bufWidth = curBufW,
                bufHeight = curBufH,
                docWidth = fr.cachedDocWidth,
                docHeight = fr.cachedDocHeight,
                zoomPermille = fr.renderedZoomPermille,
                tileX = fr.renderedTileX,
                tileY = fr.renderedTileY,
                isHexLayout = ctx.flags.isHexSession,
                hexLineCount = ctrl.selection.ocrLines.size.coerceAtLeast(1)
            )
            val curBmp = fr.activeBitmap
            val placement = if (curBmp != null && !curBmp.isRecycled) computeBitmapPlacement(curBmp) else null
            val effScaleX = placement?.get(4) ?: (screenW / curBufW.coerceAtLeast(1f))
            val effScaleY = placement?.get(5) ?: (screenH / curBufH.coerceAtLeast(1f))
            val effOffsetX = placement?.get(0) ?: 0f
            val effOffsetY = placement?.get(1) ?: 0f
            return projectNormQuadToScreen(
                normQuad = ch.normQuad,
                livePageBoundsBuf = renderedPageBoundsBuf,
                screenScaleX = effScaleX,
                screenScaleY = effScaleY,
                screenOffsetX = effOffsetX,
                screenOffsetY = effOffsetY
            )
        }

        if (bmp != null && !bmp.isRecycled && hadPreviousSheetSelection) {
            val placement = computeBitmapPlacement(bmp)
            val originX = placement[0]
            val originY = placement[1]
            val scaleX = placement[4]
            val scaleY = placement[5]

            val tr = ctrl.transform
            val zoom = tr.scale.coerceIn(0.5f, 4.0f)
            val sr0 = initialSel.sheetSelStartRow
            val sc0 = initialSel.sheetSelStartCol
            val sr1 = initialSel.sheetSelEndRow
            val sc1 = initialSel.sheetSelEndCol
            val colCount = SpreadsheetCoordinateUtils.resolveColumnCount(
                docWidth = gestureDocW,
                customColWidthsPx = gestureColWidths,
                minRequiredCols = maxOf(sc0, sc1) + 1
            )
            val colOffsets = SpreadsheetCoordinateUtils.computeScaledColumnOffsets(
                colCount = colCount,
                customColWidthsPx = gestureColWidths,
                viewportWidth = bmp.width.toFloat(),
                zoom = zoom
            )
            val r0 = minOf(sr0, sr1).coerceAtLeast(0)
            val c0 = minOf(sc0, sc1).coerceAtLeast(0)
            val r1 = maxOf(sr0, sr1).coerceAtLeast(r0)
            val c1 = maxOf(sc0, sc1).coerceAtLeast(c0)

            val rectBmp = SpreadsheetCoordinateUtils.computeCellRectOnBitmap(
                startRow = r0, startCol = c0, endRow = r1, endCol = c1,
                colOffsets = colOffsets, zoom = zoom,
                effScrollX = (-tr.offset.x).coerceAtLeast(0f),
                effScrollY = (-tr.offset.y).coerceAtLeast(0f),
                customRowHeightsPx = gestureRowHeights
            )
            val leftHandlePos = Offset(originX + rectBmp.left * scaleX, originY + rectBmp.bottom * scaleY)
            val rightHandlePos = Offset(originX + rectBmp.right * scaleX, originY + rectBmp.bottom * scaleY)

            val distLeft = (downScreenPos - leftHandlePos).getDistance()
            val distRight = (downScreenPos - rightHandlePos).getDistance()
            if (distLeft <= handleHitRadiusPx || distRight <= handleHitRadiusPx) {
                updateSheetRange(r0, c0, r1, c1)
                if (distLeft <= distRight) {
                    isDraggingLeftHandle = true
                } else {
                    isDraggingRightHandle = true
                }
                ctx.selectionMenu.hide()
                setDragPoints(downScreenPos, downScreenPos)
            }
        } else if (bmp != null && !bmp.isRecycled && hadPreviousCharSelection && charsNow.isNotEmpty()) {
            val minC = minOf(initialSel.selStartChar, initialSel.selEndChar).coerceIn(0, charsNow.size - 1)
            val maxC = maxOf(initialSel.selStartChar, initialSel.selEndChar).coerceIn(0, charsNow.size - 1)

            val startChar = charsNow[minC]
            val endChar = charsNow[maxC]
            val startScreenQuad = resolveCharScreenQuad(startChar, bmp.width.toFloat(), bmp.height.toFloat())
            val endScreenQuad = resolveCharScreenQuad(endChar, bmp.width.toFloat(), bmp.height.toFloat())
            val visualHandleRadiusPx = 9.dp.toPx()

            val leftAnchor = orientedStartHandleAnchor(startScreenQuad, startChar.isRtl)
            val rightAnchor = orientedEndHandleAnchor(endScreenQuad, endChar.isRtl)
            val leftCenter = orientedStartHandleCenter(startScreenQuad, visualHandleRadiusPx, startChar.isRtl)
            val rightCenter = orientedEndHandleCenter(endScreenQuad, visualHandleRadiusPx, endChar.isRtl)

            val distLeft = minOf((downScreenPos - leftAnchor).getDistance(), (downScreenPos - leftCenter).getDistance())
            val distRight = minOf((downScreenPos - rightAnchor).getDistance(), (downScreenPos - rightCenter).getDistance())
            if (distLeft <= handleHitRadiusPx || distRight <= handleHitRadiusPx) {
                updateCharRange(minC, maxC)
                if (distLeft <= distRight) {
                    isDraggingLeftHandle = true
                    val lineMidStart = if (startChar.isRtl) {
                        Offset((startScreenQuad.trX + startScreenQuad.brX) * 0.5f, (startScreenQuad.trY + startScreenQuad.brY) * 0.5f)
                    } else {
                        Offset((startScreenQuad.tlX + startScreenQuad.blX) * 0.5f, (startScreenQuad.tlY + startScreenQuad.blY) * 0.5f)
                    }
                    handleDragOffset = lineMidStart - downScreenPos
                } else {
                    isDraggingRightHandle = true
                    val lineMidEnd = if (endChar.isRtl) {
                        Offset((endScreenQuad.tlX + endScreenQuad.blX) * 0.5f, (endScreenQuad.tlY + endScreenQuad.blY) * 0.5f)
                    } else {
                        Offset((endScreenQuad.trX + endScreenQuad.brX) * 0.5f, (endScreenQuad.trY + endScreenQuad.brY) * 0.5f)
                    }
                    handleDragOffset = lineMidEnd - downScreenPos
                }
                ctx.selectionMenu.hide()
                setDragPoints(downScreenPos, downScreenPos)
            }
        }

        var anchorRange: IntRange? = null
        var latestScreenPos = downScreenPos
        var gestureEnded = false

        fun showCharSelectionMenu() {
            val sel = ctrl.selection
            val chars = sel.ocrChars
            val curBmp = ctrl.frame.activeBitmap ?: return
            if (curBmp.isRecycled || chars.isEmpty() || sel.selStartChar < 0 || sel.selEndChar < 0) return
            val minC = minOf(sel.selStartChar, sel.selEndChar).coerceIn(0, chars.lastIndex)
            val maxC = maxOf(sel.selStartChar, sel.selEndChar).coerceIn(0, chars.lastIndex)
            val curBufW = curBmp.width.toFloat()
            val curBufH = curBmp.height.toFloat()
            val quads = (minC..maxC).map { resolveCharScreenQuad(chars[it], curBufW, curBufH) }
            val rects = quads.map { it.boundingRectF() }
            val (handleMinY, handleMaxY) = computeOrientedHandlesVerticalBounds(
                startQuad = quads.first(),
                startIsRtl = chars[minC].isRtl,
                endQuad = quads.last(),
                endIsRtl = chars[maxC].isRtl,
                handleRadiusPx = 9.dp.toPx()
            )
            val local = computeSelectionMenuAnchorRect(rects, screenW, screenH, handleMinY, handleMaxY)
            ctx.selectionMenu.show(
                rectInRoot = local.translate(ctx.rootOffset()),
                menuActions = SelectionMenuActions(
                    selectedText = {
                        val now = ctrl.selection
                        buildOcrSelectionText(now.ocrChars, now.selStartChar, now.selEndChar)
                    },
                    onCopy = ctx.onCopySelection,
                    onSelectAll = {
                        val all = ctrl.selection.ocrChars
                        if (all.isNotEmpty()) {
                            updateCharRange(0, all.lastIndex)
                            showCharSelectionMenu()
                        }
                    },
                    onFindInDocument = ctx.onFindInDocument
                )
            )
        }

        fun extendSelectionTo(screenPos: Offset): Boolean {
            val anchor = anchorRange ?: return false
            val chars = ctrl.selection.ocrChars
            val curBmp = ctrl.frame.activeBitmap
            if (chars.isEmpty() || curBmp == null || curBmp.isRecycled) return false
            val sel = ctrl.selection
            val prefLine = chars.getOrNull(if (sel.selEndChar > anchor.last) sel.selEndChar else sel.selStartChar)?.lineIndex ?: -1
            val idx = findCharIndexAt(
                targetX = screenPos.x,
                targetY = screenPos.y,
                chars = chars,
                quadResolver = { ch -> resolveCharScreenQuad(ch, curBmp.width.toFloat(), curBmp.height.toFloat()) },
                preferredLineIndex = prefLine
            )
            if (idx < 0) return false
            val (newStart, newEnd) = if (idx < anchor.first) idx to anchor.last else anchor.first to maxOf(idx, anchor.last)
            if (newStart == sel.selStartChar && newEnd == sel.selEndChar) return false
            updateCharRange(newStart, newEnd)
            return true
        }

        val longPressJob = ctx.coroutineScope.launch {
            delay(longPressTimeout)
            val fr = ctrl.frame
            val curBmp = fr.activeBitmap
            if (panStarted || pinchStarted || isDraggingLeftHandle || isDraggingRightHandle ||
                ctx.flags.is3D || curBmp == null || curBmp.isRecycled
            ) {
                return@launch
            }
            val placement = computeBitmapPlacement(curBmp)
            val bmpX = (downScreenPos.x - placement[0]) / placement[4]
            val bmpY = (downScreenPos.y - placement[1]) / placement[5]

            if (ctx.flags.isSpreadsheet) {
                val tr = ctrl.transform
                val cellRange = SpreadsheetCoordinateUtils.calculateCellRange(
                    minX = bmpX, maxX = bmpX,
                    minY = bmpY, maxY = bmpY,
                    scale = tr.scale, fontScaleMultiplier = 1f,
                    offsetX = tr.offset.x, offsetY = tr.offset.y,
                    viewportWidth = bufW, docWidth = gestureDocW,
                    viewportHeight = bufH, docHeight = gestureDocH,
                    customColWidthsPx = gestureColWidths,
                    customRowHeightsPx = gestureRowHeights
                )
                ctx.selectionMenu.hide()
                updateSheetRange(cellRange.startRow, cellRange.startCol, cellRange.endRow, cellRange.endCol)
                setDragPoints(downScreenPos, downScreenPos)
                isLongPressActive = true
                ctx.haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                return@launch
            }
            if (ctx.session.isCopyRestricted) return@launch

            isLongPressActive = true
            ctx.selectionMenu.hide()
            ctx.haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            setDragPoints(downScreenPos, downScreenPos)

            val chars = acquireCharsForLongPress(curBmp, fr, bmpX, bmpY, gestureDocW, gestureDocH)
            val liveBmp = ctrl.frame.activeBitmap
            if (chars.isEmpty() || liveBmp == null || liveBmp.isRecycled) {
                if (gestureEnded) setDragPoints(null, null)
                return@launch
            }
            val maxHitDist = maxOf(screenW, screenH) * 0.25f
            val startIdx = findCharIndexAt(
                targetX = downScreenPos.x,
                targetY = downScreenPos.y,
                chars = chars,
                quadResolver = { ch -> resolveCharScreenQuad(ch, liveBmp.width.toFloat(), liveBmp.height.toFloat()) },
                maxDistance = maxHitDist
            )
            if (startIdx < 0) {
                if (gestureEnded) setDragPoints(null, null)
                return@launch
            }
            val wordRange = findWordRangeAt(startIdx, chars)
            anchorRange = wordRange
            updateCharRange(wordRange.first, wordRange.last)
            if ((latestScreenPos - downScreenPos).getDistance() > touchSlop) {
                extendSelectionTo(latestScreenPos)
            }
            if (gestureEnded) {
                showCharSelectionMenu()
            }
        }

        do {
            val event = awaitPointerEvent(PointerEventPass.Main)
            val pointerCount = event.changes.count { it.pressed }
            val curChange = event.changes.firstOrNull { it.pressed } ?: event.changes.first()
            val curScreenPos = curChange.position

            if (pointerCount > 1 || panStarted) {
                longPressJob.cancel()
            }

            if (pointerCount > 1) {
                pinchStarted = true
                isLongPressActive = false
                isDraggingLeftHandle = false
                isDraggingRightHandle = false
                setDragPoints(null, null)
            }

            val curBmp = ctrl.frame.activeBitmap
            val selSnap = ctrl.selection
            charsNow = selSnap.ocrChars

            if (isDraggingLeftHandle || isDraggingRightHandle) {
                curChange.consume()
                setDragPoints(curScreenPos, curScreenPos)
                if (curBmp != null && !curBmp.isRecycled) {
                    val placement = computeBitmapPlacement(curBmp)
                    val bmpX = (curScreenPos.x - placement[0]) / placement[4]
                    val bmpY = (curScreenPos.y - placement[1]) / placement[5]

                    if (ctx.flags.isSpreadsheet) {
                        val tr = ctrl.transform
                        val cellRange = SpreadsheetCoordinateUtils.calculateCellRange(
                            minX = bmpX, maxX = bmpX,
                            minY = bmpY, maxY = bmpY,
                            scale = tr.scale, fontScaleMultiplier = 1f,
                            offsetX = tr.offset.x, offsetY = tr.offset.y,
                            viewportWidth = bufW, docWidth = gestureDocW,
                            viewportHeight = bufH, docHeight = gestureDocH,
                            customColWidthsPx = gestureColWidths,
                            customRowHeightsPx = gestureRowHeights
                        )
                        if (isDraggingLeftHandle) {
                            if (cellRange.startRow != selSnap.sheetSelStartRow || cellRange.startCol != selSnap.sheetSelStartCol) {
                                updateSheetRange(cellRange.startRow, cellRange.startCol, selSnap.sheetSelEndRow, selSnap.sheetSelEndCol)
                                ctx.haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        } else {
                            if (cellRange.endRow != selSnap.sheetSelEndRow || cellRange.endCol != selSnap.sheetSelEndCol) {
                                updateSheetRange(selSnap.sheetSelStartRow, selSnap.sheetSelStartCol, cellRange.endRow, cellRange.endCol)
                                ctx.haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        }
                    } else if (charsNow.isNotEmpty()) {
                        val sNow = selSnap.selStartChar
                        val eNow = selSnap.selEndChar
                        val activeIdx = if (isDraggingLeftHandle) sNow else eNow
                        val prefLine = charsNow.getOrNull(activeIdx)?.lineIndex ?: -1
                        val probePos = curScreenPos + handleDragOffset
                        val newCharIdx = findCharIndexAt(
                            targetX = probePos.x,
                            targetY = probePos.y,
                            chars = charsNow,
                            quadResolver = { ch -> resolveCharScreenQuad(ch, curBmp.width.toFloat(), curBmp.height.toFloat()) },
                            preferredLineIndex = prefLine
                        )

                        if (newCharIdx >= 0) {
                            fun edgeMidpointForHandle(chIdx: Int, isStartHandle: Boolean): Offset {
                                val ch = charsNow[chIdx]
                                val q = resolveCharScreenQuad(ch, curBmp.width.toFloat(), curBmp.height.toFloat())
                                val useRightEdge = (isStartHandle && ch.isRtl) || (!isStartHandle && !ch.isRtl)
                                return if (useRightEdge) {
                                    Offset((q.trX + q.brX) * 0.5f, (q.trY + q.brY) * 0.5f)
                                } else {
                                    Offset((q.tlX + q.blX) * 0.5f, (q.tlY + q.blY) * 0.5f)
                                }
                            }
                            if (isDraggingLeftHandle) {
                                if (newCharIdx > eNow) {
                                    updateCharRange(eNow, newCharIdx)
                                    isDraggingLeftHandle = false
                                    isDraggingRightHandle = true
                                    handleDragOffset = edgeMidpointForHandle(newCharIdx, isStartHandle = false) - curScreenPos
                                    ctx.haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                } else if (newCharIdx != sNow) {
                                    val dirFlipped = charsNow[newCharIdx].isRtl != charsNow.getOrNull(sNow)?.isRtl
                                    updateCharRange(newCharIdx, eNow)
                                    if (dirFlipped) {
                                        handleDragOffset = edgeMidpointForHandle(newCharIdx, isStartHandle = true) - curScreenPos
                                    }
                                    ctx.haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                            } else {
                                if (newCharIdx < sNow) {
                                    updateCharRange(newCharIdx, sNow)
                                    isDraggingRightHandle = false
                                    isDraggingLeftHandle = true
                                    handleDragOffset = edgeMidpointForHandle(newCharIdx, isStartHandle = true) - curScreenPos
                                    ctx.haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                } else if (newCharIdx != eNow) {
                                    val dirFlipped = charsNow[newCharIdx].isRtl != charsNow.getOrNull(eNow)?.isRtl
                                    updateCharRange(sNow, newCharIdx)
                                    if (dirFlipped) {
                                        handleDragOffset = edgeMidpointForHandle(newCharIdx, isStartHandle = false) - curScreenPos
                                    }
                                    ctx.haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                            }
                        }
                    }
                }
            } else if (isLongPressActive) {
                curChange.consume()
                latestScreenPos = curScreenPos
                setDragPoints(curScreenPos, curScreenPos)
                if (!ctx.flags.isSpreadsheet) {
                    if ((curScreenPos - downScreenPos).getDistance() > touchSlop && extendSelectionTo(curScreenPos)) {
                        ctx.haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    }
                } else if ((curScreenPos - downScreenPos).getDistance() > touchSlop &&
                    curBmp != null && !curBmp.isRecycled
                ) {
                    val placement = computeBitmapPlacement(curBmp)
                    val bmpX = (curScreenPos.x - placement[0]) / placement[4]
                    val bmpY = (curScreenPos.y - placement[1]) / placement[5]

                    if (ctx.flags.isSpreadsheet) {
                        val tr = ctrl.transform
                        val cellRange = SpreadsheetCoordinateUtils.calculateCellRange(
                            minX = bmpX, maxX = bmpX,
                            minY = bmpY, maxY = bmpY,
                            scale = tr.scale, fontScaleMultiplier = 1f,
                            offsetX = tr.offset.x, offsetY = tr.offset.y,
                            viewportWidth = bufW, docWidth = gestureDocW,
                            viewportHeight = bufH, docHeight = gestureDocH,
                            customColWidthsPx = gestureColWidths,
                            customRowHeightsPx = gestureRowHeights
                        )
                        if (cellRange.endRow != selSnap.sheetSelEndRow || cellRange.endCol != selSnap.sheetSelEndCol) {
                            updateSheetRange(selSnap.sheetSelStartRow, selSnap.sheetSelStartCol, cellRange.endRow, cellRange.endCol)
                            ctx.haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                    }
                }
            } else {
                val zoomChange = event.calculateZoom()
                val panChange = event.calculatePan()
                accPanX += panChange.x
                accPanY += panChange.y

                val totalPanDist = Offset(accPanX, accPanY).getDistance()
                if (zoomChange != 1f || totalPanDist > touchSlop) {
                    panStarted = true
                    longPressJob.cancel()
                    ctx.selectionMenu.hide()
                }

                if (panStarted) {
                    if (ctx.flags.is3D) {
                        val orb = ctrl.orbit3d
                        val tr = ctrl.transform
                        val oldScale = tr.scale
                        val maxScale = if (orb.is2dMode) 40f else 16f
                        val nextScale = (oldScale * zoomChange).coerceIn(0.2f, maxScale)
                        val viewW = size.width.toFloat().coerceAtLeast(1f)
                        val viewH = size.height.toFloat().coerceAtLeast(1f)
                        val deltaNdcX = panChange.x * 2f / viewW
                        val deltaNdcY = panChange.y * 2f / viewH
                        val maxPan = maxOf(1.2f, nextScale * 1.35f)
                        if (orb.is2dMode || pinchStarted) {
                            val centroidScreen = event.calculateCentroid(useCurrent = false)
                            val scaleRatio = if (oldScale > 1e-4f) nextScale / oldScale else 1f
                            val rawPanX: Float
                            val rawPanY: Float
                            if (centroidScreen != Offset.Unspecified && abs(scaleRatio - 1f) > 1e-5f) {
                                val cNdcX = (centroidScreen.x / viewW) * 2f - 1f
                                val cNdcY = (centroidScreen.y / viewH) * 2f - 1f
                                rawPanX = cNdcX + deltaNdcX - (cNdcX - orb.panX) * scaleRatio
                                rawPanY = cNdcY + deltaNdcY - (cNdcY - orb.panY) * scaleRatio
                            } else {
                                rawPanX = orb.panX + deltaNdcX
                                rawPanY = orb.panY + deltaNdcY
                            }
                            ctrl.updateOrbit3d { cur ->
                                cur.copy(
                                    panX = rawPanX.coerceIn(-maxPan, maxPan),
                                    panY = rawPanY.coerceIn(-maxPan, maxPan)
                                )
                            }
                            ctrl.updateTransform { it.copy(scale = nextScale) }
                        } else {
                            ctrl.updateOrbit3d { cur ->
                                cur.copy(
                                    yaw = (cur.yaw + panChange.x * 0.45f) % 360f,
                                    pitch = (cur.pitch - panChange.y * 0.45f).coerceIn(-89f, 89f)
                                )
                            }
                            ctrl.updateTransform { it.copy(scale = nextScale) }
                        }
                    } else {
                        val tr = ctrl.transform
                        val oldScale = tr.scale
                        val minAllowedScale = if (ctx.flags.isGraphicSession) 0.78f else 1f
                        val maxAllowedScale = if (ctx.flags.isSpreadsheet) 4f else 8f
                        val nextScale = (oldScale * zoomChange).coerceIn(minAllowedScale, maxAllowedScale)
                        val centroidScreen = event.calculateCentroid(useCurrent = false)
                        val centroidBuf = if (centroidScreen != Offset.Unspecified) {
                            Offset(centroidScreen.x * screenToBufX, centroidScreen.y * screenToBufY)
                        } else {
                            Offset.Unspecified
                        }
                        val panChangeBuf = Offset(panChange.x * screenToBufX, panChange.y * screenToBufY)
                        val anchoredRawOffset = calculateCentroidAnchoredOffset(
                            currentOffset = tr.offset,
                            panChange = panChangeBuf,
                            oldScale = oldScale,
                            newScale = nextScale,
                            centroid = centroidBuf,
                            viewportCenter = viewportCenterBuf,
                            isSpreadsheet = ctx.flags.isTableBoundedLayout
                        )
                        val clampedOffset = clampCanvasOffset(
                            rawOffset = anchoredRawOffset,
                            scale = nextScale,
                            isSpreadsheet = ctx.flags.isTableBoundedLayout,
                            isHorizontalLayout = ctx.flags.isHorizontalLayout,
                            docWidth = gestureDocW,
                            docHeight = gestureDocH,
                            viewportWidth = bufW,
                            viewportHeight = bufH
                        )
                        ctrl.updateTransform { it.copy(scale = nextScale, offset = clampedOffset) }
                    }

                    event.changes.forEach { change ->
                        if (change.positionChanged()) {
                            velocityTracker.addPosition(change.uptimeMillis, change.position)
                            change.consume()
                        }
                    }
                }
            }
        } while (event.changes.any { it.pressed })

        gestureEnded = true
        if (!isLongPressActive || ctx.flags.isSpreadsheet) {
            longPressJob.cancel()
        }
        setDragPoints(null, null)
        ctrl.updateTransform { tr ->
            if (!ctx.flags.is3D && tr.scale < 1.0f) {
                tr.copy(isGestureActive = false, scale = 1.0f, offset = Offset.Zero)
            } else {
                tr.copy(isGestureActive = false)
            }
        }

        val endBmp = ctrl.frame.activeBitmap
        val endSel = ctrl.selection
        val curChars = endSel.ocrChars

        if (isDraggingLeftHandle || isDraggingRightHandle || isLongPressActive) {
            if (ctx.flags.isSpreadsheet && endSel.sheetSelStartRow >= 0 && endSel.sheetSelStartCol >= 0) {
                val r0 = minOf(endSel.sheetSelStartRow, endSel.sheetSelEndRow).coerceAtLeast(0)
                val c0 = minOf(endSel.sheetSelStartCol, endSel.sheetSelEndCol).coerceAtLeast(0)
                val r1 = maxOf(endSel.sheetSelStartRow, endSel.sheetSelEndRow).coerceAtLeast(r0)
                val c1 = maxOf(endSel.sheetSelStartCol, endSel.sheetSelEndCol).coerceAtLeast(c0)
                updateSheetRange(r0, c0, r1, c1)
                ctx.selectionMenu.hide()
            } else if (!ctx.session.isCopyRestricted && endSel.selStartChar >= 0 && endSel.selEndChar >= 0 &&
                curChars.isNotEmpty() && endBmp != null && !endBmp.isRecycled
            ) {
                val minC = minOf(endSel.selStartChar, endSel.selEndChar).coerceIn(0, curChars.size - 1)
                val maxC = maxOf(endSel.selStartChar, endSel.selEndChar).coerceIn(0, curChars.size - 1)
                updateCharRange(minC, maxC)
                showCharSelectionMenu()
            }
        } else if (!panStarted && !pinchStarted) {
            ctx.focusManager.clearFocus()
            var handledFilterHeaderTap = false
            if (ctx.flags.isSpreadsheet && !hadPreviousSheetSelection && endBmp != null && !endBmp.isRecycled) {
                val filterRange = ctx.spreadsheetFilterRange()
                val onTapFilter = ctx.onSpreadsheetFilterHeaderTap
                if (filterRange != null && onTapFilter != null) {
                    val placement = computeBitmapPlacement(endBmp)
                    val bmpX = (downScreenPos.x - placement[0]) / placement[4]
                    val bmpY = (downScreenPos.y - placement[1]) / placement[5]
                    val tr = ctrl.transform
                    val zoom = tr.scale.coerceIn(0.5f, 4f)
                    val headerW = SpreadsheetCoordinateUtils.BASE_HEADER_WIDTH * zoom
                    val headerH = SpreadsheetCoordinateUtils.BASE_HEADER_HEIGHT * zoom
                    if (bmpX >= headerW && bmpY >= headerH) {
                        val colCount = SpreadsheetCoordinateUtils.resolveColumnCount(
                            docWidth = gestureDocW,
                            customColWidthsPx = gestureColWidths,
                            minRequiredCols = filterRange.endCol + 1
                        )
                        val colOffsets = SpreadsheetCoordinateUtils.computeScaledColumnOffsets(
                            colCount = colCount,
                            customColWidthsPx = gestureColWidths,
                            viewportWidth = if (bufW > SpreadsheetCoordinateUtils.BASE_HEADER_WIDTH &&
                                (gestureDocW > SpreadsheetCoordinateUtils.BASE_HEADER_WIDTH || gestureColWidths != null)
                            ) bufW else 0f,
                            zoom = zoom
                        )
                        val rowsKnown = gestureRowHeights != null && gestureRowHeights.isNotEmpty()
                        val rowCount = if (rowsKnown) gestureRowHeights.size else if (gestureDocH > SpreadsheetCoordinateUtils.BASE_HEADER_HEIGHT) {
                            ((gestureDocH - SpreadsheetCoordinateUtils.BASE_HEADER_HEIGHT) / SpreadsheetCoordinateUtils.BASE_CELL_HEIGHT).roundToInt().coerceAtLeast(1)
                        } else {
                            1
                        }
                        val rowOffs = if (rowsKnown) SpreadsheetCoordinateUtils.rowOffsets(rowCount, gestureRowHeights) else null
                        val totalTableW = headerW + colOffsets[colCount]
                        val totalTableH = headerH + (rowOffs?.get(rowCount)?.times(zoom) ?: (rowCount * SpreadsheetCoordinateUtils.BASE_CELL_HEIGHT * zoom))
                        val effX = (-tr.offset.x).coerceIn(0f, (totalTableW - bufW).coerceAtLeast(0f))
                        val effY = (-tr.offset.y).coerceIn(0f, (totalTableH - bufH).coerceAtLeast(0f))
                        val contentX = (bmpX - headerW) + effX
                        val contentY = (bmpY - headerH) + effY
                        val headerRowTop = rowOffs?.getOrNull(filterRange.startRow)?.times(zoom)
                            ?: (filterRange.startRow * SpreadsheetCoordinateUtils.BASE_CELL_HEIGHT * zoom)
                        val headerRowBot = rowOffs?.getOrNull(filterRange.startRow + 1)?.times(zoom)
                            ?: ((filterRange.startRow + 1) * SpreadsheetCoordinateUtils.BASE_CELL_HEIGHT * zoom)
                        if (contentX >= 0f && contentX < colOffsets[colCount] &&
                            contentY >= headerRowTop && contentY < headerRowBot
                        ) {
                            val tappedCol = SpreadsheetCoordinateUtils.findColumnAtContentX(colOffsets, contentX)
                            if (tappedCol in filterRange.startCol..filterRange.endCol &&
                                contentX >= colOffsets[tappedCol] && contentX < colOffsets[tappedCol + 1]
                            ) {
                                onTapFilter(tappedCol)
                                ctrl.updateSelection { it.copy(lastTapTimeMs = 0L, lastTapPosition = downScreenPos) }
                                handledFilterHeaderTap = true
                            }
                        }
                    }
                }
            }
            val nowMs = System.currentTimeMillis()
            if (handledFilterHeaderTap) {
                if (ctrl.search.isDropdownExpanded) {
                    ctrl.updateSearch { it.copy(isDropdownExpanded = false) }
                }
            } else if (!hadPreviousCharSelection && !hadPreviousSheetSelection &&
                nowMs - endSel.lastTapTimeMs in 40L..320L &&
                (downScreenPos - endSel.lastTapPosition).getDistance() < 48.dp.toPx()
            ) {
                val tr = ctrl.transform
                val oldScale = tr.scale
                if (ctx.flags.is3D) {
                    val orb = ctrl.orbit3d
                    val targetScale = if (oldScale > 1.15f) 1.0f else 2.5f
                    val viewW = size.width.toFloat().coerceAtLeast(1f)
                    val viewH = size.height.toFloat().coerceAtLeast(1f)
                    val maxPan = maxOf(1.2f, targetScale * 1.35f)
                    val nextPanX: Float
                    val nextPanY: Float
                    if (targetScale <= 1.02f) {
                        nextPanX = 0f
                        nextPanY = 0f
                    } else {
                        val ratio = if (oldScale > 1e-4f) targetScale / oldScale else 1f
                        val cNdcX = (downScreenPos.x / viewW) * 2f - 1f
                        val cNdcY = (downScreenPos.y / viewH) * 2f - 1f
                        nextPanX = (cNdcX - (cNdcX - orb.panX) * ratio).coerceIn(-maxPan, maxPan)
                        nextPanY = (cNdcY - (cNdcY - orb.panY) * ratio).coerceIn(-maxPan, maxPan)
                    }
                    ctrl.updateOrbit3d { it.copy(panX = nextPanX, panY = nextPanY) }
                    ctrl.updateTransform { it.copy(scale = targetScale) }
                } else {
                    val targetScale = if (oldScale > 1.15f) 1.0f else if (ctx.flags.isTableBoundedLayout) 2.0f else 2.5f
                    val targetOffset = if (targetScale <= 1.02f && !ctx.flags.isTableBoundedLayout) {
                        Offset.Zero
                    } else {
                        val tapBuf = Offset(downScreenPos.x * screenToBufX, downScreenPos.y * screenToBufY)
                        val rawAnchored = calculateCentroidAnchoredOffset(
                            currentOffset = tr.offset,
                            panChange = Offset.Zero,
                            oldScale = oldScale,
                            newScale = targetScale,
                            centroid = tapBuf,
                            viewportCenter = viewportCenterBuf,
                            isSpreadsheet = ctx.flags.isTableBoundedLayout
                        )
                        clampCanvasOffset(
                            rawOffset = rawAnchored,
                            scale = targetScale,
                            isSpreadsheet = ctx.flags.isTableBoundedLayout,
                            isHorizontalLayout = ctx.flags.isHorizontalLayout,
                            docWidth = gestureDocW,
                            docHeight = gestureDocH,
                            viewportWidth = bufW,
                            viewportHeight = bufH
                        )
                    }
                    ctrl.updateTransform { it.copy(scale = targetScale, offset = targetOffset) }
                }
                ctrl.updateSelection { it.copy(lastTapTimeMs = 0L, lastTapPosition = downScreenPos) }
            } else {
                ctrl.updateSelection { it.copy(lastTapTimeMs = nowMs, lastTapPosition = downScreenPos) }
                if (hadPreviousCharSelection || hadPreviousSheetSelection || endSel.selStartChar >= 0 || endSel.sheetSelStartRow >= 0) {
                    ctrl.clearSelectionFields()
                    ctx.selectionMenu.hide()
                }
                if (ctrl.search.isDropdownExpanded) {
                    ctrl.updateSearch { it.copy(isDropdownExpanded = false) }
                }
            }
        } else if (panStarted && !ctx.flags.is3D) {
            val swipeThreshold = 85f
            val tr = ctrl.transform
            val curPage = tr.currentPage
            val totPages = tr.totalPages
            if (!pinchStarted && totPages > 1 && tr.scale <= 1.02f && !ctx.flags.isTableBoundedLayout) {
                when {
                    ctx.flags.isPresentation -> {
                        if (accPanX < -swipeThreshold && curPage < totPages - 1) {
                            ctx.onNavigateToPage(curPage + 1)
                        } else if (accPanX > swipeThreshold && curPage > 0) {
                            ctx.onNavigateToPage(curPage - 1)
                        }
                    }
                    else -> {
                        if ((accPanY < -swipeThreshold || accPanX < -swipeThreshold * 1.15f) && curPage < totPages - 1) {
                            ctx.onNavigateToPage(curPage + 1)
                        } else if ((accPanY > swipeThreshold || accPanX > swipeThreshold * 1.15f) && curPage > 0) {
                            ctx.onNavigateToPage(curPage - 1)
                        }
                    }
                }
            }

            if (tr.scale > 1.02f || ctx.flags.isTableBoundedLayout) {
                val v: Velocity = velocityTracker.calculateVelocity()
                val initialVel = Offset(v.x * screenToBufX, v.y * screenToBufY)
                if (initialVel.getDistance() > 250f) {
                    ctx.coroutineScope.launch {
                        ctx.flingAnimatable.snapTo(ctrl.transform.offset)
                        ctx.flingAnimatable.animateDecay(initialVel, decay) {
                            ctrl.updateTransform { curTr ->
                                curTr.copy(
                                    offset = clampCanvasOffset(
                                        rawOffset = value,
                                        scale = curTr.scale,
                                        isSpreadsheet = ctx.flags.isTableBoundedLayout,
                                        isHorizontalLayout = ctx.flags.isHorizontalLayout,
                                        docWidth = gestureDocW,
                                        docHeight = gestureDocH,
                                        viewportWidth = bufW,
                                        viewportHeight = bufH
                                    )
                                )
                            }
                        }
                    }
                }
            } else {
                ctrl.updateTransform { it.copy(offset = Offset.Zero) }
            }
        }
    }
}
