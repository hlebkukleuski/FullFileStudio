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

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.hlebkukleuski.fullfilestudio.core.engine.DocumentSession
import me.hlebkukleuski.fullfilestudio.ocr.PaddleOcrManager
import me.hlebkukleuski.fullfilestudio.ui.icons.AppIcons
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppPalette
import me.hlebkukleuski.fullfilestudio.ui.theme.LocalAppStrings

@Composable
internal fun ReflowDocumentViewport(
    session: DocumentSession,
    structuredDoc: StructuredReflowDocument,
    currentRange: IntRange,
    pageText: String,
    previousReflowText: AnnotatedString?,
    pageTableRows: List<TableRowLayoutMeta>,
    reflowTextStyle: TextStyle,
    normalReflowTextColor: Color,
    currentPage: Int,
    totalPages: Int,
    pageTransitionProgress: Float,
    pageTransitionDirection: Int,
    activeBitmap: Bitmap?,
    renderVersion: Int,
    activeReflowIllustrationIndex: Int,
    activeReflowIllustrationIndices: List<Int>,
    selectedReflowIllustrationPos: Int,
    onSelectIllustrationPos: (Int) -> Unit,
    activeSearchHighlightPage: Int,
    activeSearchHighlightStart: Int,
    activeSearchHighlightEnd: Int,
    searchHighlightAlpha: Float,
    textLayoutResult: TextLayoutResult?,
    onTextLayout: (TextLayoutResult) -> Unit,
    textSelStart: Int,
    textSelEnd: Int,
    onUpdateTextSelection: (Int, Int) -> Unit,
    onUpdateDragPoint: (Offset?, Offset?) -> Unit,
    fontScaleMultiplier: Float,
    onUpdateFontScale: (Float) -> Unit,
    lastTapTimeMs: Long,
    lastTapPosition: Offset,
    onUpdateLastTap: (Long, Offset) -> Unit,
    isSearchDropdownExpanded: Boolean,
    onDismissSearchDropdown: () -> Unit,
    onCopySelection: (String) -> Unit,
    selectionMenu: SelectionActionMenu,
    rootOffset: () -> Offset,
    onFindInDocument: (String) -> Unit,
    onNavigateToPage: (Int) -> Unit,
    paddingHorizPx: Float,
    paddingVertPx: Float,
    modifier: Modifier = Modifier,
    preferredLanguageCode: String = "",
    ocrDispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    val palette = LocalAppPalette.current
    val strings = LocalAppStrings.current
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val haptic = LocalHapticFeedback.current

    val latestPageText by rememberUpdatedState(pageText)
    val latestPreferredLangCode by rememberUpdatedState(preferredLanguageCode)
    val latestPageTableRows by rememberUpdatedState(pageTableRows)
    val latestTotalPages by rememberUpdatedState(totalPages)
    val latestTextLayout by rememberUpdatedState(textLayoutResult)
    val latestTextSelStart by rememberUpdatedState(textSelStart)
    val latestTextSelEnd by rememberUpdatedState(textSelEnd)
    val latestFontScale by rememberUpdatedState(fontScaleMultiplier)
    val latestLastTapMs by rememberUpdatedState(lastTapTimeMs)
    val latestLastTapPos by rememberUpdatedState(lastTapPosition)
    val latestDropdownExpanded by rememberUpdatedState(isSearchDropdownExpanded)

    Box(modifier = modifier.fillMaxSize()) {
        if (previousReflowText != null && pageTransitionProgress < 0.999f) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        translationY = -pageTransitionDirection * size.height * pageTransitionProgress
                        alpha = (1f - pageTransitionProgress * 0.35f).coerceIn(0f, 1f)
                    }
                    .padding(horizontal = 20.dp, vertical = 14.dp)
            ) {
                Text(
                    text = previousReflowText,
                    style = reflowTextStyle,
                    softWrap = true,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    translationY = if (pageTransitionProgress < 0.999f) {
                        pageTransitionDirection * size.height * (1f - pageTransitionProgress)
                    } else {
                        0f
                    }
                }
                .padding(horizontal = 20.dp, vertical = 14.dp)
        ) {
            if (activeReflowIllustrationIndex >= 0 && activeBitmap != null && !activeBitmap.isRecycled) {
                renderVersion.hashCode()
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp, max = 260.dp)
                        .padding(bottom = 12.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(palette.surfaceElevated)
                        .border(1.dp, palette.border, RoundedCornerShape(12.dp))
                        .pointerInput(activeBitmap, session.isCopyRestricted) {
                            detectTapGestures(
                                onLongPress = {
                                    if (session.isCopyRestricted || activeBitmap.isRecycled) return@detectTapGestures
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    val bmpCopy = try {
                                        activeBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                    } catch (_: Throwable) {
                                        null
                                    } ?: return@detectTapGestures
                                    coroutineScope.launch {
                                        val recognized = withContext(ocrDispatcher) {
                                            try {
                                                val payload = PaddleOcrManager.recognize(
                                                    bitmap = bmpCopy,
                                                    pageTextHint = "",
                                                    zoomPermille = 1000,
                                                    tileX = 0,
                                                    tileY = 0,
                                                    docWidth = bmpCopy.width.toFloat(),
                                                    docHeight = bmpCopy.height.toFloat(),
                                                    preferredLanguageCode = latestPreferredLangCode
                                                )
                                                payload.lines.joinToString("\n") { it.text }.trim()
                                            } finally {
                                                if (!bmpCopy.isRecycled) bmpCopy.recycle()
                                            }
                                        }
                                        if (recognized.isNotBlank()) {
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            cm?.setPrimaryClip(ClipData.newPlainText("Illustration OCR", recognized))
                                            Toast.makeText(context, "${strings.copyActionButton}: ${recognized.take(40)}", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }
                            )
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        bitmap = activeBitmap.asImageBitmap(),
                        contentDescription = strings.illustrationDescription,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 108.dp, max = 248.dp)
                            .padding(6.dp)
                    )

                    if (activeReflowIllustrationIndices.size > 1) {
                        Row(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(8.dp)
                                .background(palette.surface.copy(alpha = 0.88f), RoundedCornerShape(12.dp))
                                .border(1.dp, palette.border, RoundedCornerShape(12.dp))
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .sizeIn(minWidth = 40.dp, minHeight = 40.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        onSelectIllustrationPos(
                                            (selectedReflowIllustrationPos - 1 + activeReflowIllustrationIndices.size) %
                                                activeReflowIllustrationIndices.size
                                        )
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = AppIcons.ChevronLeft,
                                    contentDescription = strings.backButton,
                                    tint = palette.accent,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Icon(
                                imageVector = AppIcons.Image,
                                contentDescription = null,
                                tint = palette.primaryText,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = "${selectedReflowIllustrationPos + 1}/${activeReflowIllustrationIndices.size}",
                                color = palette.primaryText,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 4.dp)
                            )
                            Box(
                                modifier = Modifier
                                    .sizeIn(minWidth = 40.dp, minHeight = 40.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        onSelectIllustrationPos(
                                            (selectedReflowIllustrationPos + 1) % activeReflowIllustrationIndices.size
                                        )
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = AppIcons.ChevronRight,
                                    contentDescription = strings.nextIllustrationAction,
                                    tint = palette.accent,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .drawWithContent {
                        val layout = latestTextLayout
                        val curText = latestPageText
                        val tableRows = latestPageTableRows

                        if (layout != null && curText.isNotEmpty() && tableRows.isNotEmpty()) {
                            val tableHeaderBg = if (palette.isDark) Color(0xFF232638) else Color(0xFFE6EBF4)
                            val tableCellBg = if (palette.isDark) Color(0xFF1A1B26) else Color(0xFFFDFEFF)
                            val tableBorderCol = palette.border

                            for (rowMeta in tableRows) {
                                val sOff = rowMeta.charStart.coerceIn(0, curText.length - 1)
                                val eOff = (rowMeta.charEndExclusive - 1).coerceIn(sOff, curText.length - 1)
                                val startLine = layout.getLineForOffset(sOff)
                                val endLine = layout.getLineForOffset(eOff)
                                val rowTop = (layout.getLineTop(startLine) - 2f).coerceAtLeast(0f)
                                val rowBot = layout.getLineBottom(endLine) + 2f
                                val rowWidth = size.width

                                drawRect(
                                    color = if (rowMeta.isHeaderRow) tableHeaderBg else tableCellBg,
                                    topLeft = Offset(0f, rowTop),
                                    size = Size(rowWidth, (rowBot - rowTop).coerceAtLeast(4f))
                                )
                                drawRect(
                                    color = tableBorderCol,
                                    topLeft = Offset(0f, rowTop),
                                    size = Size(rowWidth, (rowBot - rowTop).coerceAtLeast(4f)),
                                    style = Stroke(width = 1.5f)
                                )

                                for (sepOff in rowMeta.separatorOffsets) {
                                    if (sepOff in 0 until curText.length) {
                                        val sepBox = layout.getBoundingBox(sepOff)
                                        val sepX = sepBox.center.x
                                        drawLine(
                                            color = tableBorderCol,
                                            start = Offset(sepX, rowTop),
                                            end = Offset(sepX, rowBot),
                                            strokeWidth = 1.5f
                                        )
                                    }
                                }
                            }
                        }

                        if (activeSearchHighlightPage == currentPage &&
                            searchHighlightAlpha > 0.005f &&
                            activeSearchHighlightStart >= 0 &&
                            activeSearchHighlightEnd > activeSearchHighlightStart &&
                            layout != null &&
                            curText.isNotEmpty()
                        ) {
                            val hStart = activeSearchHighlightStart.coerceIn(0, curText.length - 1)
                            val hEnd = activeSearchHighlightEnd.coerceIn(hStart + 1, curText.length)
                            val highlightPath = layout.getPathForRange(hStart, hEnd)
                            val bgTargetColor = lerp(palette.canvasBackground, Color(0xFFFFEB3B), searchHighlightAlpha)
                            drawPath(path = highlightPath, color = bgTargetColor)
                        }

                        drawContent()

                        if (textSelStart >= 0 && textSelEnd >= 0 && layout != null && curText.isNotEmpty()) {
                            val minO = minOf(textSelStart, textSelEnd).coerceIn(0, curText.length - 1)
                            val maxO = maxOf(textSelStart, textSelEnd).coerceIn(minO, curText.length - 1)

                            val selColors = SelectionColors.resolve(
                                isDarkTheme = palette.isDark,
                                onGreenBackground = SelectionColors.isGreenArgb(palette.canvasBackground.toArgb()),
                                fillAlpha = 0.40f
                            )
                            val selPath = layout.getPathForRange(minO, (maxO + 1).coerceAtMost(curText.length))
                            drawPath(selPath, selColors.fill)

                            val handleRadius = 9.dp.toPx()
                            val handleColor = selColors.handle

                            val startBox = layout.getBoundingBox(minO)
                            val endBox = layout.getBoundingBox(maxO)
                            val startIsRtl = layout.getBidiRunDirection(minO) == ResolvedTextDirection.Rtl
                            val endIsRtl = layout.getBidiRunDirection(maxO) == ResolvedTextDirection.Rtl

                            val startAnchor = Offset(if (startIsRtl) startBox.right else startBox.left, startBox.bottom)
                            val endAnchor = Offset(if (endIsRtl) endBox.left else endBox.right, endBox.bottom)

                            drawOrientedSelectionHandle(
                                anchor = startAnchor,
                                angleDeg = 0f,
                                radiusPx = handleRadius,
                                isLeading = true,
                                isRtl = startIsRtl,
                                color = handleColor
                            )
                            drawOrientedSelectionHandle(
                                anchor = endAnchor,
                                angleDeg = 0f,
                                radiusPx = handleRadius,
                                isLeading = false,
                                isRtl = endIsRtl,
                                color = handleColor
                            )
                        }
                    }
                    .pointerInput(session) {
                        val handleHitRadiusPx = 38.dp.toPx()
                        val visualHandleRadiusPx = 9.dp.toPx()
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val downPos = down.position
                            val layout = latestTextLayout
                            val curText = latestPageText
                            val hadPreviousSelection = latestTextSelStart >= 0 && latestTextSelEnd >= 0

                            var isDraggingStart = false
                            var isDraggingEnd = false
                            var isLongPress = false

                            if (layout != null && hadPreviousSelection && curText.isNotEmpty()) {
                                val minO = minOf(latestTextSelStart, latestTextSelEnd).coerceIn(0, curText.length - 1)
                                val maxO = maxOf(latestTextSelStart, latestTextSelEnd).coerceIn(minO, curText.length - 1)
                                val startBox = layout.getBoundingBox(minO)
                                val endBox = layout.getBoundingBox(maxO)
                                val startIsRtl = layout.getBidiRunDirection(minO) == ResolvedTextDirection.Rtl
                                val endIsRtl = layout.getBidiRunDirection(maxO) == ResolvedTextDirection.Rtl

                                val startSign = if (startIsRtl) 1f else -1f
                                val endSign = if (endIsRtl) -1f else 1f
                                val startHandlePos = Offset(if (startIsRtl) startBox.right else startBox.left, startBox.bottom)
                                val startHandleCenter = Offset(startHandlePos.x + startSign * visualHandleRadiusPx, startHandlePos.y + visualHandleRadiusPx)
                                val endHandlePos = Offset(if (endIsRtl) endBox.left else endBox.right, endBox.bottom)
                                val endHandleCenter = Offset(endHandlePos.x + endSign * visualHandleRadiusPx, endHandlePos.y + visualHandleRadiusPx)

                                val distStart = minOf((downPos - startHandlePos).getDistance(), (downPos - startHandleCenter).getDistance())
                                val distEnd = minOf((downPos - endHandlePos).getDistance(), (downPos - endHandleCenter).getDistance())
                                if (distStart <= handleHitRadiusPx || distEnd <= handleHitRadiusPx) {
                                    onUpdateTextSelection(minO, maxO)
                                    if (distStart <= distEnd) {
                                        isDraggingStart = true
                                    } else {
                                        isDraggingEnd = true
                                    }
                                    selectionMenu.hide()
                                    val screenPoint = downPos + Offset(paddingHorizPx, paddingVertPx)
                                    onUpdateDragPoint(screenPoint, screenPoint)
                                }
                            }

                            var accPanX = 0f
                            var accPanY = 0f
                            var panStarted = false
                            var pinchStarted = false
                            val touchSlop = viewConfiguration.touchSlop
                            val longPressTimeout = viewConfiguration.longPressTimeoutMillis

                            val timerJob = coroutineScope.launch {
                                delay(longPressTimeout)
                                val curLayout = latestTextLayout
                                val txtNow = latestPageText
                                if (!session.isCopyRestricted && !panStarted && !pinchStarted && !isDraggingStart && !isDraggingEnd &&
                                    curLayout != null && txtNow.isNotEmpty()
                                ) {
                                    val offsetIdx = curLayout.getOffsetForPosition(downPos).coerceIn(0, txtNow.length - 1)
                                    val wordBoundary = curLayout.getWordBoundary(offsetIdx)
                                    val wStart = wordBoundary.start.coerceIn(0, txtNow.length - 1)
                                    val wEnd = (wordBoundary.end - 1).coerceIn(wStart, txtNow.length - 1)
                                    selectionMenu.hide()
                                    onUpdateTextSelection(wStart, wEnd)
                                    val screenPoint = downPos + Offset(paddingHorizPx, paddingVertPx)
                                    onUpdateDragPoint(screenPoint, screenPoint)
                                    isLongPress = true
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                }
                            }

                            do {
                                val event = awaitPointerEvent(PointerEventPass.Main)
                                val pointerCount = event.changes.count { it.pressed }
                                val curChange = event.changes.firstOrNull { it.pressed } ?: event.changes.first()
                                val curPos = curChange.position

                                if (pointerCount > 1) {
                                    timerJob.cancel()
                                    pinchStarted = true
                                    isLongPress = false
                                    isDraggingStart = false
                                    isDraggingEnd = false
                                    onUpdateDragPoint(null, null)
                                }

                                if (isDraggingStart || isDraggingEnd) {
                                    curChange.consume()
                                    val screenPoint = curPos + Offset(paddingHorizPx, paddingVertPx)
                                    onUpdateDragPoint(screenPoint, screenPoint)
                                    val curLayout = latestTextLayout
                                    val txtNow = latestPageText
                                    if (curLayout != null && txtNow.isNotEmpty()) {
                                        val newIdx = curLayout.getOffsetForPosition(curPos).coerceIn(0, txtNow.length - 1)
                                        val curS = latestTextSelStart
                                        val curE = latestTextSelEnd
                                        if (isDraggingStart) {
                                            if (newIdx > curE) {
                                                onUpdateTextSelection(curE, newIdx)
                                                isDraggingStart = false
                                                isDraggingEnd = true
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            } else if (newIdx != curS) {
                                                onUpdateTextSelection(newIdx, curE)
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            }
                                        } else {
                                            if (newIdx < curS) {
                                                onUpdateTextSelection(newIdx, curS)
                                                isDraggingEnd = false
                                                isDraggingStart = true
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            } else if (newIdx != curE) {
                                                onUpdateTextSelection(curS, newIdx)
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            }
                                        }
                                    }
                                } else if (isLongPress) {
                                    curChange.consume()
                                    val screenPoint = curPos + Offset(paddingHorizPx, paddingVertPx)
                                    onUpdateDragPoint(screenPoint, screenPoint)
                                    if ((curPos - downPos).getDistance() > touchSlop) {
                                        val curLayout = latestTextLayout
                                        val txtNow = latestPageText
                                        if (curLayout != null && txtNow.isNotEmpty()) {
                                            val curIdx = curLayout.getOffsetForPosition(curPos).coerceIn(0, txtNow.length - 1)
                                            if (curIdx != latestTextSelEnd) {
                                                onUpdateTextSelection(latestTextSelStart, curIdx)
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            }
                                        }
                                    }
                                } else {
                                    val panChange = event.calculatePan()
                                    val zoomChange = event.calculateZoom()
                                    accPanX += panChange.x
                                    accPanY += panChange.y
                                    val totalDist = Offset(accPanX, accPanY).getDistance()

                                    if (totalDist > touchSlop || zoomChange != 1f) {
                                        panStarted = true
                                        timerJob.cancel()
                                        if (latestTextSelStart >= 0 || latestTextSelEnd >= 0) {
                                            onUpdateTextSelection(-1, -1)
                                            selectionMenu.hide()
                                        }
                                        event.changes.forEach { if (it.positionChanged()) it.consume() }
                                    }

                                    if (zoomChange != 1f) {
                                        onUpdateFontScale((latestFontScale * zoomChange).coerceIn(0.5f, 3.5f))
                                    }
                                }
                            } while (event.changes.any { it.pressed })

                            timerJob.cancel()
                            onUpdateDragPoint(null, null)

                            val curLayout = latestTextLayout
                            val txtNow = latestPageText
                            if (!session.isCopyRestricted && (isDraggingStart || isDraggingEnd || isLongPress)) {
                                val sNow = latestTextSelStart
                                val eNow = latestTextSelEnd
                                if (sNow >= 0 && eNow >= 0 && curLayout != null && txtNow.isNotEmpty()) {
                                    val minO = minOf(sNow, eNow).coerceIn(0, txtNow.length - 1)
                                    val maxO = maxOf(sNow, eNow).coerceIn(minO, txtNow.length - 1)
                                    onUpdateTextSelection(minO, maxO)
                                    val startBox = curLayout.getBoundingBox(minO)
                                    val endBox = curLayout.getBoundingBox(maxO)

                                    val selRect = Rect(
                                        left = minOf(startBox.left, endBox.left) + paddingHorizPx,
                                        top = (minOf(startBox.top, endBox.top) + paddingVertPx).coerceAtLeast(0f),
                                        right = maxOf(startBox.right, endBox.right) + paddingHorizPx,
                                        bottom = maxOf(startBox.bottom, endBox.bottom) + paddingVertPx + visualHandleRadiusPx * 2.8f
                                    )

                                    selectionMenu.show(
                                        rectInRoot = selRect.translate(rootOffset()),
                                        menuActions = SelectionMenuActions(
                                            selectedText = {
                                                val t = latestPageText
                                                val a = latestTextSelStart
                                                val b = latestTextSelEnd
                                                if (t.isEmpty() || a < 0 || b < 0) {
                                                    ""
                                                } else {
                                                    val lo = minOf(a, b).coerceIn(0, t.length - 1)
                                                    val hi = (maxOf(a, b) + 1).coerceIn(lo, t.length)
                                                    t.substring(lo, hi)
                                                }
                                            },
                                            onCopy = { onCopySelection(latestPageText) },
                                            onSelectAll = {
                                                val t = latestPageText
                                                if (t.isNotEmpty()) {
                                                    onUpdateTextSelection(0, t.length - 1)
                                                }
                                            },
                                            onFindInDocument = onFindInDocument
                                        )
                                    )
                                }
                            } else if (!panStarted && !pinchStarted) {
                                focusManager.clearFocus()
                                val nowMs = System.currentTimeMillis()
                                if (!hadPreviousSelection && nowMs - latestLastTapMs in 40L..320L &&
                                    (downPos - latestLastTapPos).getDistance() < 48.dp.toPx()
                                ) {
                                    onUpdateFontScale(if (latestFontScale > 1.25f) 1.0f else 1.5f)
                                    onUpdateLastTap(0L, downPos)
                                } else {
                                    onUpdateLastTap(nowMs, downPos)
                                    if (hadPreviousSelection || latestTextSelStart >= 0 || latestTextSelEnd >= 0) {
                                        onUpdateTextSelection(-1, -1)
                                        selectionMenu.hide()
                                    }
                                    if (latestDropdownExpanded) {
                                        onDismissSearchDropdown()
                                    }
                                }
                            } else if (panStarted && !pinchStarted) {
                                val swipeThreshold = 85f
                                if (abs(accPanY) >= abs(accPanX) && abs(accPanY) > swipeThreshold) {
                                    if (accPanY < -swipeThreshold && currentPage < latestTotalPages - 1) {
                                        onNavigateToPage(currentPage + 1)
                                    } else if (accPanY > swipeThreshold && currentPage > 0) {
                                        onNavigateToPage(currentPage - 1)
                                    }
                                } else if (abs(accPanX) > swipeThreshold * 1.15f) {
                                    if (accPanX < -swipeThreshold * 1.15f && currentPage < latestTotalPages - 1) {
                                        onNavigateToPage(currentPage + 1)
                                    } else if (accPanX > swipeThreshold * 1.15f && currentPage > 0) {
                                        onNavigateToPage(currentPage - 1)
                                    }
                                }
                            }
                        }
                    }
            ) {
                val annotatedPageText = remember(
                    structuredDoc.annotatedText,
                    currentRange,
                    currentPage,
                    activeSearchHighlightPage,
                    activeSearchHighlightStart,
                    activeSearchHighlightEnd,
                    searchHighlightAlpha,
                    normalReflowTextColor,
                    pageText
                ) {
                    val baseSub = if (!currentRange.isEmpty() &&
                        currentRange.first >= 0 &&
                        currentRange.last < structuredDoc.annotatedText.length
                    ) {
                        structuredDoc.annotatedText.subSequence(currentRange.first, currentRange.last + 1)
                    } else {
                        AnnotatedString(pageText)
                    }
                    if (activeSearchHighlightPage == currentPage &&
                        searchHighlightAlpha > 0.005f &&
                        activeSearchHighlightStart >= 0 &&
                        activeSearchHighlightEnd > activeSearchHighlightStart &&
                        baseSub.isNotEmpty()
                    ) {
                        val hStart = activeSearchHighlightStart.coerceIn(0, baseSub.length - 1)
                        val hEnd = activeSearchHighlightEnd.coerceIn(hStart + 1, baseSub.length)
                        val fgColor = lerp(normalReflowTextColor, Color(0xFF121212), searchHighlightAlpha)
                        buildAnnotatedString {
                            append(baseSub)
                            addStyle(
                                SpanStyle(color = fgColor),
                                start = hStart,
                                end = hEnd
                            )
                        }
                    } else {
                        baseSub
                    }
                }

                Text(
                    text = annotatedPageText,
                    style = reflowTextStyle,
                    softWrap = true,
                    onTextLayout = onTextLayout,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}
