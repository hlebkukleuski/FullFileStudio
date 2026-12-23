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
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.core.graphics.get
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import me.hlebkukleuski.fullfilestudio.ocr.OcrQuad

@Immutable
internal data class SelectionColorScheme(
    val handle: Color,
    val fill: Color
)

internal object SelectionColors {
    val GreenHandleDark = Color(0xFF00E676)
    val GreenHandleLight = Color(0xFF00C853)
    val PurpleHandleDark = Color(0xFFA855F7)
    val PurpleHandleLight = Color(0xFF9333EA)

    private const val GREEN_HUE_MIN = 75f
    private const val GREEN_HUE_MAX = 172f
    private const val GREEN_MIN_SATURATION = 0.16f
    private const val GREEN_MIN_VALUE = 0.14f
    private const val GREEN_MIN_CHANNEL_LEAD = 12
    private const val GREEN_COVERAGE_THRESHOLD = 0.35f
    private const val MAX_SAMPLED_QUADS = 16

    fun resolve(
        isDarkTheme: Boolean,
        onGreenBackground: Boolean,
        fillAlpha: Float
    ): SelectionColorScheme {
        val handle = if (onGreenBackground) {
            if (isDarkTheme) PurpleHandleDark else PurpleHandleLight
        } else {
            if (isDarkTheme) GreenHandleDark else GreenHandleLight
        }
        return SelectionColorScheme(
            handle = handle,
            fill = handle.copy(alpha = fillAlpha)
        )
    }

    internal fun isGreenArgb(argb: Int): Boolean {
        val a = (argb ushr 24) and 0xFF
        if (a < 128) return false
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val delta = maxC - minC
        if (maxC == 0 || delta == 0) return false
        if (g - max(r, b) < GREEN_MIN_CHANNEL_LEAD) return false
        val sat = delta.toFloat() / maxC.toFloat()
        val value = maxC.toFloat() / 255f
        if (sat < GREEN_MIN_SATURATION || value < GREEN_MIN_VALUE) return false
        val hue = when (maxC) {
            r -> 60f * (((g - b).toFloat() / delta) % 6f)
            g -> 60f * (((b - r).toFloat() / delta) + 2f)
            else -> 60f * (((r - g).toFloat() / delta) + 4f)
        }.let { if (it < 0f) it + 360f else it }
        return hue in GREEN_HUE_MIN..GREEN_HUE_MAX
    }

    internal fun isBitmapRegionGreen(
        bitmap: Bitmap?,
        leftPx: Float,
        topPx: Float,
        rightPx: Float,
        bottomPx: Float,
        expandByMargin: Boolean = false
    ): Boolean {
        if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return false
        val pad = if (expandByMargin) {
            max(2f, min((bottomPx - topPx) * 0.25f, 12f))
        } else 0f
        val rawLeft = (leftPx - pad).roundToInt()
        val rawTop = (topPx - pad).roundToInt()
        val rawRight = (rightPx + pad).roundToInt()
        val rawBottom = (bottomPx + pad).roundToInt()
        if (rawRight < 0 || rawBottom < 0 || rawLeft >= bitmap.width || rawTop >= bitmap.height) return false
        val x0 = rawLeft.coerceIn(0, bitmap.width - 1)
        val y0 = rawTop.coerceIn(0, bitmap.height - 1)
        val x1 = rawRight.coerceIn(x0, bitmap.width - 1)
        val y1 = rawBottom.coerceIn(y0, bitmap.height - 1)
        val cols = 5
        val rows = 5
        var green = 0
        var total = 0
        for (ry in 0 until rows) {
            val py = if (y1 == y0) y0 else y0 + ((y1 - y0) * (ry + 0.5f) / rows).toInt().coerceIn(0, y1 - y0)
            for (rx in 0 until cols) {
                val px = if (x1 == x0) x0 else x0 + ((x1 - x0) * (rx + 0.5f) / cols).toInt().coerceIn(0, x1 - x0)
                val pixel = try { bitmap[px, py] } catch (_: Throwable) { continue }
                total++
                if (isGreenArgb(pixel)) green++
            }
        }
        return total > 0 && green.toFloat() / total.toFloat() >= GREEN_COVERAGE_THRESHOLD
    }

    internal fun isNormalizedRegionGreen(
        bitmap: Bitmap?,
        normLeft: Float,
        normTop: Float,
        normRight: Float,
        normBottom: Float,
        pageBoundsOnBitmap: RectF
    ): Boolean {
        if (pageBoundsOnBitmap.width() <= 0f || pageBoundsOnBitmap.height() <= 0f) return false
        val left = pageBoundsOnBitmap.left + normLeft * pageBoundsOnBitmap.width()
        val top = pageBoundsOnBitmap.top + normTop * pageBoundsOnBitmap.height()
        val right = pageBoundsOnBitmap.left + normRight * pageBoundsOnBitmap.width()
        val bottom = pageBoundsOnBitmap.top + normBottom * pageBoundsOnBitmap.height()
        return isBitmapRegionGreen(bitmap, left, top, right, bottom, expandByMargin = true)
    }

    internal fun isBitmapQuadGreen(
        bitmap: Bitmap?,
        quad: OcrQuad,
        expandByMargin: Boolean = false
    ): Boolean {
        if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return false
        if (quad.isAxisAligned()) {
            val r = quad.boundingRectF()
            return isBitmapRegionGreen(bitmap, r.left, r.top, r.right, r.bottom, expandByMargin = expandByMargin)
        }
        val marginV = if (expandByMargin) 0.18f else 0f
        val marginU = if (expandByMargin) 0.06f else 0f
        val cols = 5
        val rows = 5
        var green = 0
        var total = 0
        val maxX = bitmap.width - 1
        val maxY = bitmap.height - 1
        for (ry in 0 until rows) {
            val v = -marginV + (1f + 2f * marginV) * ((ry + 0.5f) / rows)
            for (rx in 0 until cols) {
                val u = -marginU + (1f + 2f * marginU) * ((rx + 0.5f) / cols)
                val px = quad.pointAtX(u, v).roundToInt()
                val py = quad.pointAtY(u, v).roundToInt()
                if (px !in 0..maxX || py !in 0..maxY) continue
                val pixel = try { bitmap[px, py] } catch (_: Throwable) { continue }
                total++
                if (isGreenArgb(pixel)) green++
            }
        }
        return total > 0 && green.toFloat() / total.toFloat() >= GREEN_COVERAGE_THRESHOLD
    }

    internal fun isBitmapQuadsGreen(
        bitmap: Bitmap?,
        bmpQuads: List<OcrQuad>,
        expandByMargin: Boolean = true
    ): Boolean {
        if (bitmap == null || bitmap.isRecycled || bmpQuads.isEmpty()) return false
        val totalQuads = bmpQuads.size
        val sampleCount = min(totalQuads, MAX_SAMPLED_QUADS)
        var greenSpans = 0
        var validSpans = 0
        for (s in 0 until sampleCount) {
            val idx = if (sampleCount == 1) 0 else (s * (totalQuads - 1)) / (sampleCount - 1)
            val q = bmpQuads[idx]
            val r = q.boundingRectF()
            if (r.right < 0f || r.bottom < 0f || r.left >= bitmap.width || r.top >= bitmap.height) continue
            validSpans++
            if (isBitmapQuadGreen(bitmap, q, expandByMargin = expandByMargin)) {
                greenSpans++
            }
        }
        return validSpans > 0 && greenSpans * 2 >= validSpans
    }

    internal fun isNormalizedQuadsGreen(
        bitmap: Bitmap?,
        normQuads: List<OcrQuad>,
        pageBoundsOnBitmap: RectF
    ): Boolean {
        if (bitmap == null || bitmap.isRecycled || normQuads.isEmpty()) return false
        if (pageBoundsOnBitmap.width() <= 0f || pageBoundsOnBitmap.height() <= 0f) return false
        val totalQuads = normQuads.size
        val sampleCount = min(totalQuads, MAX_SAMPLED_QUADS)
        val neededGreen = (sampleCount + 1) / 2
        var greenSpans = 0
        for (s in 0 until sampleCount) {
            val idx = if (sampleCount == 1) 0 else (s * (totalQuads - 1)) / (sampleCount - 1)
            val bmpQuad = projectNormQuadToScreen(
                normQuad = normQuads[idx],
                livePageBoundsBuf = pageBoundsOnBitmap,
                screenScaleX = 1f,
                screenScaleY = 1f
            )
            if (isBitmapQuadGreen(bitmap, bmpQuad, expandByMargin = true)) {
                greenSpans++
                if (greenSpans >= neededGreen) return true
            }
            val remaining = sampleCount - 1 - s
            if (greenSpans + remaining < neededGreen) return false
        }
        return greenSpans * 2 >= sampleCount
    }
}
