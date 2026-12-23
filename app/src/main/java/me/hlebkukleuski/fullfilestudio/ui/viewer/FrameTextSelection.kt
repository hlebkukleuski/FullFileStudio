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
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import me.hlebkukleuski.fullfilestudio.ocr.OcrQuad
import me.hlebkukleuski.fullfilestudio.ocr.PaddleOcrManager

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal val FRAME_OCR_DISPATCHER: CoroutineDispatcher = kotlinx.coroutines.Dispatchers.Default.limitedParallelism(1)

@Stable
internal class FrameTextSelectionState {
    var chars by mutableStateOf<List<RecognizedCharUi>>(emptyList())
        private set
    var selectionStart by mutableIntStateOf(-1)
        private set
    var selectionEnd by mutableIntStateOf(-1)
        private set
    var isRecognizing by mutableStateOf(false)
    private var anchor: IntRange? = null
    private var dragOffset: Offset = Offset.Zero
    private var dragOriginAngleDeg: Float = 0f
    private var dragOriginPerpLift: Float = 0f
    private var normalizedChars: List<RecognizedCharUi> = emptyList()
    private var greenLineIndices: Set<Int> = emptySet()
    private var placement: Rect = Rect.Zero
    private var viewportWidth: Float = 0f
    private var viewportHeight: Float = 0f

    val hasSelection: Boolean
        get() = selectionStart >= 0 && selectionEnd >= 0 && chars.isNotEmpty()

    fun replaceChars(normalized: List<RecognizedCharUi>, greenLines: Set<Int> = emptySet()) {
        clearSelection()
        normalizedChars = normalized
        greenLineIndices = greenLines
        chars = project(normalized, placement)
    }

    fun updatePlacement(frameRect: Rect, viewportW: Float = 0f, viewportH: Float = 0f) {
        if (viewportW > 0f && viewportH > 0f) {
            viewportWidth = viewportW
            viewportHeight = viewportH
        }
        if (frameRect == placement) return
        placement = frameRect
        if (normalizedChars.isNotEmpty()) chars = project(normalizedChars, frameRect)
    }

    fun clear() {
        clearSelection()
        normalizedChars = emptyList()
        greenLineIndices = emptySet()
        chars = emptyList()
    }

    fun isSelectionOnGreenBackground(): Boolean {
        if (!hasSelection || greenLineIndices.isEmpty()) return false
        val all = chars
        val lo = minOf(selectionStart, selectionEnd).coerceIn(0, all.lastIndex)
        val hi = maxOf(selectionStart, selectionEnd).coerceIn(0, all.lastIndex)
        var greenCount = 0
        val count = hi - lo + 1
        for (i in lo..hi) {
            if (all[i].lineIndex in greenLineIndices) greenCount++
        }
        return greenCount * 2 >= count
    }

    private fun project(source: List<RecognizedCharUi>, frame: Rect): List<RecognizedCharUi> {
        if (frame.width <= 0f || frame.height <= 0f) return emptyList()
        return source.map { ch ->
            val nq = ch.normQuad
            val projectedQuad = OcrQuad(
                tlX = frame.left + nq.tlX * frame.width, tlY = frame.top + nq.tlY * frame.height,
                trX = frame.left + nq.trX * frame.width, trY = frame.top + nq.trY * frame.height,
                brX = frame.left + nq.brX * frame.width, brY = frame.top + nq.brY * frame.height,
                blX = frame.left + nq.blX * frame.width, blY = frame.top + nq.blY * frame.height
            )
            ch.copy(
                rect = projectedQuad.boundingRectF(),
                quad = projectedQuad
            )
        }
    }

    fun clearSelection() {
        anchor = null
        dragOffset = Offset.Zero
        dragOriginAngleDeg = 0f
        dragOriginPerpLift = 0f
        selectionStart = -1
        selectionEnd = -1
    }

    fun beginAt(position: Offset, maxDistance: Float): Boolean {
        val all = chars
        if (all.isEmpty()) return false
        val idx = findCharIndexAt(position.x, position.y, all, maxDistance = maxDistance)
        if (idx < 0) return false
        val word = findWordRangeAt(idx, all)
        anchor = word
        dragOffset = Offset.Zero
        dragOriginAngleDeg = 0f
        dragOriginPerpLift = 0f
        selectionStart = word.first
        selectionEnd = word.last
        return true
    }

    fun extendTo(position: Offset): Boolean {
        val a = anchor ?: return false
        val all = chars
        val probe = position + dragOffset
        val idx = findCharIndexAt(
            probe.x,
            probe.y,
            all,
            preferredLineIndex = all.getOrNull(if (selectionEnd > a.last) selectionEnd else selectionStart)?.lineIndex ?: -1
        )
        if (idx < 0) return false
        val start = if (idx < a.first) idx else a.first
        val end = if (idx < a.first) a.last else maxOf(idx, a.last)
        if (start == selectionStart && end == selectionEnd) return false
        selectionStart = start
        selectionEnd = end
        // When dragging across lines with a markedly different orientation (e.g. horizontal -> vertical),
        // re-align the perpendicular teardrop lift to the target line's normal so probe stays centered.
        if (dragOriginPerpLift != 0f) {
            val targetQuad = all[idx].quad
            val targetAngle = targetQuad.angleDeg()
            var dAng = targetAngle - dragOriginAngleDeg
            while (dAng > 180f) dAng -= 360f
            while (dAng < -180f) dAng += 360f
            if (kotlin.math.abs(dAng) > 35f) {
                val rad = targetAngle * Math.PI / 180.0
                val upX = kotlin.math.sin(rad).toFloat()
                val upY = -kotlin.math.cos(rad).toFloat()
                dragOffset = Offset(upX * dragOriginPerpLift, upY * dragOriginPerpLift)
                dragOriginAngleDeg = targetAngle
            }
        }
        return true
    }

    fun handleAt(position: Offset, radius: Float, visualHandleRadiusPx: Float = radius * 0.24f): Int {
        if (!hasSelection) return 0
        val all = chars
        val lo = minOf(selectionStart, selectionEnd).coerceIn(0, all.lastIndex)
        val hi = maxOf(selectionStart, selectionEnd).coerceIn(0, all.lastIndex)
        val startChar = all[lo]
        val endChar = all[hi]
        val startQuad = startChar.quad
        val endQuad = endChar.quad
        val leftAnchor = orientedStartHandleAnchor(startQuad, startChar.isRtl)
        val rightAnchor = orientedEndHandleAnchor(endQuad, endChar.isRtl)
        val leftCenter = orientedStartHandleCenter(startQuad, visualHandleRadiusPx, startChar.isRtl)
        val rightCenter = orientedEndHandleCenter(endQuad, visualHandleRadiusPx, endChar.isRtl)
        val dl = minOf((position - leftAnchor).getDistance(), (position - leftCenter).getDistance())
        val dr = minOf((position - rightAnchor).getDistance(), (position - rightCenter).getDistance())
        return when {
            dl > radius && dr > radius -> 0
            dl <= dr -> HANDLE_START
            else -> HANDLE_END
        }
    }

    fun beginHandleDrag(handle: Int, downPos: Offset? = null) {
        val lo = minOf(selectionStart, selectionEnd)
        val hi = maxOf(selectionStart, selectionEnd)
        anchor = if (handle == HANDLE_START) hi..hi else lo..lo
        if (downPos != null && chars.isNotEmpty()) {
            val activeChar = chars[if (handle == HANDLE_START) lo.coerceIn(0, chars.lastIndex) else hi.coerceIn(0, chars.lastIndex)]
            val activeQuad = activeChar.quad
            val useRightEdge = (handle == HANDLE_START && activeChar.isRtl) || (handle == HANDLE_END && !activeChar.isRtl)
            val lineTarget = if (useRightEdge) {
                Offset((activeQuad.trX + activeQuad.brX) * 0.5f, (activeQuad.trY + activeQuad.brY) * 0.5f)
            } else {
                Offset((activeQuad.tlX + activeQuad.blX) * 0.5f, (activeQuad.tlY + activeQuad.blY) * 0.5f)
            }
            val off = lineTarget - downPos
            dragOffset = off
            dragOriginAngleDeg = activeQuad.angleDeg()
            val rad = dragOriginAngleDeg * Math.PI / 180.0
            val upX = kotlin.math.sin(rad).toFloat()
            val upY = -kotlin.math.cos(rad).toFloat()
            dragOriginPerpLift = off.x * upX + off.y * upY
        } else {
            dragOffset = Offset.Zero
            dragOriginAngleDeg = 0f
            dragOriginPerpLift = 0f
        }
    }

    fun selectAll() {
        if (chars.isEmpty()) return
        anchor = 0..chars.lastIndex
        selectionStart = 0
        selectionEnd = chars.lastIndex
    }

    fun selectedText(): String = buildOcrSelectionText(chars, selectionStart, selectionEnd)

    fun selectionBounds(handleRadiusPx: Float = 0f): Rect? {
        if (!hasSelection) return null
        val all = chars
        val lo = minOf(selectionStart, selectionEnd).coerceIn(0, all.lastIndex)
        val hi = maxOf(selectionStart, selectionEnd).coerceIn(0, all.lastIndex)
        val rects = ArrayList<RectF>(hi - lo + 1)
        for (i in lo..hi) {
            rects.add(all[i].rect)
        }
        val (handleMinY, handleMaxY) = if (handleRadiusPx > 0f) {
            computeOrientedHandlesVerticalBounds(
                startQuad = all[lo].quad,
                startIsRtl = all[lo].isRtl,
                endQuad = all[hi].quad,
                endIsRtl = all[hi].isRtl,
                handleRadiusPx = handleRadiusPx
            )
        } else {
            Float.MAX_VALUE to -Float.MAX_VALUE
        }
        if (viewportWidth > 0f && viewportHeight > 0f) {
            return computeSelectionMenuAnchorRect(rects, viewportWidth, viewportHeight, handleMinY, handleMaxY)
        }
        if (placement.width > 0f && placement.height > 0f) {
            val viewW = maxOf(placement.right, rects.maxOf { it.right }, 1f)
            val viewH = maxOf(placement.bottom, rects.maxOf { it.bottom }, 1f)
            return computeSelectionMenuAnchorRect(rects, viewW, viewH, handleMinY, handleMaxY)
        }
        return Rect(
            left = rects.minOf { it.left },
            top = minOf(rects.minOf { it.top }, handleMinY),
            right = rects.maxOf { it.right },
            bottom = maxOf(rects.maxOf { it.bottom }, handleMaxY)
        )
    }

    companion object {
        const val HANDLE_START = 1
        const val HANDLE_END = 2
    }
}

internal suspend fun recognizeFrameChars(
    frame: Bitmap,
    languageCode: String,
    dispatcher: CoroutineDispatcher
): List<RecognizedCharUi> {
    val width = frame.width.toFloat().coerceAtLeast(1f)
    val height = frame.height.toFloat().coerceAtLeast(1f)
    val payload = withContext(dispatcher) {
        PaddleOcrManager.recognize(
            bitmap = frame,
            pageTextHint = "",
            zoomPermille = 1000,
            tileX = 0,
            tileY = 0,
            docWidth = width,
            docHeight = height,
            preferredLanguageCode = languageCode
        )
    }
    return payload.chars.map { ch ->
        val q = ch.quad
        val normQuad = OcrQuad(
            tlX = q.tlX / width, tlY = q.tlY / height,
            trX = q.trX / width, trY = q.trY / height,
            brX = q.brX / width, brY = q.brY / height,
            blX = q.blX / width, blY = q.blY / height
        )
        RecognizedCharUi(
            text = ch.text,
            lineIndex = ch.lineIndex,
            rect = q.boundingRectF(),
            normRect = normQuad.boundingRectF(),
            quad = q,
            normQuad = normQuad,
            isRtl = ch.isRtl
        )
    }
}

internal fun detectGreenLineIndices(
    frame: Bitmap,
    chars: List<RecognizedCharUi>
): Set<Int> {
    if (chars.isEmpty() || frame.isRecycled) return emptySet()
    val quadsByLine = HashMap<Int, ArrayList<OcrQuad>>()
    for (ch in chars) {
        quadsByLine.getOrPut(ch.lineIndex) { ArrayList() }.add(ch.quad)
    }
    val greenLines = HashSet<Int>()
    for ((lineIdx, quads) in quadsByLine) {
        val isGreen = if (quads.size >= 3 && isCurvedCharQuadSequence(quads)) {
            val sampleCount = minOf(7, quads.size)
            var greenSamples = 0
            for (s in 0 until sampleCount) {
                val idx = if (sampleCount == 1) 0 else (s * quads.lastIndex) / (sampleCount - 1)
                if (SelectionColors.isBitmapQuadGreen(frame, quads[idx], expandByMargin = true)) {
                    greenSamples++
                }
            }
            greenSamples * 2 >= sampleCount
        } else {
            val lineQuad = OcrQuad.enclosingSpan(quads)
            SelectionColors.isBitmapQuadGreen(frame, lineQuad, expandByMargin = true)
        }
        if (isGreen) {
            greenLines.add(lineIdx)
        }
    }
    return greenLines
}

@Composable
internal fun FrameTextSelectionOverlay(
    state: FrameTextSelectionState,
    modifier: Modifier = Modifier,
    isDarkTheme: Boolean = true
) {
    val all = state.chars
    val start = state.selectionStart
    val end = state.selectionEnd
    Canvas(modifier = modifier) {
        if (all.isEmpty() || start < 0 || end < 0) return@Canvas
        val lo = minOf(start, end).coerceIn(0, all.lastIndex)
        val hi = maxOf(start, end).coerceIn(0, all.lastIndex)
        val selColors = SelectionColors.resolve(
            isDarkTheme = isDarkTheme,
            onGreenBackground = state.isSelectionOnGreenBackground(),
            fillAlpha = 0.38f
        )
        val highlight = selColors.fill
        val handleColor = selColors.handle
        val cornerPx = 3.dp.toPx()

        var lineIdx = all[lo].lineIndex
        val lineChars = ArrayList<RecognizedCharUi>()
        val lineQuads = ArrayList<OcrQuad>()
        lineChars.add(all[lo])
        lineQuads.add(all[lo].quad)
        fun flush() {
            if (lineQuads.isNotEmpty()) {
                drawOrientedLineCharsHighlight(
                    charsInLine = lineChars,
                    screenQuads = lineQuads,
                    color = highlight,
                    cornerRadiusPx = cornerPx
                )
                lineChars.clear()
                lineQuads.clear()
            }
        }
        for (i in lo + 1..hi) {
            val c = all[i]
            if (c.lineIndex != lineIdx) {
                flush()
                lineIdx = c.lineIndex
            }
            lineChars.add(c)
            lineQuads.add(c.quad)
        }
        flush()

        val handleRadius = 9.dp.toPx()
        val startChar = all[lo]
        val endChar = all[hi]
        val startQuad = startChar.quad
        val endQuad = endChar.quad
        drawOrientedSelectionHandle(
            anchor = orientedStartHandleAnchor(startQuad, startChar.isRtl),
            angleDeg = startQuad.angleDeg(),
            radiusPx = handleRadius,
            isLeading = true,
            isRtl = startChar.isRtl,
            color = handleColor
        )
        drawOrientedSelectionHandle(
            anchor = orientedEndHandleAnchor(endQuad, endChar.isRtl),
            angleDeg = endQuad.angleDeg(),
            radiusPx = handleRadius,
            isLeading = false,
            isRtl = endChar.isRtl,
            color = handleColor
        )
    }
}
