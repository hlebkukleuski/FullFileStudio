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

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Shared formatter and parser for normalized page-coordinate text markers emitted by native
 * vector document engines (PDF, SVG, PPTX, PPT, ODP, DOCX, DjVu).
 *
 * - Upright, axis-aligned runs keep the legacy 4-number `[PDF_BOX:l,t,r,b]text` wire format for
 *   100% backward compatibility with existing tests and reflow consumers.
 * - Rotated or skewed runs (`|angle| >= 1°` or inverted reading axis) emit the lossless 8-number
 *   `[PDF_QUAD:tlX,tlY,trX,trY,brX,brY,blX,blY]text` wire format with normalized page corners in
 *   reading order (`TL -> TR` along baseline, `TL -> BL` from ascent to descent).
 */
object NativeBoundsTagCodec {

    val PDF_BOX_LINE_REGEX: Regex =
        Regex("""^\[PDF_BOX:([0-9.]+),([0-9.]+),([0-9.]+),([0-9.]+)\](.*)$""")

    val PDF_QUAD_LINE_REGEX: Regex =
        Regex(
            """^\[PDF_QUAD:(-?[0-9.]+),(-?[0-9.]+),(-?[0-9.]+),(-?[0-9.]+),(-?[0-9.]+),(-?[0-9.]+),(-?[0-9.]+),(-?[0-9.]+)\](.*)$"""
        )

    data class ParsedTag(
        val text: String,
        val tlX: Float,
        val tlY: Float,
        val trX: Float,
        val trY: Float,
        val brX: Float,
        val brY: Float,
        val blX: Float,
        val blY: Float,
        val isAxisAligned: Boolean
    )

    fun hasMarkers(rawText: String): Boolean =
        rawText.contains("[PDF_BOX:") || rawText.contains("[PDF_QUAD:")

    /**
     * Removes `[PDF_BOX:...]` and `[PDF_QUAD:...]` coordinate prefixes so plain-text search
     * and export operate solely on visible document text.
     */
    fun stripMarkers(rawText: String): String {
        if (!hasMarkers(rawText)) return rawText
        return rawText.lineSequence().joinToString("\n") { line ->
            parseLine(line)?.text ?: line
        }
    }

    fun parseLine(rawLine: String): ParsedTag? {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("[PDF_BOX:")) {
            val m = PDF_BOX_LINE_REGEX.matchEntire(trimmed) ?: return null
            val l = m.groupValues[1].toFloatOrNull() ?: return null
            val t = m.groupValues[2].toFloatOrNull() ?: return null
            val r = m.groupValues[3].toFloatOrNull() ?: return null
            val b = m.groupValues[4].toFloatOrNull() ?: return null
            return ParsedTag(
                text = m.groupValues[5].trim(),
                tlX = l, tlY = t,
                trX = r, trY = t,
                brX = r, brY = b,
                blX = l, blY = b,
                isAxisAligned = true
            )
        }
        if (trimmed.startsWith("[PDF_QUAD:")) {
            val m = PDF_QUAD_LINE_REGEX.matchEntire(trimmed) ?: return null
            val tlX = m.groupValues[1].toFloatOrNull() ?: return null
            val tlY = m.groupValues[2].toFloatOrNull() ?: return null
            val trX = m.groupValues[3].toFloatOrNull() ?: return null
            val trY = m.groupValues[4].toFloatOrNull() ?: return null
            val brX = m.groupValues[5].toFloatOrNull() ?: return null
            val brY = m.groupValues[6].toFloatOrNull() ?: return null
            val blX = m.groupValues[7].toFloatOrNull() ?: return null
            val blY = m.groupValues[8].toFloatOrNull() ?: return null
            return ParsedTag(
                text = m.groupValues[9].trim(),
                tlX = tlX, tlY = tlY,
                trX = trX, trY = trY,
                brX = brX, brY = brY,
                blX = blX, blY = blY,
                isAxisAligned = false
            )
        }
        return null
    }

    private fun sanitizeSingleLineText(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        var hasLineBreak = false
        for (i in trimmed.indices) {
            val ch = trimmed[i]
            if (ch == '\n' || ch == '\r') {
                hasLineBreak = true
                break
            }
        }
        return if (!hasLineBreak) trimmed else trimmed.replace('\r', ' ').replace('\n', ' ').trim()
    }

    /**
     * Formats 4 normalized page corners into `[PDF_BOX:...]` when upright/axis-aligned, or
     * `[PDF_QUAD:...]` when rotated or skewed.
     */
    fun formatNormalizedQuadLine(
        tlX: Float,
        tlY: Float,
        trX: Float,
        trY: Float,
        brX: Float,
        brY: Float,
        blX: Float,
        blY: Float,
        text: String
    ): String {
        val clean = sanitizeSingleLineText(text)
        if (clean.isEmpty()) return ""
        if (!tlX.isFinite() || !tlY.isFinite() || !trX.isFinite() || !trY.isFinite() ||
            !brX.isFinite() || !brY.isFinite() || !blX.isFinite() || !blY.isFinite()
        ) {
            return clean
        }
        val vx = trX - tlX
        val vy = trY - tlY
        val hx = blX - tlX
        val hy = blY - tlY
        val lenW = hypot(vx.toDouble(), vy.toDouble()).toFloat()
        val lenH = hypot(hx.toDouble(), hy.toDouble()).toFloat()
        if (lenW < 1e-4f || lenH < 1e-4f) {
            return clean
        }

        val angleDeg = (atan2(vy.toDouble(), vx.toDouble()) * 180.0 / PI).toFloat()
        val isUprightAxisAligned = abs(angleDeg) < 1.0f &&
            abs(trY - tlY) < 0.002f &&
            abs(brY - blY) < 0.002f &&
            abs(blX - tlX) < 0.002f &&
            abs(brX - trX) < 0.002f &&
            trX > tlX &&
            blY > tlY

        if (isUprightAxisAligned) {
            val nl = minOf(tlX, blX).coerceIn(0f, 0.99f)
            val nt = minOf(tlY, trY).coerceIn(0f, 0.99f)
            val nr = maxOf(trX, brX).coerceIn(nl + 0.005f, 1f)
            val nb = maxOf(blY, brY).coerceIn(nt + 0.004f, 1f)
            return String.format(Locale.US, "[PDF_BOX:%.4f,%.4f,%.4f,%.4f]%s", nl, nt, nr, nb, clean)
        }

        val cTlX = tlX.coerceIn(-0.05f, 1.05f)
        val cTlY = tlY.coerceIn(-0.05f, 1.05f)
        val cTrX = trX.coerceIn(-0.05f, 1.05f)
        val cTrY = trY.coerceIn(-0.05f, 1.05f)
        val cBrX = brX.coerceIn(-0.05f, 1.05f)
        val cBrY = brY.coerceIn(-0.05f, 1.05f)
        val cBlX = blX.coerceIn(-0.05f, 1.05f)
        val cBlY = blY.coerceIn(-0.05f, 1.05f)
        return String.format(
            Locale.US,
            "[PDF_QUAD:%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f]%s",
            cTlX, cTlY, cTrX, cTrY, cBrX, cBrY, cBlX, cBlY, clean
        )
    }

    /**
     * Rotates a local rectangle `[l, t, r, b]` clockwise by [rotDeg] around `(pivotX, pivotY)`
     * in page coordinates `[0..pageW, 0..pageH]`, normalizes to `[0..1]`, and formats as
     * `[PDF_BOX:...]` or `[PDF_QUAD:...]`.
     */
    fun formatRotatedPageBoxLine(
        l: Float,
        t: Float,
        r: Float,
        b: Float,
        pivotX: Float,
        pivotY: Float,
        rotDeg: Float,
        pageW: Float,
        pageH: Float,
        text: String
    ): String {
        val clean = sanitizeSingleLineText(text)
        if (clean.isEmpty()) return ""
        if (!l.isFinite() || !t.isFinite() || !r.isFinite() || !b.isFinite() ||
            !pivotX.isFinite() || !pivotY.isFinite() || !rotDeg.isFinite() ||
            !pageW.isFinite() || !pageH.isFinite()
        ) {
            return clean
        }
        val sw = pageW.coerceAtLeast(1f)
        val sh = pageH.coerceAtLeast(1f)
        val normRot = ((rotDeg % 360f) + 360f) % 360f
        if (normRot < 0.8f || normRot > 359.2f) {
            return formatNormalizedQuadLine(
                tlX = l / sw, tlY = t / sh,
                trX = r / sw, trY = t / sh,
                brX = r / sw, brY = b / sh,
                blX = l / sw, blY = b / sh,
                text = text
            )
        }
        val rad = normRot * PI / 180.0
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        fun rx(x: Float, y: Float): Float = (pivotX + (x - pivotX) * c - (y - pivotY) * s) / sw
        fun ry(x: Float, y: Float): Float = (pivotY + (x - pivotX) * s + (y - pivotY) * c) / sh
        return formatNormalizedQuadLine(
            tlX = rx(l, t), tlY = ry(l, t),
            trX = rx(r, t), trY = ry(r, t),
            brX = rx(r, b), brY = ry(r, b),
            blX = rx(l, b), blY = ry(l, b),
            text = text
        )
    }
}
