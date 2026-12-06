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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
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
    private var normalizedChars: List<RecognizedCharUi> = emptyList()
    private var placement: Rect = Rect.Zero

    val hasSelection: Boolean
        get() = selectionStart >= 0 && selectionEnd >= 0 && chars.isNotEmpty()

    fun replaceChars(normalized: List<RecognizedCharUi>) {
        clearSelection()
        normalizedChars = normalized
        chars = project(normalized, placement)
    }

    fun updatePlacement(frameRect: Rect) {
        if (frameRect == placement) return
        placement = frameRect
        if (normalizedChars.isNotEmpty()) chars = project(normalizedChars, frameRect)
    }

    fun clear() {
        clearSelection()
        normalizedChars = emptyList()
        chars = emptyList()
    }

    private fun project(source: List<RecognizedCharUi>, frame: Rect): List<RecognizedCharUi> {
        if (frame.width <= 0f || frame.height <= 0f) return emptyList()
        return source.map { ch ->
            val n = ch.normRect
            ch.copy(
                rect = RectF(
                    frame.left + n.left * frame.width,
                    frame.top + n.top * frame.height,
                    frame.left + n.right * frame.width,
                    frame.top + n.bottom * frame.height
                )
            )
        }
    }

    fun clearSelection() {
        anchor = null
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
        selectionStart = word.first
        selectionEnd = word.last
        return true
    }

    fun extendTo(position: Offset): Boolean {
        val a = anchor ?: return false
        val all = chars
        val idx = findCharIndexAt(
            position.x,
            position.y,
            all,
            preferredLineIndex = all.getOrNull(if (selectionEnd > a.last) selectionEnd else selectionStart)?.lineIndex ?: -1
        )
        if (idx < 0) return false
        val start = if (idx < a.first) idx else a.first
        val end = if (idx < a.first) a.last else maxOf(idx, a.last)
        if (start == selectionStart && end == selectionEnd) return false
        selectionStart = start
        selectionEnd = end
        return true
    }

    fun handleAt(position: Offset, radius: Float): Int {
        if (!hasSelection) return 0
        val all = chars
        val lo = minOf(selectionStart, selectionEnd).coerceIn(0, all.lastIndex)
        val hi = maxOf(selectionStart, selectionEnd).coerceIn(0, all.lastIndex)
        val left = Offset(all[lo].rect.left, all[lo].rect.bottom)
        val right = Offset(all[hi].rect.right, all[hi].rect.bottom)
        val dl = (position - left).getDistance()
        val dr = (position - right).getDistance()
        return when {
            dl > radius && dr > radius -> 0
            dl <= dr -> HANDLE_START
            else -> HANDLE_END
        }
    }

    fun beginHandleDrag(handle: Int) {
        val lo = minOf(selectionStart, selectionEnd)
        val hi = maxOf(selectionStart, selectionEnd)
        anchor = if (handle == HANDLE_START) hi..hi else lo..lo
    }

    fun selectAll() {
        if (chars.isEmpty()) return
        anchor = 0..chars.lastIndex
        selectionStart = 0
        selectionEnd = chars.lastIndex
    }

    fun selectedText(): String = buildOcrSelectionText(chars, selectionStart, selectionEnd)

    fun selectionBounds(): Rect? {
        if (!hasSelection) return null
        val all = chars
        val lo = minOf(selectionStart, selectionEnd).coerceIn(0, all.lastIndex)
        val hi = maxOf(selectionStart, selectionEnd).coerceIn(0, all.lastIndex)
        var left = Float.MAX_VALUE
        var top = Float.MAX_VALUE
        var right = -Float.MAX_VALUE
        var bottom = -Float.MAX_VALUE
        for (i in lo..hi) {
            val r = all[i].rect
            left = minOf(left, r.left)
            top = minOf(top, r.top)
            right = maxOf(right, r.right)
            bottom = maxOf(bottom, r.bottom)
        }
        return Rect(left, top, right, bottom)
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
        val rect = RectF(ch.rect)
        RecognizedCharUi(
            text = ch.text,
            lineIndex = ch.lineIndex,
            rect = rect,
            normRect = RectF(rect.left / width, rect.top / height, rect.right / width, rect.bottom / height)
        )
    }
}

@Composable
internal fun FrameTextSelectionOverlay(
    state: FrameTextSelectionState,
    accent: Color,
    modifier: Modifier = Modifier
) {
    val all = state.chars
    val start = state.selectionStart
    val end = state.selectionEnd
    Canvas(modifier = modifier) {
        if (all.isEmpty() || start < 0 || end < 0) return@Canvas
        val lo = minOf(start, end).coerceIn(0, all.lastIndex)
        val hi = maxOf(start, end).coerceIn(0, all.lastIndex)
        val highlight = accent.copy(alpha = 0.38f)
        var lineIdx = all[lo].lineIndex
        var runLeft = all[lo].rect.left
        var runTop = all[lo].rect.top
        var runRight = all[lo].rect.right
        var runBottom = all[lo].rect.bottom
        fun flush() {
            drawRoundRect(
                color = highlight,
                topLeft = Offset(runLeft, runTop),
                size = Size((runRight - runLeft).coerceAtLeast(1f), (runBottom - runTop).coerceAtLeast(1f)),
                cornerRadius = CornerRadius(3.dp.toPx())
            )
        }
        for (i in lo + 1..hi) {
            val c = all[i]
            if (c.lineIndex != lineIdx) {
                flush()
                lineIdx = c.lineIndex
                runLeft = c.rect.left
                runTop = c.rect.top
                runRight = c.rect.right
                runBottom = c.rect.bottom
            } else {
                runLeft = minOf(runLeft, c.rect.left)
                runTop = minOf(runTop, c.rect.top)
                runRight = maxOf(runRight, c.rect.right)
                runBottom = maxOf(runBottom, c.rect.bottom)
            }
        }
        flush()
        val handleRadius = 9.dp.toPx()
        val startRect = all[lo].rect
        val endRect = all[hi].rect
        drawCircle(accent, handleRadius, Offset(startRect.left, startRect.bottom + handleRadius * 0.6f))
        drawCircle(accent, handleRadius, Offset(endRect.right, endRect.bottom + handleRadius * 0.6f))
    }
}
