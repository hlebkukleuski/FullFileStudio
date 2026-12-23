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

package me.hlebkukleuski.fullfilestudio.ocr

import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.runtime.Immutable
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Oriented quadrilateral representing a text line or character in reading order:
 * `TL -> TR` follows the reading direction (+u), and `TL -> BL` follows character height (+v).
 *
 * Storing the four vertices directly preserves exact geometry across non-uniform
 * normalization to page `[0..1] x [0..1]` space and re-projection back to screen pixels.
 */
@Immutable
data class OcrQuad(
    val tlX: Float,
    val tlY: Float,
    val trX: Float,
    val trY: Float,
    val brX: Float,
    val brY: Float,
    val blX: Float,
    val blY: Float
) {
    val centerX: Float get() = (tlX + trX + brX + blX) * 0.25f
    val centerY: Float get() = (tlY + trY + brY + blY) * 0.25f

    fun width(): Float {
        val topW = hypot(trX - tlX, trY - tlY)
        val botW = hypot(brX - blX, brY - blY)
        return (topW + botW) * 0.5f
    }

    fun height(): Float {
        val leftH = hypot(blX - tlX, blY - tlY)
        val rightH = hypot(brX - trX, brY - trY)
        return (leftH + rightH) * 0.5f
    }

    /** Reading-direction angle in radians within `[-PI, PI]` matching Android `Canvas.rotate`. */
    fun angleRad(): Float {
        val dx = (trX - tlX) + (brX - blX)
        val dy = (trY - tlY) + (brY - blY)
        if (abs(dx) < 1e-5f && abs(dy) < 1e-5f) return 0f
        return atan2(dy, dx)
    }

    fun angleDeg(): Float = (angleRad() * (180.0 / PI)).toFloat()

    fun isAxisAligned(epsilon: Float = 0.25f): Boolean =
        abs(tlY - trY) <= epsilon &&
            abs(blY - brY) <= epsilon &&
            abs(tlX - blX) <= epsilon &&
            abs(trX - brX) <= epsilon &&
            trX >= tlX &&
            blY >= tlY

    fun boundingRect(): Rect {
        val minX = min(min(tlX, trX), min(brX, blX))
        val minY = min(min(tlY, trY), min(brY, blY))
        val maxX = max(max(tlX, trX), max(brX, blX))
        val maxY = max(max(tlY, trY), max(brY, blY))
        val l = floor(minX).toInt()
        val t = floor(minY).toInt()
        val r = max(l + 1, ceil(maxX).toInt())
        val b = max(t + 1, ceil(maxY).toInt())
        return Rect(l, t, r, b)
    }

    fun boundingRectF(): RectF = RectF(
        min(min(tlX, trX), min(brX, blX)),
        min(min(tlY, trY), min(brY, blY)),
        max(max(tlX, trX), max(brX, blX)),
        max(max(tlY, trY), max(brY, blY))
    )

    fun translate(dx: Float, dy: Float): OcrQuad = OcrQuad(
        tlX + dx, tlY + dy,
        trX + dx, trY + dy,
        brX + dx, brY + dy,
        blX + dx, blY + dy
    )

    /** Expands this quad outward along its local reading (`u`) and height (`v`) axes. */
    fun expandedBy(marginU: Float, marginV: Float = marginU): OcrQuad {
        val w = width().coerceAtLeast(1e-3f)
        val h = height().coerceAtLeast(1e-3f)
        val du = marginU / w
        val dv = marginV / h
        return subQuad(-du, -dv, 1f + du, 1f + dv)
    }

    /** Flips the reading direction by 180° (swaps TL<->BR and TR<->BL). */
    fun flipped180(): OcrQuad = OcrQuad(
        tlX = brX, tlY = brY,
        trX = blX, trY = blY,
        brX = tlX, brY = tlY,
        blX = trX, blY = trY
    )

    /** Bilinear point lookup for normalized coordinates `(u, v)` where `0..1` spans `TL->TR` and `TL->BL`. */
    fun pointAtX(u: Float, v: Float): Float {
        val top = tlX + (trX - tlX) * u
        val bot = blX + (brX - blX) * u
        return top + (bot - top) * v
    }

    fun pointAtY(u: Float, v: Float): Float {
        val top = tlY + (trY - tlY) * u
        val bot = blY + (brY - blY) * u
        return top + (bot - top) * v
    }

    fun subQuad(u0: Float, v0: Float, u1: Float, v1: Float): OcrQuad = OcrQuad(
        tlX = pointAtX(u0, v0), tlY = pointAtY(u0, v0),
        trX = pointAtX(u1, v0), trY = pointAtY(u1, v0),
        brX = pointAtX(u1, v1), brY = pointAtY(u1, v1),
        blX = pointAtX(u0, v1), blY = pointAtY(u0, v1)
    )

    /** True when the quad's adjacent edges are meaningfully non-orthogonal (e.g. stretched video FILL mode). */
    fun isSheared(tolerance: Float = 0.03f): Boolean {
        val ex = trX - tlX
        val ey = trY - tlY
        val fx = blX - tlX
        val fy = blY - tlY
        val denom = hypot(ex, ey) * hypot(fx, fy)
        if (denom <= 1e-10f) return false
        return abs(ex * fx + ey * fy) > denom * tolerance
    }

    /**
     * True when opposite edges are meaningfully non-parallel or unequal in length (a 3D perspective
     * trapezoid rather than a rectangle, OBB, or sheared parallelogram). Uses the exact diagonal
     * bisection invariant: a quadrilateral is a parallelogram iff `(TL + BR) == (TR + BL)`.
     */
    fun isPerspective(tolerance: Float = 0.08f): Boolean {
        val minDim = min(width(), height())
        if (minDim <= 1e-5f) return false
        val diagMidDiff = hypot((tlX + brX) - (trX + blX), (tlY + brY) - (trY + blY)) * 0.5f
        return diagMidDiff > minDim * tolerance
    }

    /**
     * Closed-form Heckbert projective inverse mapping `(px, py)` into `[0..1] x [0..1]` unit quad
     * coordinates with zero heap allocation. Returns `false` if the quad is degenerate.
     */
    private fun projectPerspectiveUnit(px: Float, py: Float, outUv: FloatArray): Boolean {
        val x0 = tlX.toDouble(); val y0 = tlY.toDouble()
        val x1 = trX.toDouble(); val y1 = trY.toDouble()
        val x2 = brX.toDouble(); val y2 = brY.toDouble()
        val x3 = blX.toDouble(); val y3 = blY.toDouble()
        val dx1 = x1 - x2
        val dx2 = x3 - x2
        val sx = x0 - x1 + x2 - x3
        val dy1 = y1 - y2
        val dy2 = y3 - y2
        val sy = y0 - y1 + y2 - y3
        val det = dx1 * dy2 - dx2 * dy1
        if (abs(det) < 1e-7) return false
        val g = (sx * dy2 - sy * dx2) / det
        val h = (dx1 * sy - dy1 * sx) / det
        val a = x1 - x0 + g * x1
        val b = x3 - x0 + h * x3
        val c = x0
        val d = y1 - y0 + g * y1
        val e = y3 - y0 + h * y3
        val f = y0

        val invA = e - f * h
        val invB = c * h - b
        val invC = b * f - c * e
        val invD = f * g - d
        val invE = a - c * g
        val invF = c * d - a * f
        val invG = d * h - e * g
        val invH = b * g - a * h
        val invI = a * e - b * d
        val wCenter = invG * centerX + invH * centerY + invI
        val w = invG * px + invH * py + invI
        // Reject points on or beyond the projective vanishing line (where homogeneous w flips sign
        // relative to the quad's interior center and wraps back into [0..1] x [0..1]).
        if (abs(w) < 1e-7 || abs(wCenter) < 1e-7 || w * wCenter <= 0.0) return false
        outUv[0] = ((invA * px + invB * py + invC) / w).toFloat()
        outUv[1] = ((invD * px + invE * py + invF) / w).toFloat()
        return outUv[0].isFinite() && outUv[1].isFinite()
    }

    /**
     * Projects `(px, py)` into this quad's local reading-axis frame `(u, v, lenU, lenV)`.
     * Uses exact projective inverse for 3D perspective trapezoids, exact 2x2 affine inverse for
     * sheared parallelograms, and orthonormal projection for standard OBBs.
     * Writes 4 floats into [out]: `[u, v, lenU, lenV]`.
     */
    fun projectPointLocal(px: Float, py: Float, out: FloatArray) {
        if (isPerspective()) {
            val lenU = width().coerceAtLeast(1e-4f)
            val lenV = height().coerceAtLeast(1e-4f)
            if (projectPerspectiveUnit(px, py, out)) {
                val uNorm = out[0]
                val vNorm = out[1]
                val leftH = hypot(blX - tlX, blY - tlY)
                val rightH = hypot(brX - trX, brY - trY)
                val localH = (leftH + (rightH - leftH) * uNorm.coerceIn(0f, 1f)).coerceAtLeast(1e-4f)
                out[0] = uNorm * lenU
                out[1] = vNorm * localH
                out[2] = lenU
                out[3] = localH
                return
            }
            // Vanishing-line rejection: never fall through to affine approximation (prevents false direct hits)
            out[0] = Float.POSITIVE_INFINITY
            out[1] = Float.POSITIVE_INFINITY
            out[2] = lenU
            out[3] = lenV
            return
        }
        val ex = trX - tlX
        val ey = trY - tlY
        val lenU = hypot(ex, ey).coerceAtLeast(1e-4f)
        val fx = blX - tlX
        val fy = blY - tlY
        val lenV = hypot(fx, fy).coerceAtLeast(1e-4f)
        val dx = px - tlX
        val dy = py - tlY
        val det = ex * fy - ey * fx
        if (abs(det) > lenU * lenV * 0.05f && abs(ex * fx + ey * fy) > lenU * lenV * 0.01f) {
            val alpha = (dx * fy - dy * fx) / det
            val beta = (ex * dy - ey * dx) / det
            out[0] = alpha * lenU
            out[1] = beta * lenV
            out[2] = lenU
            out[3] = lenV
            return
        }
        val ux = ex / lenU
        val uy = ey / lenU
        val vSign = if (det < 0f) -1f else 1f
        val vx = -uy * vSign
        val vy = ux * vSign
        out[0] = dx * ux + dy * uy
        out[1] = dx * vx + dy * vy
        out[2] = lenU
        out[3] = lenV
    }

    fun containsPoint(px: Float, py: Float, marginU: Float = 0f, marginV: Float = 0f): Boolean {
        if (isPerspective()) {
            val uv = FloatArray(2)
            // Never fall through to affine approximation when projective inverse rejects
            // a point on/beyond the vanishing line.
            if (!projectPerspectiveUnit(px, py, uv)) return false
            val lenU = width().coerceAtLeast(1e-4f)
            val leftH = hypot(blX - tlX, blY - tlY)
            val rightH = hypot(brX - trX, brY - trY)
            val localH = (leftH + (rightH - leftH) * uv[0].coerceIn(0f, 1f)).coerceAtLeast(1e-4f)
            val u = uv[0] * lenU
            val v = uv[1] * localH
            return u >= -marginU && u <= lenU + marginU && v >= -marginV && v <= localH + marginV
        }
        val ex = trX - tlX
        val ey = trY - tlY
        val lenU = hypot(ex, ey).coerceAtLeast(1e-4f)
        val fx = blX - tlX
        val fy = blY - tlY
        val lenV = hypot(fx, fy).coerceAtLeast(1e-4f)
        val dx = px - tlX
        val dy = py - tlY
        val det = ex * fy - ey * fx
        val u: Float
        val v: Float
        if (abs(det) > lenU * lenV * 0.05f && abs(ex * fx + ey * fy) > lenU * lenV * 0.01f) {
            u = ((dx * fy - dy * fx) / det) * lenU
            v = ((ex * dy - ey * dx) / det) * lenV
        } else {
            val ux = ex / lenU
            val uy = ey / lenU
            val vSign = if (det < 0f) -1f else 1f
            u = dx * ux + dy * uy
            v = dx * (-uy * vSign) + dy * (ux * vSign)
        }
        return u >= -marginU && u <= lenU + marginU && v >= -marginV && v <= lenV + marginV
    }

    /**
     * Signed gap along this quad's reading direction from this quad's trailing edge
     * (`TR..BR` midpoint) to [next]'s leading edge (`TL..BL` midpoint).
     */
    fun orientedGapTo(next: OcrQuad): Float {
        val ex = (trX - tlX) + (brX - blX) + (next.trX - next.tlX) + (next.brX - next.blX)
        val ey = (trY - tlY) + (brY - blY) + (next.trY - next.tlY) + (next.brY - next.blY)
        val len = hypot(ex, ey)
        val ux = if (len > 1e-4f) ex / len else 1f
        val uy = if (len > 1e-4f) ey / len else 0f
        val prevTrailX = (trX + brX) * 0.5f
        val prevTrailY = (trY + brY) * 0.5f
        val nextLeadX = (next.tlX + next.blX) * 0.5f
        val nextLeadY = (next.tlY + next.blY) * 0.5f
        return (nextLeadX - prevTrailX) * ux + (nextLeadY - prevTrailY) * uy
    }

    companion object {
        fun fromRect(r: Rect): OcrQuad = OcrQuad(
            tlX = r.left.toFloat(), tlY = r.top.toFloat(),
            trX = r.right.toFloat(), trY = r.top.toFloat(),
            brX = r.right.toFloat(), brY = r.bottom.toFloat(),
            blX = r.left.toFloat(), blY = r.bottom.toFloat()
        )

        fun fromRectF(r: RectF): OcrQuad = OcrQuad(
            tlX = r.left, tlY = r.top,
            trX = r.right, trY = r.top,
            brX = r.right, brY = r.bottom,
            blX = r.left, blY = r.bottom
        )

        fun fromObb(
            cx: Float,
            cy: Float,
            width: Float,
            height: Float,
            angleRad: Float
        ): OcrQuad {
            val hw = width * 0.5f
            val hh = height * 0.5f
            val ux = cos(angleRad)
            val uy = sin(angleRad)
            val vx = -uy
            val vy = ux
            val dxU = hw * ux
            val dyU = hw * uy
            val dxV = hh * vx
            val dyV = hh * vy
            return OcrQuad(
                tlX = cx - dxU - dxV, tlY = cy - dyU - dyV,
                trX = cx + dxU - dxV, trY = cy + dyU - dyV,
                brX = cx + dxU + dxV, brY = cy + dyU + dyV,
                blX = cx - dxU + dxV, blY = cy - dyU + dyV
            )
        }

        /**
         * Builds the tightest oriented rectangle enclosing all [quads] along their shared reading axis.
         */
        fun enclosingSpan(quads: List<OcrQuad>): OcrQuad {
            require(quads.isNotEmpty())
            if (quads.size == 1) return quads[0]
            var maxDim = 0f
            for (q in quads) {
                val qw = q.width()
                val qh = q.height()
                if (qw > maxDim) maxDim = qw
                if (qh > maxDim) maxDim = qh
            }
            val axisEps = min(0.25f, maxDim * 0.02f).coerceAtLeast(1e-5f)
            if (quads.all { it.isAxisAligned(axisEps) }) {
                var minL = Float.MAX_VALUE
                var minT = Float.MAX_VALUE
                var maxR = -Float.MAX_VALUE
                var maxB = -Float.MAX_VALUE
                for (q in quads) {
                    if (q.tlX < minL) minL = q.tlX
                    if (q.tlY < minT) minT = q.tlY
                    if (q.brX > maxR) maxR = q.brX
                    if (q.brY > maxB) maxB = q.brY
                }
                return OcrQuad(minL, minT, maxR, minT, maxR, maxB, minL, maxB)
            }

            var sumDx = 0f
            var sumDy = 0f
            var sumFx = 0f
            var sumFy = 0f
            for (q in quads) {
                sumDx += (q.trX - q.tlX) + (q.brX - q.blX)
                sumDy += (q.trY - q.tlY) + (q.brY - q.blY)
                sumFx += (q.blX - q.tlX) + (q.brX - q.trX)
                sumFy += (q.blY - q.tlY) + (q.brY - q.trY)
            }
            val len = hypot(sumDx, sumDy)
            val ux: Float
            val uy: Float
            if (len > 1e-4f) {
                ux = sumDx / len
                uy = sumDy / len
            } else {
                val firstAngle = quads[0].angleRad()
                ux = cos(firstAngle)
                uy = sin(firstAngle)
            }

            // Preserve tapered 3D perspective trapezoids when consecutive chars along a line shrink
            // monotonically toward a vanishing point. Find true extreme visual left/right quads
            // across ALL quads (not just first/last) so mixed-Bidi merged runs never truncate.
            var leftQ = quads[0]
            var rightQ = quads[0]
            var minLeadProj = Float.MAX_VALUE
            var maxTrailProj = -Float.MAX_VALUE
            for (q in quads) {
                val leadProj = min(q.tlX * ux + q.tlY * uy, q.blX * ux + q.blY * uy)
                val trailProj = max(q.trX * ux + q.trY * uy, q.brX * ux + q.brY * uy)
                if (leadProj < minLeadProj) {
                    minLeadProj = leadProj
                    leftQ = q
                }
                if (trailProj > maxTrailProj) {
                    maxTrailProj = trailProj
                    rightQ = q
                }
            }
            val hLeft = hypot(leftQ.blX - leftQ.tlX, leftQ.blY - leftQ.tlY)
            val hRight = hypot(rightQ.brX - rightQ.trX, rightQ.brY - rightQ.trY)
            val minH = min(hLeft, hRight).coerceAtLeast(1e-4f)
            val maxH = max(hLeft, hRight)
            val anyPerspective = quads.any { it.isPerspective() }
            val eligibleTrapezoid = leftQ !== rightQ &&
                (anyPerspective || (quads.size >= 3 && maxH / minH >= 1.15f))
            if (eligibleTrapezoid) {
                val cand = OcrQuad(
                    tlX = leftQ.tlX, tlY = leftQ.tlY,
                    trX = rightQ.trX, trY = rightQ.trY,
                    brX = rightQ.brX, brY = rightQ.brY,
                    blX = leftQ.blX, blY = leftQ.blY
                )
                if (cand.isPerspective(0.05f) && isStrictlyConvexQuad(cand)) {
                    val topLen = hypot(cand.trX - cand.tlX, cand.trY - cand.tlY).coerceAtLeast(1e-4f)
                    val botLen = hypot(cand.brX - cand.blX, cand.brY - cand.blY).coerceAtLeast(1e-4f)
                    val maxEdgeDev = maxH * 0.18f
                    val cornerTol = maxH * 0.06f
                    var fitsStraightTrapezoid = true
                    for (q in quads) {
                        val dTop = abs(cross2d(cand.tlX, cand.tlY, cand.trX, cand.trY, (q.tlX + q.trX) * 0.5f, (q.tlY + q.trY) * 0.5f)) / topLen
                        val dBot = abs(cross2d(cand.blX, cand.blY, cand.brX, cand.brY, (q.blX + q.brX) * 0.5f, (q.blY + q.brY) * 0.5f)) / botLen
                        if (dTop > maxEdgeDev || dBot > maxEdgeDev ||
                            !cand.containsPoint(q.tlX, q.tlY, cornerTol, cornerTol) ||
                            !cand.containsPoint(q.trX, q.trY, cornerTol, cornerTol) ||
                            !cand.containsPoint(q.brX, q.brY, cornerTol, cornerTol) ||
                            !cand.containsPoint(q.blX, q.blY, cornerTol, cornerTol)
                        ) {
                            fitsStraightTrapezoid = false
                            break
                        }
                    }
                    if (fitsStraightTrapezoid) return cand
                }
            }

            val lenF = hypot(sumFx, sumFy)
            val fxUnit = if (lenF > 1e-4f) sumFx / lenF else -uy
            val fyUnit = if (lenF > 1e-4f) sumFy / lenF else ux
            val detBasis = ux * fyUnit - uy * fxUnit
            val useAffineBasis = abs(detBasis) > 0.1f && abs(ux * fxUnit + uy * fyUnit) > 0.02f

            if (useAffineBasis) {
                val ox = quads[0].tlX
                val oy = quads[0].tlY
                var minA = Float.MAX_VALUE
                var maxA = -Float.MAX_VALUE
                var minB = Float.MAX_VALUE
                var maxB = -Float.MAX_VALUE
                fun includeAffine(x: Float, y: Float) {
                    val dx = x - ox
                    val dy = y - oy
                    val a = (dx * fyUnit - dy * fxUnit) / detBasis
                    val b = (ux * dy - uy * dx) / detBasis
                    if (a < minA) minA = a
                    if (a > maxA) maxA = a
                    if (b < minB) minB = b
                    if (b > maxB) maxB = b
                }
                for (q in quads) {
                    includeAffine(q.tlX, q.tlY)
                    includeAffine(q.trX, q.trY)
                    includeAffine(q.brX, q.brY)
                    includeAffine(q.blX, q.blY)
                }
                val tlX = ox + minA * ux + minB * fxUnit
                val tlY = oy + minA * uy + minB * fyUnit
                val trX = ox + maxA * ux + minB * fxUnit
                val trY = oy + maxA * uy + minB * fyUnit
                val brX = ox + maxA * ux + maxB * fxUnit
                val brY = oy + maxA * uy + maxB * fyUnit
                val blX = ox + minA * ux + maxB * fxUnit
                val blY = oy + minA * uy + maxB * fyUnit
                return OcrQuad(tlX, tlY, trX, trY, brX, brY, blX, blY)
            }

            val vSign = if (detBasis < 0f) -1f else 1f
            val vx = -uy * vSign
            val vy = ux * vSign

            var minU = Float.MAX_VALUE
            var maxU = -Float.MAX_VALUE
            var minV = Float.MAX_VALUE
            var maxV = -Float.MAX_VALUE

            fun include(x: Float, y: Float) {
                val u = x * ux + y * uy
                val v = x * vx + y * vy
                if (u < minU) minU = u
                if (u > maxU) maxU = u
                if (v < minV) minV = v
                if (v > maxV) maxV = v
            }

            for (q in quads) {
                include(q.tlX, q.tlY)
                include(q.trX, q.trY)
                include(q.brX, q.brY)
                include(q.blX, q.blY)
            }

            val minSpan = min(1f, maxDim * 0.1f).coerceAtLeast(1e-5f)
            val halfW = (maxU - minU).coerceAtLeast(minSpan) * 0.5f
            val halfH = (maxV - minV).coerceAtLeast(minSpan) * 0.5f
            val midU = (minU + maxU) * 0.5f
            val midV = (minV + maxV) * 0.5f
            val cx = midU * ux + midV * vx
            val cy = midU * uy + midV * vy
            val dxU = halfW * ux
            val dyU = halfW * uy
            val dxV = halfH * vx
            val dyV = halfH * vy
            return OcrQuad(
                tlX = cx - dxU - dxV, tlY = cy - dyU - dyV,
                trX = cx + dxU - dxV, trY = cy + dyU - dyV,
                brX = cx + dxU + dxV, brY = cy + dyU + dyV,
                blX = cx - dxU + dxV, blY = cy - dyU + dyV
            )
        }
    }
}

internal data class MinAreaObbResult(
    val cx: Float,
    val cy: Float,
    val width: Float,
    val height: Float,
    val angleRad: Float,
    val hullPerimeter: Float,
    val hullArea: Float
)

/**
 * Computes the exact minimum-area enclosing oriented rectangle (OBB) for a set of 2D points
 * using Andrew's Monotone Chain convex hull + exact edge-aligned bounding evaluation.
 *
 * [pixelFootprintX] and [pixelFootprintY] represent the width/height of a single grid cell
 * in output coordinates so even 1-cell-thick components receive their true spatial thickness.
 */
internal fun computeMinAreaObb(
    xs: FloatArray,
    ys: FloatArray,
    count: Int,
    pixelFootprintX: Float = 1f,
    pixelFootprintY: Float = 1f
): MinAreaObbResult? {
    if (count <= 0) return null
    if (count == 1) {
        val w = pixelFootprintX.coerceAtLeast(1f)
        val h = pixelFootprintY.coerceAtLeast(1f)
        return MinAreaObbResult(xs[0], ys[0], w, h, 0f, 2f * (w + h), w * h)
    }

    val order = IntArray(count) { it }
    sortPointIndices(order, xs, ys, 0, count - 1)

    // Deduplicate identical points after lexicographic sort
    val uxArr = FloatArray(count)
    val uyArr = FloatArray(count)
    var uniqueN = 0
    for (i in 0 until count) {
        val px = xs[order[i]]
        val py = ys[order[i]]
        if (uniqueN == 0 || abs(px - uxArr[uniqueN - 1]) > 1e-4f || abs(py - uyArr[uniqueN - 1]) > 1e-4f) {
            uxArr[uniqueN] = px
            uyArr[uniqueN] = py
            uniqueN++
        }
    }

    if (uniqueN == 1) {
        val w = pixelFootprintX.coerceAtLeast(1f)
        val h = pixelFootprintY.coerceAtLeast(1f)
        return MinAreaObbResult(uxArr[0], uyArr[0], w, h, 0f, 2f * (w + h), w * h)
    }

    // Andrew's Monotone Chain convex hull (CCW in standard coords, CW in screen Y-down coords)
    val hullX = FloatArray(uniqueN * 2)
    val hullY = FloatArray(uniqueN * 2)
    var k = 0
    for (i in 0 until uniqueN) {
        val px = uxArr[i]
        val py = uyArr[i]
        while (k >= 2 && cross2d(hullX[k - 2], hullY[k - 2], hullX[k - 1], hullY[k - 1], px, py) <= 0f) {
            k--
        }
        hullX[k] = px
        hullY[k] = py
        k++
    }
    val lowerEnd = k + 1
    for (i in uniqueN - 2 downTo 0) {
        val px = uxArr[i]
        val py = uyArr[i]
        while (k >= lowerEnd && cross2d(hullX[k - 2], hullY[k - 2], hullX[k - 1], hullY[k - 1], px, py) <= 0f) {
            k--
        }
        hullX[k] = px
        hullY[k] = py
        k++
    }
    val m = if (k > 1) k - 1 else k

    if (m <= 2) {
        val x0 = hullX[0]
        val y0 = hullY[0]
        val x1 = hullX[m - 1]
        val y1 = hullY[m - 1]
        val dx = x1 - x0
        val dy = y1 - y0
        val segLen = hypot(dx, dy)
        val ux = if (segLen > 1e-4f) dx / segLen else 1f
        val uy = if (segLen > 1e-4f) dy / segLen else 0f
        val stepU = abs(ux) * pixelFootprintX + abs(uy) * pixelFootprintY
        val stepV = abs(uy) * pixelFootprintX + abs(ux) * pixelFootprintY
        val w = (segLen + stepU).coerceAtLeast(1f)
        val h = stepV.coerceAtLeast(1f)
        val angle = canonicalReadingAngleRad(ux, uy)
        return MinAreaObbResult(
            cx = (x0 + x1) * 0.5f,
            cy = (y0 + y1) * 0.5f,
            width = w,
            height = h,
            angleRad = angle,
            hullPerimeter = 2f * (w + h),
            hullArea = w * h
        )
    }

    var hullPerimeter = 0f
    var signedArea2 = 0f
    for (i in 0 until m) {
        val next = if (i + 1 < m) i + 1 else 0
        hullPerimeter += hypot(hullX[next] - hullX[i], hullY[next] - hullY[i])
        signedArea2 += hullX[i] * hullY[next] - hullX[next] * hullY[i]
    }
    val hullArea = abs(signedArea2) * 0.5f

    var bestArea = Float.POSITIVE_INFINITY
    var bestUx = 1f
    var bestUy = 0f
    var bestMinU = 0f
    var bestMaxU = 0f
    var bestMinV = 0f
    var bestMaxV = 0f

    fun evaluateDirection(candUx: Float, candUy: Float) {
        val vx = -candUy
        val vy = candUx
        var minU = Float.MAX_VALUE
        var maxU = -Float.MAX_VALUE
        var minV = Float.MAX_VALUE
        var maxV = -Float.MAX_VALUE
        for (j in 0 until m) {
            val px = hullX[j]
            val py = hullY[j]
            val u = px * candUx + py * candUy
            val v = px * vx + py * vy
            if (u < minU) minU = u
            if (u > maxU) maxU = u
            if (v < minV) minV = v
            if (v > maxV) maxV = v
        }
        val stepU = abs(candUx) * pixelFootprintX + abs(candUy) * pixelFootprintY
        val stepV = abs(vx) * pixelFootprintX + abs(vy) * pixelFootprintY
        val w = (maxU - minU) + stepU
        val h = (maxV - minV) + stepV
        val area = w * h
        if (area < bestArea) {
            bestArea = area
            bestUx = candUx
            bestUy = candUy
            bestMinU = minU
            bestMaxU = maxU
            bestMinV = minV
            bestMaxV = maxV
        }
    }

    // Explicitly evaluate axis-aligned first so clean horizontal lines win ties cleanly
    evaluateDirection(1f, 0f)
    for (i in 0 until m) {
        val next = if (i + 1 < m) i + 1 else 0
        val ex = hullX[next] - hullX[i]
        val ey = hullY[next] - hullY[i]
        val len = hypot(ex, ey)
        if (len > 1e-4f) {
            evaluateDirection(ex / len, ey / len)
        }
    }

    val rawStepU = abs(bestUx) * pixelFootprintX + abs(bestUy) * pixelFootprintY
    val rawStepV = abs(bestUy) * pixelFootprintX + abs(bestUx) * pixelFootprintY
    var w = (bestMaxU - bestMinU) + rawStepU
    var h = (bestMaxV - bestMinV) + rawStepV
    var ux = bestUx
    var uy = bestUy
    val midU = (bestMinU + bestMaxU) * 0.5f
    val midV = (bestMinV + bestMaxV) * 0.5f
    val cx = midU * ux - midV * uy
    val cy = midU * uy + midV * ux

    // Ensure width >= height so u always aligns with the long (text reading) axis
    if (w < h) {
        val tmp = w
        w = h
        h = tmp
        val newUx = -uy
        val newUy = ux
        ux = newUx
        uy = newUy
    }

    val angle = canonicalReadingAngleRad(ux, uy)
    val effPerimeter = max(hullPerimeter, 2f * (w + h) * 0.75f).coerceAtLeast(4f)
    return MinAreaObbResult(
        cx = cx,
        cy = cy,
        width = w.coerceAtLeast(1f),
        height = h.coerceAtLeast(1f),
        angleRad = angle,
        hullPerimeter = effPerimeter,
        hullArea = max(hullArea, w * h * 0.25f)
    )
}

/** Projects boundary points onto a fixed target orientation [angleRad] to form a tight OBB. */
internal fun computeFixedAngleObb(
    xs: FloatArray,
    ys: FloatArray,
    count: Int,
    angleRad: Float,
    pixelFootprintX: Float = 1f,
    pixelFootprintY: Float = 1f
): MinAreaObbResult? {
    if (count <= 0) return null
    val ux = cos(angleRad)
    val uy = sin(angleRad)
    val vx = -uy
    val vy = ux
    var minU = Float.MAX_VALUE
    var maxU = -Float.MAX_VALUE
    var minV = Float.MAX_VALUE
    var maxV = -Float.MAX_VALUE
    for (i in 0 until count) {
        val px = xs[i]
        val py = ys[i]
        val u = px * ux + py * uy
        val v = px * vx + py * vy
        if (u < minU) minU = u
        if (u > maxU) maxU = u
        if (v < minV) minV = v
        if (v > maxV) maxV = v
    }
    val stepU = abs(ux) * pixelFootprintX + abs(uy) * pixelFootprintY
    val stepV = abs(vx) * pixelFootprintX + abs(vy) * pixelFootprintY
    val w = ((maxU - minU) + stepU).coerceAtLeast(1f)
    val h = ((maxV - minV) + stepV).coerceAtLeast(1f)
    val midU = (minU + maxU) * 0.5f
    val midV = (minV + maxV) * 0.5f
    val cx = midU * ux + midV * vx
    val cy = midU * uy + midV * vy
    return MinAreaObbResult(
        cx = cx,
        cy = cy,
        width = w,
        height = h,
        angleRad = canonicalReadingAngleRad(ux, uy),
        hullPerimeter = 2f * (w + h),
        hullArea = w * h
    )
}

/**
 * Estimates the fraction of [probe] covered by [container] (`0f..1f`) using a fast
 * 5x3 bilinear sample grid with an immediate AABB rejection check.
 */
internal fun computeQuadCoverageRatio(probe: OcrQuad, container: OcrQuad): Float {
    val pb = probe.boundingRectF()
    val cb = container.boundingRectF()
    if (pb.right <= cb.left || pb.left >= cb.right || pb.bottom <= cb.top || pb.top >= cb.bottom) {
        return 0f
    }
    var hits = 0
    val cols = 5
    val rows = 3
    for (r in 0 until rows) {
        val v = (r + 0.5f) / rows
        for (c in 0 until cols) {
            val u = (c + 0.5f) / cols
            val px = probe.pointAtX(u, v)
            val py = probe.pointAtY(u, v)
            if (container.containsPoint(px, py)) hits++
        }
    }
    return hits.toFloat() / (cols * rows).toFloat()
}

internal fun angularDiffMod180Deg(aDeg: Float, bDeg: Float): Float {
    var d = abs((aDeg - bDeg) % 180f)
    if (d > 90f) d = 180f - d
    return d
}

internal fun canonicalReadingAngleRad(ux: Float, uy: Float): Float {
    val fx: Float
    val fy: Float
    if (ux < -1e-4f || (abs(ux) <= 1e-4f && uy < 0f)) {
        fx = -ux
        fy = -uy
    } else {
        fx = ux
        fy = uy
    }
    return atan2(fy, fx)
}

private fun cross2d(ax: Float, ay: Float, bx: Float, by: Float, cx: Float, cy: Float): Float =
    (bx - ax) * (cy - ay) - (by - ay) * (cx - ax)

internal fun isStrictlyConvexQuad(q: OcrQuad): Boolean {
    val areaScale = (q.width() * q.height()).coerceAtLeast(1e-8f)
    val eps = min(1f, areaScale * 1e-3f)
    val c0 = cross2d(q.tlX, q.tlY, q.trX, q.trY, q.brX, q.brY)
    val c1 = cross2d(q.trX, q.trY, q.brX, q.brY, q.blX, q.blY)
    val c2 = cross2d(q.brX, q.brY, q.blX, q.blY, q.tlX, q.tlY)
    val c3 = cross2d(q.blX, q.blY, q.tlX, q.tlY, q.trX, q.trY)
    return (c0 > eps && c1 > eps && c2 > eps && c3 > eps) ||
        (c0 < -eps && c1 < -eps && c2 < -eps && c3 < -eps)
}

/**
 * Fits a tight 3D perspective trapezoid [OcrQuad] from a DBNet component's boundary points when the
 * contour is genuinely convex and linearly tapered along its reading axis (e.g. a sign or page
 * photographed at a steep side angle). Returns `null` for standard flat OBBs and for concave curved
 * arcs (which are handled separately by the curved-polygon pipeline).
 */
internal fun fitPerspectiveTrapezoidFromBoundary(
    xs: FloatArray,
    ys: FloatArray,
    count: Int,
    obb: MinAreaObbResult,
    areaOrig: Float,
    unclipDist: Float,
    avgScale: Float
): OcrQuad? {
    val obbArea = (obb.width * obb.height).coerceAtLeast(1f)
    if (count < 16 || obb.height < 12f || obb.width / obb.height < 2.2f) return null
    if (obb.hullArea / obbArea > 0.89f) return null
    // Concave banana/arc shapes fill far less of their convex hull; reserve them for curved-arc handling.
    if (areaOrig / obb.hullArea.coerceAtLeast(1f) < 0.72f) return null

    val ux = cos(obb.angleRad)
    val uy = sin(obb.angleRad)
    val vx = -uy
    val vy = ux

    var minU = Float.MAX_VALUE
    var maxU = -Float.MAX_VALUE
    for (i in 0 until count) {
        val u = xs[i] * ux + ys[i] * uy
        if (u < minU) minU = u
        if (u > maxU) maxU = u
    }
    val spanU = (maxU - minU).coerceAtLeast(1f)
    val sliceCount = 10
    val sliceMinV = FloatArray(sliceCount) { Float.MAX_VALUE }
    val sliceMaxV = FloatArray(sliceCount) { -Float.MAX_VALUE }
    val sliceCountArr = IntArray(sliceCount)
    val sliceUSum = FloatArray(sliceCount)

    for (i in 0 until count) {
        val u = xs[i] * ux + ys[i] * uy
        val v = xs[i] * vx + ys[i] * vy
        val k = (((u - minU) / spanU) * sliceCount).toInt().coerceIn(0, sliceCount - 1)
        if (v < sliceMinV[k]) sliceMinV[k] = v
        if (v > sliceMaxV[k]) sliceMaxV[k] = v
        sliceUSum[k] += u
        sliceCountArr[k]++
    }

    // Use inner slices [1..sliceCount-2] for linear regression so rounded DBNet end-caps do not bias slope
    var nFit = 0
    var sumU = 0.0; var sumUU = 0.0
    var sumTop = 0.0; var sumUTop = 0.0
    var sumBot = 0.0; var sumUBot = 0.0
    for (k in 1 until sliceCount - 1) {
        if (sliceCountArr[k] == 0) continue
        val u = (sliceUSum[k] / sliceCountArr[k]).toDouble()
        val vt = sliceMinV[k].toDouble()
        val vb = sliceMaxV[k].toDouble()
        nFit++
        sumU += u; sumUU += u * u
        sumTop += vt; sumUTop += u * vt
        sumBot += vb; sumUBot += u * vb
    }
    if (nFit < 6) return null
    val denom = nFit * sumUU - sumU * sumU
    if (abs(denom) < 1e-3) return null

    val slopeTop = ((nFit * sumUTop - sumU * sumTop) / denom).toFloat()
    val interceptTop = ((sumTop - slopeTop * sumU) / nFit).toFloat()
    val slopeBot = ((nFit * sumUBot - sumU * sumBot) / denom).toFloat()
    val interceptBot = ((sumBot - slopeBot * sumU) / nFit).toFloat()

    // Verify both top and bottom edges follow straight converging lines (reject curved arcs or bumpy noise)
    val maxAllowedResidual = obb.height * 0.16f
    var topShift = 0f
    var botShift = 0f
    for (k in 1 until sliceCount - 1) {
        if (sliceCountArr[k] == 0) continue
        val u = sliceUSum[k] / sliceCountArr[k]
        val predTop = slopeTop * u + interceptTop
        val predBot = slopeBot * u + interceptBot
        if (abs(sliceMinV[k] - predTop) > maxAllowedResidual || abs(sliceMaxV[k] - predBot) > maxAllowedResidual) {
            return null
        }
        val overshootTop = predTop - sliceMinV[k]
        val overshootBot = sliceMaxV[k] - predBot
        if (overshootTop > topShift) topShift = overshootTop
        if (overshootBot > botShift) botShift = overshootBot
    }

    val rawTopL = slopeTop * minU + interceptTop - topShift * 0.5f
    val rawBotL = slopeBot * minU + interceptBot + botShift * 0.5f
    val rawTopR = slopeTop * maxU + interceptTop - topShift * 0.5f
    val rawBotR = slopeBot * maxU + interceptBot + botShift * 0.5f

    val hL = rawBotL - rawTopL
    val hR = rawBotR - rawTopR
    if (hL < 6f || hR < 6f) return null
    val maxH = max(hL, hR)
    val minH = min(hL, hR)
    // Require genuine perspective foreshortening (>= 38% height taper) so ascender/descender
    // asymmetry on flat lines (e.g. 'q'/'p' on left vs '1234' on right) never triggers false warps.
    if (maxH / minH < 1.38f || minH < maxH * 0.20f) return null

    // Require either opposite-sign converging top/bottom slopes OR strong taper (>= 1.58x)
    val topDelta = abs(slopeTop * spanU)
    val botDelta = abs(slopeBot * spanU)
    val oppositeSlopes = (slopeTop * slopeBot < 0f) && topDelta >= maxH * 0.08f && botDelta >= maxH * 0.08f
    if (!oppositeSlopes && maxH / minH < 1.58f) return null

    // Verify monotonic third-by-third height progression (reject step drops from local descenders)
    fun meanSliceHeight(range: IntRange): Float {
        var s = 0f; var c = 0
        for (k in range) {
            if (sliceCountArr[k] > 0) {
                s += (sliceMaxV[k] - sliceMinV[k])
                c++
            }
        }
        return if (c > 0) s / c else -1f
    }
    val hThirdL = meanSliceHeight(1..2)
    val hThirdM = meanSliceHeight(4..5)
    val hThirdR = meanSliceHeight(7..8)
    if (hThirdL <= 0f || hThirdM <= 0f || hThirdR <= 0f) return null
    val totalThirdDiff = abs(hThirdL - hThirdR)
    val monotonicTaper = if (hL > hR) {
        hThirdL > hThirdM && hThirdM > hThirdR &&
            (hThirdL - hThirdM) >= totalThirdDiff * 0.20f &&
            (hThirdM - hThirdR) >= totalThirdDiff * 0.20f
    } else {
        hThirdL < hThirdM && hThirdM < hThirdR &&
            (hThirdM - hThirdL) >= totalThirdDiff * 0.20f &&
            (hThirdR - hThirdM) >= totalThirdDiff * 0.20f
    }
    if (!monotonicTaper) return null

    // Locally proportional unclipping so the narrow far end is never over-expanded relative to its true glyph height
    val avgH = ((hL + hR) * 0.5f).coerceAtLeast(1f)
    val padVL = (unclipDist * (hL / avgH)).coerceIn(1f * avgScale, max(6f * avgScale, hL * 0.65f))
    val padVR = (unclipDist * (hR / avgH)).coerceIn(1f * avgScale, max(6f * avgScale, hR * 0.65f))
    val padUL = (unclipDist * 1.25f * (hL / avgH)).coerceIn(2f * avgScale, max(10f * avgScale, hL * 0.95f))
    val padUR = (unclipDist * 1.25f * (hR / avgH)).coerceIn(2f * avgScale, max(10f * avgScale, hR * 0.95f))

    val uL = minU - padUL
    val uR = maxU + padUR
    val vTL = (slopeTop * uL + interceptTop - topShift * 0.5f) - padVL
    val vBL = (slopeBot * uL + interceptBot + botShift * 0.5f) + padVL
    val vTR = (slopeTop * uR + interceptTop - topShift * 0.5f) - padVR
    val vBR = (slopeBot * uR + interceptBot + botShift * 0.5f) + padVR

    if (vBL - vTL < 6f || vBR - vTR < 6f) return null

    fun toImgX(u: Float, v: Float): Float = u * ux + v * vx
    fun toImgY(u: Float, v: Float): Float = u * uy + v * vy

    val candidate = OcrQuad(
        tlX = toImgX(uL, vTL), tlY = toImgY(uL, vTL),
        trX = toImgX(uR, vTR), trY = toImgY(uR, vTR),
        brX = toImgX(uR, vBR), brY = toImgY(uR, vBR),
        blX = toImgX(uL, vBL), blY = toImgY(uL, vBL)
    )
    return if (candidate.isPerspective(0.08f) && isStrictlyConvexQuad(candidate)) candidate else null
}

/**
 * Piecewise smooth curved ribbon polygon representing arched/curved text lines (e.g. curved labels,
 * bowed open-book baselines, arched stamps). Stores [stationCount] paired upper/lower boundary
 * vertices ordered along the reading arc plus cumulative centerline arc lengths for exact
 * piecewise-projective unwarping into a flat recognition strip and back to tangent character quads.
 */
@Immutable
data class OcrCurvedRibbon(
    val topX: List<Float>,
    val topY: List<Float>,
    val botX: List<Float>,
    val botY: List<Float>,
    val cumArcLen: List<Float>,
    val ribbonHeight: Float
) {
    val stationCount: Int get() = topX.size
    val totalArcLength: Float get() = cumArcLen.lastOrNull()?.coerceAtLeast(1f) ?: 1f

    fun boundingRect(): Rect {
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (i in 0 until stationCount) {
            if (topX[i] < minX) minX = topX[i]
            if (topX[i] > maxX) maxX = topX[i]
            if (botX[i] < minX) minX = botX[i]
            if (botX[i] > maxX) maxX = botX[i]
            if (topY[i] < minY) minY = topY[i]
            if (topY[i] > maxY) maxY = topY[i]
            if (botY[i] < minY) minY = botY[i]
            if (botY[i] > maxY) maxY = botY[i]
        }
        val l = floor(minX).toInt()
        val t = floor(minY).toInt()
        val r = max(l + 1, ceil(maxX).toInt())
        val b = max(t + 1, ceil(maxY).toInt())
        return Rect(l, t, r, b)
    }

    /** Chord-aligned bounding quad for coarse reading-order sorting and overlap checks. */
    fun chordQuad(): OcrQuad {
        val last = (stationCount - 1).coerceAtLeast(0)
        return OcrQuad(
            tlX = topX[0], tlY = topY[0],
            trX = topX[last], trY = topY[last],
            brX = botX[last], brY = botY[last],
            blX = botX[0], blY = botY[0]
        )
    }

    /**
     * Returns `true` when [probe] overlaps the actual curved corridor of this ribbon (not merely
     * its straight chord), preventing duplicate contrast/tile boxes from firing on an arch apex.
     */
    fun overlapsQuad(probe: OcrQuad): Boolean {
        val n = stationCount
        if (n < 2) return false
        val rb = boundingRect()
        val pb = probe.boundingRect()
        if (pb.right <= rb.left || pb.left >= rb.right || pb.bottom <= rb.top || pb.top >= rb.bottom) {
            return false
        }
        val cx = probe.centerX
        val cy = probe.centerY
        var coveredSamples = 0
        for (k in 0 until n - 1) {
            val seg = OcrQuad(
                tlX = topX[k], tlY = topY[k],
                trX = topX[k + 1], trY = topY[k + 1],
                brX = botX[k + 1], brY = botY[k + 1],
                blX = botX[k], blY = botY[k]
            )
            if (seg.containsPoint(cx, cy, marginU = 6f, marginV = 6f)) return true
            if (computeQuadCoverageRatio(probe, seg) >= 0.25f) return true
            if (seg.containsPoint(probe.pointAtX(0.25f, 0.5f), probe.pointAtY(0.25f, 0.5f), 4f, 4f)) coveredSamples++
            if (seg.containsPoint(probe.pointAtX(0.75f, 0.5f), probe.pointAtY(0.75f, 0.5f), 4f, 4f)) coveredSamples++
        }
        return coveredSamples >= 1
    }

    fun translate(dx: Float, dy: Float): OcrCurvedRibbon = OcrCurvedRibbon(
        topX = topX.map { it + dx },
        topY = topY.map { it + dy },
        botX = botX.map { it + dx },
        botY = botY.map { it + dy },
        cumArcLen = cumArcLen,
        ribbonHeight = ribbonHeight
    )

    /** Flips the ribbon's reading direction by 180° (reverses station order and swaps top/bottom edges). */
    fun flipped180(): OcrCurvedRibbon {
        val n = stationCount
        if (n == 0) return this
        val total = totalArcLength
        val newTopX = ArrayList<Float>(n)
        val newTopY = ArrayList<Float>(n)
        val newBotX = ArrayList<Float>(n)
        val newBotY = ArrayList<Float>(n)
        val newCum = ArrayList<Float>(n)
        for (i in 0 until n) {
            val src = n - 1 - i
            newTopX.add(botX[src])
            newTopY.add(botY[src])
            newBotX.add(topX[src])
            newBotY.add(topY[src])
            newCum.add((total - cumArcLen[src]).coerceAtLeast(0f))
        }
        return OcrCurvedRibbon(
            topX = newTopX,
            topY = newTopY,
            botX = newBotX,
            botY = newBotY,
            cumArcLen = newCum,
            ribbonHeight = ribbonHeight
        )
    }

    /**
     * Maps a point `(sx, sy)` on the unrolled horizontal strip `[0..totalArcLength] x [0..stripHeight]`
     * back onto the curved ribbon in source image pixel coordinates.
     */
    fun mapStripPointToImage(sx: Float, sy: Float, stripHeight: Float, outXY: FloatArray) {
        val n = stationCount
        if (n < 2) {
            outXY[0] = topX.firstOrNull() ?: 0f
            outXY[1] = topY.firstOrNull() ?: 0f
            return
        }
        val total = totalArcLength
        val clampedS = sx.coerceIn(0f, total)
        var seg = n - 2
        for (k in 0 until n - 1) {
            if (clampedS <= cumArcLen[k + 1] || k == n - 2) {
                seg = k
                break
            }
        }
        val s0 = cumArcLen[seg]
        val s1 = cumArcLen[seg + 1]
        val t = if (s1 > s0 + 1e-4f) ((clampedS - s0) / (s1 - s0)).coerceIn(0f, 1f) else 0f
        val v = (sy / stripHeight.coerceAtLeast(1f)).coerceIn(-0.25f, 1.25f)

        val tx = topX[seg] + (topX[seg + 1] - topX[seg]) * t
        val ty = topY[seg] + (topY[seg + 1] - topY[seg]) * t
        val bx = botX[seg] + (botX[seg + 1] - botX[seg]) * t
        val by = botY[seg] + (botY[seg + 1] - botY[seg]) * t
        outXY[0] = tx + (bx - tx) * v
        outXY[1] = ty + (by - ty) * v
    }
}

/**
 * Detects a curved text component from its DBNet boundary points and builds a smooth
 * [OcrCurvedRibbon] expanded along local outward normals:
 * 1. Quadratic arch fitter (single arches, arched stamps up to ~120°, bowed book baselines).
 * 2. Cubic polynomial fitter (S-curves / wavy baselines with two inflections).
 * 3. Polar circular-arc fitter (deep horseshoe / round seal arcs spanning ~115°..310°).
 * Returns `null` for straight, flat, or noisy components so OBB and perspective paths remain intact.
 */
internal fun fitCurvedRibbonFromBoundary(
    xs: FloatArray,
    ys: FloatArray,
    count: Int,
    obb: MinAreaObbResult,
    areaOrig: Float,
    avgScale: Float
): OcrCurvedRibbon? {
    val obbArea = (obb.width * obb.height).coerceAtLeast(1f)
    if (count < 20 || obb.height < 18f) return null

    // Deep circular/horseshoe stamps (>115° arc) often have compact square-ish OBBs (aspect < 2.2)
    // and low fill ratio; test polar ring-arc fitting first when the contour is clearly hollow.
    if (areaOrig / obbArea <= 0.58f && areaOrig / obb.hullArea.coerceAtLeast(1f) <= 0.72f) {
        fitDeepCircularArcRibbon(xs, ys, count, areaOrig, avgScale)?.let { return it }
    }

    if (obb.width / obb.height < 1.8f) return null
    if (areaOrig / obbArea > 0.72f || areaOrig / obb.hullArea.coerceAtLeast(1f) > 0.84f) return null

    val ux = cos(obb.angleRad)
    val uy = sin(obb.angleRad)
    val vx = -uy
    val vy = ux

    var minU = Float.MAX_VALUE
    var maxU = -Float.MAX_VALUE
    for (i in 0 until count) {
        val u = xs[i] * ux + ys[i] * uy
        if (u < minU) minU = u
        if (u > maxU) maxU = u
    }
    val spanU = (maxU - minU).coerceAtLeast(1f)
    val sliceCount = 9
    val sliceMinV = FloatArray(sliceCount) { Float.MAX_VALUE }
    val sliceMaxV = FloatArray(sliceCount) { -Float.MAX_VALUE }
    val sliceCnt = IntArray(sliceCount)
    val sliceUSum = FloatArray(sliceCount)

    for (i in 0 until count) {
        val u = xs[i] * ux + ys[i] * uy
        val v = xs[i] * vx + ys[i] * vy
        val k = (((u - minU) / spanU) * sliceCount).toInt().coerceIn(0, sliceCount - 1)
        if (v < sliceMinV[k]) sliceMinV[k] = v
        if (v > sliceMaxV[k]) sliceMaxV[k] = v
        sliceUSum[k] += u
        sliceCnt[k]++
    }

    var populated = 0
    for (k in 0 until sliceCount) if (sliceCnt[k] > 0) populated++
    if (populated < 7 || sliceCnt[0] == 0 || sliceCnt[sliceCount - 1] == 0) return null

    val stationU = FloatArray(sliceCount)
    val stationMidV = FloatArray(sliceCount)
    val stationThick = FloatArray(sliceCount)
    for (k in 0 until sliceCount) {
        if (sliceCnt[k] > 0) {
            stationU[k] = sliceUSum[k] / sliceCnt[k]
            stationMidV[k] = (sliceMinV[k] + sliceMaxV[k]) * 0.5f
            stationThick[k] = (sliceMaxV[k] - sliceMinV[k]).coerceAtLeast(2f)
        }
    }
    for (k in 1 until sliceCount - 1) {
        if (sliceCnt[k] == 0) {
            var prev = k - 1
            while (prev > 0 && sliceCnt[prev] == 0) prev--
            var next = k + 1
            while (next < sliceCount - 1 && sliceCnt[next] == 0) next++
            val frac = (k - prev).toFloat() / (next - prev).coerceAtLeast(1)
            stationU[k] = stationU[prev] + (stationU[next] - stationU[prev]) * frac
            stationMidV[k] = stationMidV[prev] + (stationMidV[next] - stationMidV[prev]) * frac
            stationThick[k] = stationThick[prev] + (stationThick[next] - stationThick[prev]) * frac
        }
    }
    val innerThicks = FloatArray(sliceCount - 2) { stationThick[it + 1] }.apply { sort() }
    val medianThick = innerThicks[innerThicks.size / 2].coerceAtLeast(4f)
    if (medianThick > obb.height * 0.72f) return null
    for (k in 1 until sliceCount - 1) {
        if (stationThick[k] > medianThick * 2.15f || stationThick[k] < medianThick * 0.30f) {
            return null
        }
    }

    val uMid = (minU + maxU) * 0.5f
    val halfSpanU = (spanU * 0.5f).coerceAtLeast(1f)
    val maxAllowedResidual = max(medianThick * 0.45f, 8f)

    // Try degree-2 (parabolic arch) first; if residual fails, try degree-3 (cubic S-wave with 2 inflections)
    val quadCoeffs = fitWeightedPolynomial(stationU, stationMidV, sliceCnt, uMid, halfSpanU, degree = 2)
    val chosenCoeffs: DoubleArray? = if (quadCoeffs != null &&
        abs(quadCoeffs[2]).toFloat() >= max(medianThick * 0.40f, 10f) &&
        checkPolynomialResiduals(quadCoeffs, stationU, stationMidV, sliceCnt, uMid, halfSpanU, maxAllowedResidual)
    ) {
        quadCoeffs
    } else {
        val cubicCoeffs = fitWeightedPolynomial(stationU, stationMidV, sliceCnt, uMid, halfSpanU, degree = 3)
        if (cubicCoeffs != null &&
            checkPolynomialResiduals(cubicCoeffs, stationU, stationMidV, sliceCnt, uMid, halfSpanU, max(medianThick * 0.42f, 8f))
        ) {
            // Compute peak lateral deviation from the chord connecting t=-1 and t=+1
            val vStart = evalPoly(cubicCoeffs, -1.0)
            val vEnd = evalPoly(cubicCoeffs, 1.0)
            var maxChordDev = 0.0
            for (s in 1..15) {
                val t = -1.0 + 2.0 * s / 16.0
                val chordV = vStart + (vEnd - vStart) * ((t + 1.0) * 0.5)
                val dev = abs(evalPoly(cubicCoeffs, t) - chordV)
                if (dev > maxChordDev) maxChordDev = dev
            }
            if (maxChordDev >= max(medianThick * 0.40f, 10f)) cubicCoeffs else null
        } else {
            null
        }
    }
    val coeffs = chosenCoeffs ?: return null
    val outStations = if (coeffs.size >= 4) 13 else 9

    var rawArcLen = 0f
    var prevU = minU
    var prevV = evalPoly(coeffs, -1.0).toFloat()
    for (k in 1 until outStations) {
        val t = -1.0 + 2.0 * k / (outStations - 1)
        val curU = uMid + (t * halfSpanU).toFloat()
        val curV = evalPoly(coeffs, t).toFloat()
        rawArcLen += hypot(curU - prevU, curV - prevV)
        prevU = curU
        prevV = curV
    }
    if (rawArcLen < medianThick * 1.8f) return null

    val effRibbonPerim = (2f * rawArcLen + 2f * medianThick).coerceAtLeast(4f * avgScale)
    val ribbonUnclip = (areaOrig * 1.65f) / effRibbonPerim
    val padV = ribbonUnclip.coerceIn(1.5f * avgScale, max(8f * avgScale, medianThick * 0.78f))
    val padU = (padV * 1.15f).coerceIn(2f * avgScale, max(10f * avgScale, medianThick * 0.95f))
    val halfH = medianThick * 0.5f + padV

    val tMargin = (padU / halfSpanU).toDouble().coerceAtMost(0.28)
    val tStart = -1.0 - tMargin
    val tEnd = 1.0 + tMargin

    val spineX = FloatArray(outStations)
    val spineY = FloatArray(outStations)
    val topX = ArrayList<Float>(outStations)
    val topY = ArrayList<Float>(outStations)
    val botX = ArrayList<Float>(outStations)
    val botY = ArrayList<Float>(outStations)
    val cumArc = ArrayList<Float>(outStations)

    var accArc = 0f
    for (k in 0 until outStations) {
        val frac = k.toDouble() / (outStations - 1)
        val t = tStart + (tEnd - tStart) * frac
        val uVal = uMid + (t * halfSpanU).toFloat()
        val vVal = evalPoly(coeffs, t).toFloat()
        val px = uVal * ux + vVal * vx
        val py = uVal * uy + vVal * vy
        spineX[k] = px
        spineY[k] = py
        if (k > 0) {
            accArc += hypot(px - spineX[k - 1], py - spineY[k - 1])
        }
        cumArc.add(accArc)

        val dvDt = evalPolyDeriv(coeffs, t)
        val dvDu = (dvDt / halfSpanU).toFloat()
        val tx = ux + dvDu * vx
        val ty = uy + dvDu * vy
        val tLen = hypot(tx, ty).coerceAtLeast(1e-3f)
        val nx = -ty / tLen
        val ny = tx / tLen
        topX.add(px - nx * halfH)
        topY.add(py - ny * halfH)
        botX.add(px + nx * halfH)
        botY.add(py + ny * halfH)
    }

    for (k in 0 until outStations - 1) {
        val segQuad = OcrQuad(
            tlX = topX[k], tlY = topY[k],
            trX = topX[k + 1], trY = topY[k + 1],
            brX = botX[k + 1], brY = botY[k + 1],
            blX = botX[k], blY = botY[k]
        )
        if (!isStrictlyConvexQuad(segQuad)) return null
    }

    return OcrCurvedRibbon(
        topX = topX,
        topY = topY,
        botX = botX,
        botY = botY,
        cumArcLen = cumArc,
        ribbonHeight = halfH * 2f
    )
}

private fun evalPoly(c: DoubleArray, t: Double): Double {
    var acc = 0.0
    var p = 1.0
    for (v in c) {
        acc += v * p
        p *= t
    }
    return acc
}

private fun evalPolyDeriv(c: DoubleArray, t: Double): Double {
    var acc = 0.0
    var p = 1.0
    for (i in 1 until c.size) {
        acc += i * c[i] * p
        p *= t
    }
    return acc
}

private fun checkPolynomialResiduals(
    coeffs: DoubleArray,
    stationU: FloatArray,
    stationMidV: FloatArray,
    sliceCnt: IntArray,
    uMid: Float,
    halfSpanU: Float,
    maxResidual: Float
): Boolean {
    for (k in 1 until stationU.size - 1) {
        if (sliceCnt[k] == 0) continue
        val t = ((stationU[k] - uMid) / halfSpanU).toDouble()
        val predV = evalPoly(coeffs, t).toFloat()
        if (abs(stationMidV[k] - predV) > maxResidual) return false
    }
    return true
}

/**
 * Fits a weighted least-squares polynomial `v(t) = sum_{j=0..degree} c_j * t^j` using exact
 * Gaussian elimination with partial pivoting (down-weighting terminal slices 0 and N-1).
 */
private fun fitWeightedPolynomial(
    stationU: FloatArray,
    stationMidV: FloatArray,
    sliceCnt: IntArray,
    uMid: Float,
    halfSpanU: Float,
    degree: Int,
    terminalWeight: Double = 0.20
): DoubleArray? {
    val n = degree + 1
    val mat = Array(n) { DoubleArray(n + 1) }
    val powers = DoubleArray(2 * degree + 1)
    for (k in stationU.indices) {
        if (sliceCnt[k] == 0) continue
        val w = if (k == 0 || k == stationU.lastIndex) terminalWeight else 1.0
        val t = ((stationU[k] - uMid) / halfSpanU).toDouble()
        val v = stationMidV[k].toDouble()
        powers[0] = 1.0
        for (p in 1..2 * degree) powers[p] = powers[p - 1] * t
        for (r in 0 until n) {
            for (c in 0 until n) mat[r][c] += w * powers[r + c]
            mat[r][n] += w * powers[r] * v
        }
    }
    for (col in 0 until n) {
        var pivot = col
        var maxAbs = abs(mat[col][col])
        for (r in col + 1 until n) {
            val a = abs(mat[r][col])
            if (a > maxAbs) {
                maxAbs = a
                pivot = r
            }
        }
        if (maxAbs < 1e-8) return null
        if (pivot != col) {
            val tmp = mat[col]
            mat[col] = mat[pivot]
            mat[pivot] = tmp
        }
        val diag = mat[col][col]
        for (r in col + 1 until n) {
            val factor = mat[r][col] / diag
            for (c in col..n) mat[r][c] -= factor * mat[col][c]
        }
    }
    val sol = DoubleArray(n)
    for (r in n - 1 downTo 0) {
        var rhs = mat[r][n]
        for (c in r + 1 until n) rhs -= mat[r][c] * sol[c]
        sol[r] = rhs / mat[r][r]
        if (!sol[r].isFinite()) return null
    }
    return sol
}

/**
 * Fits a polar circular-arc [OcrCurvedRibbon] for deep horseshoe / round-seal text spanning
 * roughly `115°..310°` around a hollow center where Cartesian `(u, v)` projection folds over itself.
 */
internal fun fitDeepCircularArcRibbon(
    xs: FloatArray,
    ys: FloatArray,
    count: Int,
    areaOrig: Float,
    avgScale: Float
): OcrCurvedRibbon? {
    if (count < 24) return null

    // Kasa algebraic circle least squares: 2*cx*x + 2*cy*y + c = x^2 + y^2 (centered for numerical stability)
    var meanX = 0.0
    var meanY = 0.0
    for (i in 0 until count) {
        meanX += xs[i]
        meanY += ys[i]
    }
    meanX /= count
    meanY /= count

    var sxx = 0.0; var sxy = 0.0; var syy = 0.0
    var sxr = 0.0; var syr = 0.0
    for (i in 0 until count) {
        val dx = xs[i] - meanX
        val dy = ys[i] - meanY
        val r2 = dx * dx + dy * dy
        sxx += dx * dx
        sxy += dx * dy
        syy += dy * dy
        sxr += dx * r2
        syr += dy * r2
    }
    val det = 2.0 * (sxx * syy - sxy * sxy)
    if (abs(det) < 1e-4) return null
    val cx = (meanX + (sxr * syy - syr * sxy) / det).toFloat()
    val cy = (meanY + (sxx * syr - sxy * sxr) / det).toFloat()
    if (!cx.isFinite() || !cy.isFinite()) return null

    // Bin boundary points into 36 angular sectors (10 deg each) to check ring uniformity & arc span
    val numBins = 36
    val binMinR = FloatArray(numBins) { Float.MAX_VALUE }
    val binMaxR = FloatArray(numBins) { -Float.MAX_VALUE }
    val binCnt = IntArray(numBins)
    val binRSum = FloatArray(numBins)
    val twoPi = (2.0 * PI).toFloat()

    for (i in 0 until count) {
        val dx = xs[i] - cx
        val dy = ys[i] - cy
        val r = hypot(dx, dy)
        var ang = atan2(dy, dx)
        if (ang < 0f) ang += twoPi
        val b = ((ang / twoPi) * numBins).toInt().coerceIn(0, numBins - 1)
        if (r < binMinR[b]) binMinR[b] = r
        if (r > binMaxR[b]) binMaxR[b] = r
        binRSum[b] += r
        binCnt[b]++
    }

    val occupiedBins = ArrayList<Int>(numBins)
    val midRadii = ArrayList<Float>(numBins)
    val thicknesses = ArrayList<Float>(numBins)
    for (b in 0 until numBins) {
        if (binCnt[b] > 0) {
            occupiedBins.add(b)
            midRadii.add((binMinR[b] + binMaxR[b]) * 0.5f)
            thicknesses.add((binMaxR[b] - binMinR[b]).coerceAtLeast(2f))
        }
    }
    if (occupiedBins.size < 11) return null // Need >= ~110 deg angular arc

    midRadii.sort()
    thicknesses.sort()
    val rMid = midRadii[midRadii.size / 2]
    val medianThick = thicknesses[thicknesses.size / 2].coerceAtLeast(4f)
    if (rMid < 18f || medianThick > rMid * 1.10f || rMid - medianThick * 0.5f < medianThick * 0.35f) {
        return null
    }

    // Verify circular ring radial consistency across occupied bins
    val maxRadialDrift = max(medianThick * 0.55f, rMid * 0.14f)
    var consistentBins = 0
    for (b in occupiedBins) {
        val bMid = (binMinR[b] + binMaxR[b]) * 0.5f
        val bThick = binMaxR[b] - binMinR[b]
        if (abs(bMid - rMid) <= maxRadialDrift && bThick <= medianThick * 2.3f) {
            consistentBins++
        }
    }
    if (consistentBins * 10 < occupiedBins.size * 8) return null

    // Find the largest contiguous empty angular gap to determine arc start & end angles (CW in screen Y-down coords)
    var bestGapLen = 0
    var bestGapStart = 0
    var run = 0
    for (step in 0 until numBins * 2) {
        val b = step % numBins
        if (binCnt[b] == 0) {
            run++
            if (run > bestGapLen) {
                bestGapLen = run
                bestGapStart = (b - run + 1 + numBins) % numBins
            }
        } else {
            run = 0
        }
    }
    if (bestGapLen >= numBins) return null
    val occupiedSpanBins = numBins - bestGapLen
    val arcSpanDeg = occupiedSpanBins * (360f / numBins)
    if (arcSpanDeg < 115f || arcSpanDeg > 325f) return null

    val binRad = twoPi / numBins
    val startBin = (bestGapStart + bestGapLen) % numBins
    val rawStartRad = startBin * binRad
    val rawArcRad = occupiedSpanBins * binRad
    val rawArcLen = rMid * rawArcRad
    if (rawArcLen < medianThick * 2.2f) return null

    val effPerim = (2f * rawArcLen + 2f * medianThick).coerceAtLeast(4f * avgScale)
    val ribbonUnclip = (areaOrig * 1.55f) / effPerim
    val padV = ribbonUnclip.coerceIn(1.5f * avgScale, max(8f * avgScale, medianThick * 0.72f))
    val padU = (padV * 1.05f).coerceIn(2f * avgScale, max(10f * avgScale, medianThick * 0.85f))
    val halfH = min(medianThick * 0.5f + padV, rMid * 0.82f)
    val rOuter = rMid + halfH
    val rInner = (rMid - halfH).coerceAtLeast(4f)
    if (rOuter - rInner < 6f) return null

    val maxGapRad = bestGapLen * binRad
    val angMargin = (padU / rMid).coerceAtMost(maxGapRad * 0.30f)
    val thetaStart = rawStartRad - angMargin
    val totalSweep = rawArcRad + 2f * angMargin

    val stations = 15
    val topX = ArrayList<Float>(stations)
    val topY = ArrayList<Float>(stations)
    val botX = ArrayList<Float>(stations)
    val botY = ArrayList<Float>(stations)
    val cumArc = ArrayList<Float>(stations)
    var prevMx = 0f
    var prevMy = 0f
    var accArc = 0f

    for (k in 0 until stations) {
        val frac = k.toFloat() / (stations - 1)
        val theta = thetaStart + totalSweep * frac
        val ca = cos(theta)
        val sa = sin(theta)
        val mx = cx + rMid * ca
        val my = cy + rMid * sa
        if (k > 0) accArc += hypot(mx - prevMx, my - prevMy)
        prevMx = mx
        prevMy = my
        cumArc.add(accArc)
        // Outer edge = top (ascent), inner edge = bottom (descent) for CW reading sweep over top arch
        topX.add(cx + rOuter * ca)
        topY.add(cy + rOuter * sa)
        botX.add(cx + rInner * ca)
        botY.add(cy + rInner * sa)
    }

    for (k in 0 until stations - 1) {
        val segQuad = OcrQuad(
            tlX = topX[k], tlY = topY[k],
            trX = topX[k + 1], trY = topY[k + 1],
            brX = botX[k + 1], brY = botY[k + 1],
            blX = botX[k], blY = botY[k]
        )
        if (!isStrictlyConvexQuad(segQuad)) return null
    }

    return OcrCurvedRibbon(
        topX = topX,
        topY = topY,
        botX = botX,
        botY = botY,
        cumArcLen = cumArc,
        ribbonHeight = rOuter - rInner
    )
}

/**
 * Refines a coarse DBNet-fitted [OcrCurvedRibbon] against the actual connected ink glyphs detected
 * inside its first unrolled strip. Compensates for DBNet shrink-map flattening on curved arches,
 * S-waves, and stamps so the final centerline and per-character tangents lock onto the true ink.
 * Returns `null` when the initial ribbon is already vertically flat or lacks clean glyph evidence.
 */
internal fun refineCurvedRibbonFromStripGlyphs(
    ribbon: OcrCurvedRibbon,
    rawStripHeight: Float,
    glyphs: List<Rect>
): OcrCurvedRibbon? {
    if (glyphs.size < 5 || rawStripHeight < 8f || ribbon.stationCount < 3) return null
    val sortedH = glyphs.map { it.height() }.sorted()
    val medH = sortedH[sortedH.size / 2].toFloat().coerceAtLeast(6f)
    val valid = glyphs
        .filter { it.height() >= medH * 0.45f && it.height() <= medH * 1.65f }
        .sortedBy { it.exactCenterX() }
    if (valid.size < 5) return null

    val sMin = valid.first().exactCenterX()
    val sMax = valid.last().exactCenterX()
    val sSpan = sMax - sMin
    if (sSpan < max(rawStripHeight * 1.25f, medH * 3.0f)) return null

    val m = valid.size
    val gs = FloatArray(m)
    val gy = FloatArray(m)
    val cnt = IntArray(m) { 1 }
    var sumY = 0f
    var minY = Float.MAX_VALUE
    var maxY = -Float.MAX_VALUE
    for (i in 0 until m) {
        val g = valid[i]
        val cx = g.exactCenterX()
        val cy = g.exactCenterY()
        gs[i] = cx
        gy[i] = cy
        sumY += cy
        if (cy < minY) minY = cy
        if (cy > maxY) maxY = cy
    }
    val ySpan = maxY - minY
    if (ySpan < max(3.0f, medH * 0.10f)) return null

    val meanY = sumY / m
    var varSum = 0.0
    for (i in 0 until m) {
        val d = (gy[i] - meanY).toDouble()
        varSum += d * d
    }
    val rawStdY = sqrt(varSum / m).toFloat().coerceAtLeast(1e-3f)

    val sMid = (sMin + sMax) * 0.5f
    val halfS = (sSpan * 0.5f).coerceAtLeast(1f)
    val degree = if (ribbon.stationCount == 13 && m >= 7) 3 else 2
    val coeffs = fitWeightedPolynomial(gs, gy, cnt, sMid, halfS, degree = degree, terminalWeight = 1.0)
        ?: return null

    var resSum = 0.0
    val halfHeights = FloatArray(m)
    for (i in 0 until m) {
        val t = ((gs[i] - sMid) / halfS).toDouble()
        val predY = evalPoly(coeffs, t).toFloat()
        val err = (gy[i] - predY).toDouble()
        resSum += err * err
        val g = valid[i]
        halfHeights[i] = max(abs(g.top - predY), abs(g.bottom - predY))
    }
    val fitRms = sqrt(resSum / m).toFloat()
    if (fitRms > max(medH * 0.25f, 4.5f) || fitRms >= rawStdY * 0.72f) return null

    halfHeights.sort()
    val p85HalfH = halfHeights[((m - 1) * 0.85f).toInt().coerceIn(0, m - 1)]
    val padV = max(medH * 0.30f, 6f).coerceAtMost(20f)
    val tightHalfH = (p85HalfH + padV).coerceIn(medH * 0.55f, rawStripHeight * 0.62f)

    val minL = glyphs.minOf { it.left }.toFloat()
    val maxR = glyphs.maxOf { it.right }.toFloat()
    val padS = max(medH * 0.45f, 10f)
    val sStart = (minL - padS).coerceAtLeast(0f)
    val sEnd = (maxR + padS).coerceAtMost(ribbon.totalArcLength)
    if (sEnd - sStart < medH * 2.0f) return null

    val outStations = max(ribbon.stationCount, 11)
    val spineX = FloatArray(outStations)
    val spineY = FloatArray(outStations)
    val oldDownX = FloatArray(outStations)
    val oldDownY = FloatArray(outStations)
    val pt = FloatArray(2)
    val ptTop = FloatArray(2)
    val ptBot = FloatArray(2)

    for (k in 0 until outStations) {
        val frac = k.toFloat() / (outStations - 1)
        val sk = sStart + (sEnd - sStart) * frac
        val tk = ((sk - sMid) / halfS).toDouble().coerceIn(-1.25, 1.25)
        val yk = evalPoly(coeffs, tk).toFloat().coerceIn(-rawStripHeight * 0.15f, rawStripHeight * 1.15f)
        ribbon.mapStripPointToImage(sk, yk, rawStripHeight, pt)
        spineX[k] = pt[0]
        spineY[k] = pt[1]
        ribbon.mapStripPointToImage(sk, 0f, rawStripHeight, ptTop)
        ribbon.mapStripPointToImage(sk, rawStripHeight, rawStripHeight, ptBot)
        oldDownX[k] = ptBot[0] - ptTop[0]
        oldDownY[k] = ptBot[1] - ptTop[1]
    }

    val topX = ArrayList<Float>(outStations)
    val topY = ArrayList<Float>(outStations)
    val botX = ArrayList<Float>(outStations)
    val botY = ArrayList<Float>(outStations)
    val cumArc = ArrayList<Float>(outStations)
    var accArc = 0f

    for (k in 0 until outStations) {
        if (k > 0) {
            accArc += hypot(spineX[k] - spineX[k - 1], spineY[k] - spineY[k - 1])
        }
        cumArc.add(accArc)

        val prevIdx = (k - 1).coerceAtLeast(0)
        val nextIdx = (k + 1).coerceAtMost(outStations - 1)
        val tx = spineX[nextIdx] - spineX[prevIdx]
        val ty = spineY[nextIdx] - spineY[prevIdx]
        val tLen = hypot(tx, ty).coerceAtLeast(1e-3f)
        var nx = -ty / tLen
        var ny = tx / tLen
        if (nx * oldDownX[k] + ny * oldDownY[k] < 0f) {
            nx = -nx
            ny = -ny
        }
        topX.add(spineX[k] - nx * tightHalfH)
        topY.add(spineY[k] - ny * tightHalfH)
        botX.add(spineX[k] + nx * tightHalfH)
        botY.add(spineY[k] + ny * tightHalfH)
    }

    if (accArc < medH * 1.8f) return null
    for (k in 0 until outStations - 1) {
        val segQuad = OcrQuad(
            tlX = topX[k], tlY = topY[k],
            trX = topX[k + 1], trY = topY[k + 1],
            brX = botX[k + 1], brY = botY[k + 1],
            blX = botX[k], blY = botY[k]
        )
        if (!isStrictlyConvexQuad(segQuad)) return null
    }

    return OcrCurvedRibbon(
        topX = topX,
        topY = topY,
        botX = botX,
        botY = botY,
        cumArcLen = cumArc,
        ribbonHeight = tightHalfH * 2f
    )
}

private fun sortPointIndices(order: IntArray, xs: FloatArray, ys: FloatArray, lo: Int, hi: Int) {
    if (lo >= hi) return
    if (hi - lo <= 16) {
        for (i in lo + 1..hi) {
            val key = order[i]
            val kx = xs[key]
            val ky = ys[key]
            var j = i - 1
            while (j >= lo && comparePoint(xs[order[j]], ys[order[j]], kx, ky) > 0) {
                order[j + 1] = order[j]
                j--
            }
            order[j + 1] = key
        }
        return
    }
    val mid = (lo + hi) ushr 1
    val pivotIdx = order[mid]
    val px = xs[pivotIdx]
    val py = ys[pivotIdx]
    var i = lo
    var j = hi
    while (i <= j) {
        while (comparePoint(xs[order[i]], ys[order[i]], px, py) < 0) i++
        while (comparePoint(xs[order[j]], ys[order[j]], px, py) > 0) j--
        if (i <= j) {
            val tmp = order[i]
            order[i] = order[j]
            order[j] = tmp
            i++
            j--
        }
    }
    if (lo < j) sortPointIndices(order, xs, ys, lo, j)
    if (i < hi) sortPointIndices(order, xs, ys, i, hi)
}

private fun comparePoint(ax: Float, ay: Float, bx: Float, by: Float): Int {
    val dx = ax.compareTo(bx)
    return if (dx != 0) dx else ay.compareTo(by)
}
