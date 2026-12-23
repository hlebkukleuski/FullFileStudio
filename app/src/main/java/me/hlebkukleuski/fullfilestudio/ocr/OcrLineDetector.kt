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
 *
 * Character recognition dictionaries and ONNX model integration adapted and modified from
 * PaddleOCR (https://github.com/PaddlePaddle/PaddleOCR, ppocr/utils/dict/),
 * Copyright (c) 2020-2026 PaddlePaddle Authors, licensed under the Apache License, Version 2.0.
 * Modified for FullFileStudio in 2026.
 */

package me.hlebkukleuski.fullfilestudio.ocr

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal data class DetectedTextBox(
    val quad: OcrQuad,
    val aabb: Rect = quad.boundingRect(),
    val angleDeg: Float = quad.angleDeg(),
    val fromDbNet: Boolean = false,
    val curvedRibbon: OcrCurvedRibbon? = null
) {
    companion object {
        fun fromRect(rect: Rect, fromDbNet: Boolean = false): DetectedTextBox =
            DetectedTextBox(
                quad = OcrQuad.fromRect(rect),
                aabb = Rect(rect),
                angleDeg = 0f,
                fromDbNet = fromDbNet
            )
    }
}

internal fun postProcessDbNet(
    probPlane: Array<FloatArray>,
    detW: Int,
    detH: Int,
    origW: Int,
    origH: Int
): List<Rect> = postProcessDbNetOriented(probPlane, detW, detH, origW, origH).map { it.aabb }

internal fun postProcessDbNetOriented(
    probPlane: Array<FloatArray>,
    detW: Int,
    detH: Int,
    origW: Int,
    origH: Int,
    detIsPpOcrV6: Boolean = false
): List<DetectedTextBox> {
    data class RawDbComponent(
        val obb: MinAreaObbResult,
        val areaOrig: Float,
        val minC: Int,
        val maxC: Int,
        val minR: Int,
        val maxR: Int,
        val bx: FloatArray,
        val by: FloatArray,
        val bCount: Int
    )

    val rawComponents = ArrayList<RawDbComponent>()
    val scaleX = origW.toFloat() / detW.coerceAtLeast(1)
    val scaleY = origH.toFloat() / detH.coerceAtLeast(1)
    try {
        val total = detH * detW
        val visited = BooleanArray(total)
        val queue = IntArray(total)
        val scratchBx = FloatArray(total)
        val scratchBy = FloatArray(total)
        val thresh = if (detIsPpOcrV6) 0.30f else 0.26f
        val minMeanProb = if (detIsPpOcrV6) 0.42f else 0.32f

        for (r in 0 until detH) {
            val rowOff = r * detW
            val probRow = probPlane[r]
            for (c in 0 until detW) {
                val flatIdx = rowOff + c
                if (!visited[flatIdx] && probRow[c] > thresh) {
                    var minR = r
                    var maxR = r
                    var minC = c
                    var maxC = c
                    var probSum = 0f
                    var pixelCount = 0
                    var bCount = 0

                    var qHead = 0
                    var qTail = 0
                    queue[qTail++] = (r shl 16) or c
                    visited[flatIdx] = true

                    while (qHead < qTail) {
                        val curr = queue[qHead++]
                        val cr = curr ushr 16
                        val cc = curr and 0xFFFF
                        probSum += probPlane[cr][cc]
                        pixelCount++

                        if (cr < minR) minR = cr
                        if (cr > maxR) maxR = cr
                        if (cc < minC) minC = cc
                        if (cc > maxC) maxC = cc

                        var isBoundary = false
                        if (cr > 0) {
                            val nr = cr - 1
                            val nIdx = nr * detW + cc
                            if (probPlane[nr][cc] > thresh) {
                                if (!visited[nIdx]) {
                                    visited[nIdx] = true
                                    queue[qTail++] = (nr shl 16) or cc
                                }
                            } else isBoundary = true
                        } else isBoundary = true

                        if (cr + 1 < detH) {
                            val nr = cr + 1
                            val nIdx = nr * detW + cc
                            if (probPlane[nr][cc] > thresh) {
                                if (!visited[nIdx]) {
                                    visited[nIdx] = true
                                    queue[qTail++] = (nr shl 16) or cc
                                }
                            } else isBoundary = true
                        } else isBoundary = true

                        if (cc > 0) {
                            val nc = cc - 1
                            val nIdx = cr * detW + nc
                            if (probPlane[cr][nc] > thresh) {
                                if (!visited[nIdx]) {
                                    visited[nIdx] = true
                                    queue[qTail++] = (cr shl 16) or nc
                                }
                            } else isBoundary = true
                        } else isBoundary = true

                        if (cc + 1 < detW) {
                            val nc = cc + 1
                            val nIdx = cr * detW + nc
                            if (probPlane[cr][nc] > thresh) {
                                if (!visited[nIdx]) {
                                    visited[nIdx] = true
                                    queue[qTail++] = (cr shl 16) or nc
                                }
                            } else isBoundary = true
                        } else isBoundary = true

                        if (isBoundary) {
                            scratchBx[bCount] = (cc + 0.5f) * scaleX
                            scratchBy[bCount] = (cr + 0.5f) * scaleY
                            bCount++
                        }
                    }

                    val boxW = maxC - minC + 1
                    val boxH = maxR - minR + 1
                    val meanProb = probSum / pixelCount.coerceAtLeast(1)
                    if (boxW >= 2 && boxH >= 2 && meanProb >= minMeanProb && bCount > 0) {
                        val obb = computeMinAreaObb(
                            xs = scratchBx,
                            ys = scratchBy,
                            count = bCount,
                            pixelFootprintX = scaleX,
                            pixelFootprintY = scaleY
                        ) ?: continue
                        val areaOrig = pixelCount.toFloat() * scaleX * scaleY
                        val obbArea = (obb.width * obb.height).coerceAtLeast(1f)
                        val needsBoundaryCopy = (obb.width / obb.height.coerceAtLeast(1f) < 1.75f) ||
                            abs(obb.angleRad * (180.0 / PI)) < 3.0 ||
                            (obb.hullArea / obbArea < 0.90f) ||
                            (areaOrig / obbArea < 0.74f)
                        val bxCopy = if (needsBoundaryCopy) scratchBx.copyOf(bCount) else FloatArray(0)
                        val byCopy = if (needsBoundaryCopy) scratchBy.copyOf(bCount) else FloatArray(0)
                        rawComponents.add(
                            RawDbComponent(
                                obb = obb,
                                areaOrig = areaOrig,
                                minC = minC,
                                maxC = maxC,
                                minR = minR,
                                maxR = maxR,
                                bx = bxCopy,
                                by = byCopy,
                                bCount = if (needsBoundaryCopy) bCount else 0
                            )
                        )
                    }
                }
            }
        }
    } catch (_: Throwable) {
    }

    if (rawComponents.isEmpty()) return emptyList()

    // Compute dominant page angle from elongated components so short words inherit reliable orientation
    val elongated = rawComponents.filter { it.obb.width / it.obb.height.coerceAtLeast(1f) >= 2.0f }
    val dominantAngleDeg = estimateDominantClusterAngleDeg(
        anglesDeg = elongated.map { (it.obb.angleRad * (180.0 / PI)).toFloat() },
        weights = elongated.map { it.obb.width }
    )
    val pageIsAxisAligned = dominantAngleDeg == null || abs(dominantAngleDeg) < 1.5f

    val avgScale = sqrt(scaleX * scaleY)
    val boxes = ArrayList<DetectedTextBox>(rawComponents.size)
    for (comp in rawComponents) {
        var obb = comp.obb
        var angleDeg = (obb.angleRad * (180.0 / PI)).toFloat()
        val aspect = obb.width / obb.height.coerceAtLeast(1f)

        // Short/nearly-square words (and single tall upright glyphs like "Σ", "F", "8" whose
        // minAreaRect snaps to ±90° solely because H/W ≈ 1.4..1.7) have ambiguous OBB angles;
        // regularize them to the page/neighbor orientation without flattening lone tilted signs.
        if (aspect < 1.75f && comp.bCount > 0) {
            val neighborAngles = ArrayList<Float>()
            val neighborWeights = ArrayList<Float>()
            val searchRadius = max(obb.width, obb.height) * 5.0f
            for (other in elongated) {
                val dist = hypot(other.obb.cx - obb.cx, other.obb.cy - obb.cy)
                if (dist <= searchRadius) {
                    neighborAngles.add((other.obb.angleRad * (180.0 / PI)).toFloat())
                    neighborWeights.add(other.obb.width / (1f + dist / searchRadius))
                }
            }
            val confirmedAngleDeg = estimateDominantClusterAngleDeg(neighborAngles, neighborWeights)
                ?: dominantAngleDeg
            val isLoneTallSingleGlyph = aspect < 1.75f && abs(abs(angleDeg) - 90f) < 12f
            if (confirmedAngleDeg != null || aspect < 1.65f || isLoneTallSingleGlyph) {
                val targetAngleDeg = confirmedAngleDeg ?: 0f
                val targetRad = (targetAngleDeg * (PI / 180.0)).toFloat()
                computeFixedAngleObb(comp.bx, comp.by, comp.bCount, targetRad, scaleX, scaleY)?.let { candidate ->
                    val candArea = candidate.width * candidate.height
                    val origArea = obb.width * obb.height
                    if (confirmedAngleDeg != null || candArea <= origArea * 1.15f) {
                        obb = candidate
                        angleDeg = targetAngleDeg
                    }
                }
            }
        }

        // Snap sub-2.2° quantization jitter to exact 0° on upright pages so flat documents stay pixel-crisp
        val effPerimeter = max(obb.hullPerimeter, 2f * (obb.width + obb.height) * 0.75f).coerceAtLeast(4f * avgScale)
        val unclipDist = (comp.areaOrig * if (detIsPpOcrV6) 1.54f else 1.65f) / effPerimeter

        // Check for genuine 3D perspective trapezoid before snapping to a flat OBB/rect
        val perspectiveQuad = if (comp.bCount >= 16) {
            fitPerspectiveTrapezoidFromBoundary(
                xs = comp.bx,
                ys = comp.by,
                count = comp.bCount,
                obb = obb,
                areaOrig = comp.areaOrig,
                unclipDist = unclipDist,
                avgScale = avgScale
            )
        } else {
            null
        }
        val curvedRibbon = if (perspectiveQuad == null && comp.bCount >= 20) {
            fitCurvedRibbonFromBoundary(
                xs = comp.bx,
                ys = comp.by,
                count = comp.bCount,
                obb = obb,
                areaOrig = comp.areaOrig,
                avgScale = avgScale
            )
        } else {
            null
        }
        val snapToZero = perspectiveQuad == null && curvedRibbon == null && pageIsAxisAligned && abs(angleDeg) < 2.2f

        if (curvedRibbon != null) {
            val chord = curvedRibbon.chordQuad()
            val rawAabb = curvedRibbon.boundingRect()
            val clampedAabb = Rect(
                rawAabb.left.coerceIn(0, (origW - 2).coerceAtLeast(0)),
                rawAabb.top.coerceIn(0, (origH - 2).coerceAtLeast(0)),
                rawAabb.right.coerceIn(1, origW.coerceAtLeast(1)),
                rawAabb.bottom.coerceIn(1, origH.coerceAtLeast(1))
            )
            boxes.add(
                DetectedTextBox(
                    quad = chord,
                    aabb = clampedAabb,
                    angleDeg = chord.angleDeg(),
                    fromDbNet = true,
                    curvedRibbon = curvedRibbon
                )
            )
        } else if (perspectiveQuad != null) {
            val rawAabb = perspectiveQuad.boundingRect()
            val clampedAabb = Rect(
                rawAabb.left.coerceIn(0, (origW - 2).coerceAtLeast(0)),
                rawAabb.top.coerceIn(0, (origH - 2).coerceAtLeast(0)),
                rawAabb.right.coerceIn(1, origW.coerceAtLeast(1)),
                rawAabb.bottom.coerceIn(1, origH.coerceAtLeast(1))
            )
            boxes.add(
                DetectedTextBox(
                    quad = perspectiveQuad,
                    aabb = clampedAabb,
                    angleDeg = perspectiveQuad.angleDeg(),
                    fromDbNet = true
                )
            )
        } else if (snapToZero) {
            val boxHDet = (comp.maxR - comp.minR + 1).coerceAtLeast(1)
            val unclipDistDet = unclipDist / avgScale.coerceAtLeast(0.01f)
            val unclipY = unclipDistDet.roundToInt().coerceIn(1, maxOf(6, (boxHDet * 0.65f).roundToInt()))
            val unclipX = (unclipDistDet * 1.25f).roundToInt().coerceIn(2, maxOf(10, (boxHDet * 0.95f).roundToInt()))
            val left = ((comp.minC - unclipX) * scaleX).roundToInt().coerceIn(0, origW - 2)
            val top = ((comp.minR - unclipY) * scaleY).roundToInt().coerceIn(0, origH - 2)
            val right = ((comp.maxC + 1 + unclipX) * scaleX).roundToInt().coerceIn(left + 1, origW)
            val bottom = ((comp.maxR + 1 + unclipY) * scaleY).roundToInt().coerceIn(top + 1, origH)
            boxes.add(DetectedTextBox.fromRect(Rect(left, top, right, bottom), fromDbNet = true))
        } else {
            val padV = unclipDist.coerceIn(1f * avgScale, max(6f * avgScale, obb.height * 0.65f))
            val padU = (unclipDist * 1.25f).coerceIn(2f * avgScale, max(10f * avgScale, obb.height * 0.95f))
            val expandedQuad = OcrQuad.fromObb(
                cx = obb.cx,
                cy = obb.cy,
                width = obb.width + 2f * padU,
                height = obb.height + 2f * padV,
                angleRad = obb.angleRad
            )
            val rawAabb = expandedQuad.boundingRect()
            val clampedAabb = Rect(
                rawAabb.left.coerceIn(0, (origW - 2).coerceAtLeast(0)),
                rawAabb.top.coerceIn(0, (origH - 2).coerceAtLeast(0)),
                rawAabb.right.coerceIn(1, origW.coerceAtLeast(1)),
                rawAabb.bottom.coerceIn(1, origH.coerceAtLeast(1))
            )
            boxes.add(
                DetectedTextBox(
                    quad = expandedQuad,
                    aabb = clampedAabb,
                    angleDeg = angleDeg,
                    fromDbNet = true
                )
            )
        }
    }
    return sortDetectedBoxesReadingOrder(boxes, origW)
}

/**
 * Finds the dominant orientation angle (mod 180°, in `(-90°, 90°]`) if a clear majority
 * of weighted line segments cluster within ±8°. Returns `null` when angles are mixed/empty.
 */
internal fun estimateDominantClusterAngleDeg(
    anglesDeg: List<Float>,
    weights: List<Float>,
    minClusterShare: Float = 0.55f
): Float? {
    if (anglesDeg.isEmpty()) return null
    val totalWeight = weights.sum()
    if (totalWeight <= 1e-4f) return null

    var bestWeight = 0f
    var bestIdx = -1
    for (i in anglesDeg.indices) {
        val center = anglesDeg[i]
        var clusterW = 0f
        for (j in anglesDeg.indices) {
            if (angularDiffMod180Deg(center, anglesDeg[j]) <= 8f) {
                clusterW += weights[j]
            }
        }
        if (clusterW > bestWeight) {
            bestWeight = clusterW
            bestIdx = i
        }
    }
    if (bestIdx < 0 || bestWeight < totalWeight * minClusterShare) return null

    // Double-angle circular mean for angles mod 180° within the winning cluster
    val anchor = anglesDeg[bestIdx]
    var sin2Sum = 0.0
    var cos2Sum = 0.0
    for (j in anglesDeg.indices) {
        if (angularDiffMod180Deg(anchor, anglesDeg[j]) <= 8f) {
            val twoTheta = anglesDeg[j].toDouble() * (PI / 90.0)
            sin2Sum += sin(twoTheta) * weights[j]
            cos2Sum += cos(twoTheta) * weights[j]
        }
    }
    val meanRad = 0.5 * atan2(sin2Sum, cos2Sum)
    var deg = (meanRad * (180.0 / PI)).toFloat()
    if (deg <= -90f) deg += 180f
    if (deg > 90f) deg -= 180f
    return deg
}

/**
 * Splits a horizontal line band into separate column/phrase segments whenever there is a wide
 * vertical gap without ink edges (`gap >= maxOf(lineGridH * 1.55f, 9)`), preventing adjacent
 * table cells or multi-column text from merging into a single full-width selection bar.
 */
internal fun splitRowIntoHorizontalSegments(
    edgeMask: BooleanArray,
    gridW: Int,
    minX: Int,
    maxX: Int,
    subMinY: Int,
    subMaxY: Int,
    step: Int,
    origW: Int,
    origH: Int,
    outBoxes: MutableList<Rect>
) {
    val lineGridH = (subMaxY - subMinY + 1).coerceAtLeast(1)
    val maxIntraPhraseGap = maxOf((lineGridH * 1.55f).roundToInt(), 9)

    var segStartX = -1
    var lastInkX = -1
    var segEdgePixels = 0

    fun flushSegment(x0: Int, x1: Int, pixelsCount: Int) {
        if (x1 < x0 || pixelsCount < 3) return
        var tightMinY = subMaxY
        var tightMaxY = subMinY
        var tightMinX = x1
        var tightMaxX = x0
        for (gy in subMinY..subMaxY) {
            val rOff = gy * gridW
            for (gx in x0..x1) {
                if (edgeMask[rOff + gx]) {
                    if (gy < tightMinY) tightMinY = gy
                    if (gy > tightMaxY) tightMaxY = gy
                    if (gx < tightMinX) tightMinX = gx
                    if (gx > tightMaxX) tightMaxX = gx
                }
            }
        }
        if (tightMaxY < tightMinY || tightMaxX < tightMinX) return
        val bw = (tightMaxX - tightMinX + 1) * step
        val bh = (tightMaxY - tightMinY + 1) * step
        if (bw >= 3 && bh >= 5) {
            val padX = (bh * 0.10f).roundToInt().coerceIn(1, 6)
            val padY = (bh * 0.08f).roundToInt().coerceIn(1, 4)
            val left = (tightMinX * step - padX).coerceIn(0, origW - 2)
            val top = (tightMinY * step - padY).coerceIn(0, origH - 2)
            val right = ((tightMaxX + 1) * step + padX).coerceIn(left + 1, origW)
            val bottom = ((tightMaxY + 1) * step + padY).coerceIn(top + 1, origH)
            outBoxes.add(Rect(left, top, right, bottom))
        }
    }

    for (gx in minX..maxX) {
        var colInk = 0
        for (gy in subMinY..subMaxY) {
            if (edgeMask[gy * gridW + gx]) colInk++
        }
        if (colInk > 0) {
            if (segStartX < 0) {
                segStartX = gx
                segEdgePixels = colInk
            } else if (gx - lastInkX > maxIntraPhraseGap) {
                flushSegment(segStartX, lastInkX, segEdgePixels)
                segStartX = gx
                segEdgePixels = colInk
            } else {
                segEdgePixels += colInk
            }
            lastInkX = gx
        }
    }
    if (segStartX >= 0 && lastInkX >= segStartX) {
        flushSegment(segStartX, lastInkX, segEdgePixels)
    }
}

/**
 * Splits any multi-line bounding box into individual horizontal text line boxes using
 * horizontal edge projection valleys, and then splits each line horizontally across wide
 * column gaps.
 */
internal fun splitTallBoxIntoHorizontalLines(
    edgeMask: BooleanArray,
    gridW: Int,
    gridH: Int,
    minX: Int,
    maxX: Int,
    minY: Int,
    maxY: Int,
    step: Int,
    origW: Int,
    origH: Int,
    outBoxes: MutableList<Rect>
) {
    val boxGridH = maxY - minY + 1
    val boxGridW = maxX - minX + 1
    if (boxGridH <= 0 || boxGridW <= 0) return

    val rowCounts = IntArray(boxGridH)
    var maxRowCount = 0
    for (ry in 0 until boxGridH) {
        val gy = minY + ry
        val rowOff = gy * gridW
        var c = 0
        for (gx in minX..maxX) {
            if (edgeMask[rowOff + gx]) c++
        }
        rowCounts[ry] = c
        if (c > maxRowCount) maxRowCount = c
    }

    if (maxRowCount == 0) return
    val isNarrowOrSquare = boxGridW * 100 <= boxGridH * 135
    // Narrow/square boxes (e.g. a single glyph like "E", "4", "Δ", "電") must never be sliced
    // through non-zero vertical/diagonal strokes or tiny intra-character radical gaps.
    val valleyThreshold = if (isNarrowOrSquare) 0 else maxOf(1, (maxRowCount * 0.14f).roundToInt())

    val lineRanges = ArrayList<IntRange>()
    var inLine = false
    var lineStart = 0
    for (ry in 0 until boxGridH) {
        if (rowCounts[ry] > valleyThreshold) {
            if (!inLine) {
                inLine = true
                lineStart = ry
            }
        } else if (inLine) {
            if (ry - lineStart >= 3) {
                lineRanges.add(lineStart until ry)
            }
            inLine = false
        }
    }
    if (inLine && boxGridH - lineStart >= 3) {
        lineRanges.add(lineStart until boxGridH)
    }

    if (isNarrowOrSquare && lineRanges.size >= 2) {
        // Merge bands separated by tiny internal radical gaps (e.g. "電" 雨/田, "i", "=")
        val minInterLineGap = maxOf(4, (boxGridH * 0.15f).roundToInt())
        val minBandHeight = maxOf(8, (boxGridW * 0.55f).roundToInt())
        val hasGenuineStackedLines = (0 until lineRanges.size - 1).any { idx ->
            val gap = lineRanges[idx + 1].first - lineRanges[idx].last - 1
            val h1 = lineRanges[idx].last - lineRanges[idx].first + 1
            val h2 = lineRanges[idx + 1].last - lineRanges[idx + 1].first + 1
            gap >= minInterLineGap && h1 >= minBandHeight && h2 >= minBandHeight
        }
        if (!hasGenuineStackedLines) {
            lineRanges.clear()
            lineRanges.add(0 until boxGridH)
        }
    }

    if (lineRanges.isEmpty()) {
        lineRanges.add(0 until boxGridH)
    }

    val tallestRange = lineRanges.maxOf { it.last - it.first + 1 }
    val mergedRanges = ArrayList<IntRange>(lineRanges.size)
    var rangeIdx = 0
    while (rangeIdx < lineRanges.size) {
        val range = lineRanges[rangeIdx]
        val isShortBand = (range.last - range.first + 1) * 100 < tallestRange * 45
        if (isShortBand) {
            val prev = mergedRanges.lastOrNull()
            val next = lineRanges.getOrNull(rangeIdx + 1)
            val gapToPrev = if (prev != null) range.first - prev.last else Int.MAX_VALUE
            val gapToNext = if (next != null) next.first - range.last else Int.MAX_VALUE
            if (next != null && gapToNext < gapToPrev) {
                lineRanges[rangeIdx + 1] = range.first..next.last
                rangeIdx++
                continue
            }
            if (prev != null) {
                mergedRanges[mergedRanges.lastIndex] = prev.first..range.last
                rangeIdx++
                continue
            }
        }
        mergedRanges.add(range)
        rangeIdx++
    }

    for (range in mergedRanges) {
        val subMinY = minY + range.first
        val subMaxY = minY + range.last
        splitRowIntoHorizontalSegments(
            edgeMask = edgeMask,
            gridW = gridW,
            minX = minX,
            maxX = maxX,
            subMinY = subMinY,
            subMaxY = subMaxY,
            step = step,
            origW = origW,
            origH = origH,
            outBoxes = outBoxes
        )
    }
}

internal fun detectBipolarHighContrastLineBoxes(bitmap: Bitmap): List<Rect> {
    val origW = bitmap.width
    val origH = bitmap.height
    val step = ((maxOf(origW, origH) + 1199) / 1200).coerceAtLeast(1)
    val gridW = origW / step
    val gridH = origH / step
    if (gridW < 16 || gridH < 16) return emptyList()

    /* Stream sampled rows one scanline at a time so 4K/12MP images never allocate a full-frame IntArray */
    val rowPixels = IntArray(origW)
    val luma = ByteArray(gridW * gridH)
    for (gy in 0 until gridH) {
        bitmap.getPixels(rowPixels, 0, origW, 0, gy * step, origW, 1)
        val dstRow = gy * gridW
        for (gx in 0 until gridW) {
            val c = rowPixels[gx * step]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            luma[dstRow + gx] = ((r * 77 + g * 150 + b * 29) shr 8).toByte()
        }
    }

    val edgeMask = BooleanArray(gridW * gridH)
    val contrastThreshold = 32
    for (gy in 2 until gridH - 2) {
        val row = gy * gridW
        for (gx in 2 until gridW - 2) {
            val idx = row + gx
            val center = luma[idx].toInt() and 0xFF
            val diffH = maxOf(
                abs(center - (luma[idx - 1].toInt() and 0xFF)),
                abs(center - (luma[idx + 1].toInt() and 0xFF))
            )
            val diffH2 = maxOf(
                abs(center - (luma[idx - 2].toInt() and 0xFF)),
                abs(center - (luma[idx + 2].toInt() and 0xFF))
            )
            val diffV = maxOf(
                abs(center - (luma[idx - gridW].toInt() and 0xFF)),
                abs(center - (luma[idx + gridW].toInt() and 0xFF))
            )
            if (maxOf(diffH, diffH2) >= contrastThreshold || diffV >= contrastThreshold + 6) {
                edgeMask[idx] = true
            }
        }
    }

    /* Suppress long vertical and horizontal border lines (table frames, page card borders) */
    val minVertLineRun = (gridH * 30) / 100
    for (gx in 1 until gridW - 1) {
        var runStart = -1
        for (gy in 0 until gridH) {
            if (edgeMask[gy * gridW + gx]) {
                if (runStart < 0) runStart = gy
            } else if (runStart >= 0) {
                if (gy - runStart >= minVertLineRun) {
                    for (clearY in runStart until gy) edgeMask[clearY * gridW + gx] = false
                }
                runStart = -1
            }
        }
        if (runStart >= 0 && gridH - runStart >= minVertLineRun) {
            for (clearY in runStart until gridH) edgeMask[clearY * gridW + gx] = false
        }
    }

    val minHorizLineRun = (gridW * 32) / 100
    for (gy in 1 until gridH - 1) {
        val rowOff = gy * gridW
        var runStart = -1
        for (gx in 0 until gridW) {
            if (edgeMask[rowOff + gx]) {
                if (runStart < 0) runStart = gx
            } else if (runStart >= 0) {
                if (gx - runStart >= minHorizLineRun) {
                    for (clearX in runStart until gx) edgeMask[rowOff + clearX] = false
                }
                runStart = -1
            }
        }
        if (runStart >= 0 && gridW - runStart >= minHorizLineRun) {
            for (clearX in runStart until gridW) edgeMask[rowOff + clearX] = false
        }
    }

    /* Horizontal-only morphological dilation: merges intra-word characters without bridging adjacent lines vertically */
    val dilated = BooleanArray(gridW * gridH)
    val radiusX = (gridW / 120).coerceIn(2, 6)
    for (gy in 1 until gridH - 1) {
        val row = gy * gridW
        var lastEdgeX = -1000
        for (gx in 0 until gridW) {
            if (edgeMask[row + gx]) lastEdgeX = gx
            if (gx - lastEdgeX <= radiusX) dilated[row + gx] = true
        }
        var nextEdgeX = 100000
        for (gx in gridW - 1 downTo 0) {
            if (edgeMask[row + gx]) nextEdgeX = gx
            if (nextEdgeX - gx <= radiusX) dilated[row + gx] = true
        }
    }

    val queue = IntArray(gridW * gridH)
    val rawBoxes = ArrayList<Rect>()

    /* Consume dilated[] in-place during BFS to avoid allocating a separate visited[] mask */
    for (gy in 1 until gridH - 1) {
        val row = gy * gridW
        for (gx in 1 until gridW - 1) {
            val startIdx = row + gx
            if (dilated[startIdx]) {
                var minX = gx
                var maxX = gx
                var minY = gy
                var maxY = gy
                var count = 0

                var qHead = 0
                var qTail = 0
                queue[qTail++] = (gy shl 16) or gx
                dilated[startIdx] = false

                while (qHead < qTail) {
                    val curr = queue[qHead++]
                    val cy = curr ushr 16
                    val cx = curr and 0xFFFF
                    count++

                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    for (ny in maxOf(0, cy - 1)..minOf(gridH - 1, cy + 1)) {
                        val nRow = ny * gridW
                        for (nx in maxOf(0, cx - 1)..minOf(gridW - 1, cx + 1)) {
                            val nIdx = nRow + nx
                            if (dilated[nIdx]) {
                                dilated[nIdx] = false
                                queue[qTail++] = (ny shl 16) or nx
                            }
                        }
                    }
                }

                val bw = (maxX - minX + 1) * step
                val bh = (maxY - minY + 1) * step
                if (bw >= 3 && bh >= 5 && count >= 4) {
                    if (bh >= 20) {
                        splitTallBoxIntoHorizontalLines(
                            edgeMask = edgeMask,
                            gridW = gridW,
                            gridH = gridH,
                            minX = minX,
                            maxX = maxX,
                            minY = minY,
                            maxY = maxY,
                            step = step,
                            origW = origW,
                            origH = origH,
                            outBoxes = rawBoxes
                        )
                    } else {
                        splitRowIntoHorizontalSegments(
                            edgeMask = edgeMask,
                            gridW = gridW,
                            minX = minX,
                            maxX = maxX,
                            subMinY = minY,
                            subMaxY = maxY,
                            step = step,
                            origW = origW,
                            origH = origH,
                            outBoxes = rawBoxes
                        )
                    }
                }
            }
        }
    }

    return sortLineBoxesReadingOrder(rawBoxes, origW)
}

internal fun sortLineBoxesReadingOrder(boxes: List<Rect>, pageWidth: Int = 1920): List<Rect> {
    if (boxes.size <= 1) return boxes
    val heights = boxes.map { it.height() }.sorted()
    val medianH = heights[heights.size / 2].toFloat().coerceAtLeast(12f)
    val lineBin = (medianH * 0.58f).coerceAtLeast(8f)

    val ySorted = boxes.sortedWith(compareBy({ (it.centerY() / lineBin).toInt() }, { it.left }))
    val mergedLines = ArrayList<Rect>(ySorted.size)
    for (b in ySorted) {
        val prev = mergedLines.lastOrNull()
        if (prev != null) {
            val verticalOverlap = minOf(prev.bottom, b.bottom) - maxOf(prev.top, b.top)
            val minH = minOf(prev.height(), b.height()).coerceAtLeast(1)
            val horizGap = b.left - prev.right
            val maxMergeGap = (maxOf(prev.height(), b.height()) * 1.05f).roundToInt()
            if (verticalOverlap >= minH * 0.52f && horizGap in -10..maxMergeGap) {
                mergedLines[mergedLines.lastIndex] = Rect(
                    minOf(prev.left, b.left),
                    minOf(prev.top, b.top),
                    maxOf(prev.right, b.right),
                    maxOf(prev.bottom, b.bottom)
                )
                continue
            }
        }
        mergedLines.add(Rect(b))
    }

    if (mergedLines.size <= 2) return mergedLines

    class SpatialTextBlock(firstLine: Rect) {
        val bounds = Rect(firstLine)
        val lines = ArrayList<Rect>().apply { add(firstLine) }
    }

    val blocks = ArrayList<SpatialTextBlock>()
    val fullWidthThreshold = (pageWidth * 0.52f).roundToInt()

    for (line in mergedLines) {
        val isFullWidthBanner = line.width() >= fullWidthThreshold
        var bestBlock: SpatialTextBlock? = null
        var bestVertGap = Int.MAX_VALUE

        if (!isFullWidthBanner) {
            for (blk in blocks) {
                if (blk.bounds.width() >= fullWidthThreshold) continue
                val vGap = line.top - blk.bounds.bottom
                val maxAllowedVGap = (maxOf(line.height(), blk.lines.last().height()) * 2.2f).roundToInt().coerceAtLeast(18)
                if (vGap in -12..maxAllowedVGap) {
                    val overlapX = minOf(blk.bounds.right, line.right) - maxOf(blk.bounds.left, line.left)
                    val minW = minOf(blk.bounds.width(), line.width()).coerceAtLeast(1)
                    val centerAligned = abs(blk.bounds.centerX() - line.centerX()) <= maxOf(blk.bounds.width(), line.width()) * 0.35f
                    val leftAligned = abs(blk.bounds.left - line.left) <= medianH * 2.0f
                    if ((overlapX >= minW * 0.30f || centerAligned || leftAligned) && vGap < bestVertGap) {
                        bestVertGap = vGap
                        bestBlock = blk
                    }
                }
            }
        }

        if (bestBlock != null) {
            bestBlock.lines.add(line)
            bestBlock.bounds.union(line)
        } else {
            blocks.add(SpatialTextBlock(line))
        }
    }

    val blockRowBin = (medianH * 2.4f).coerceAtLeast(24f)
    val orderedBlocks = sortIntoVisualRows(blocks, { it.bounds }) { anchor, candidate ->
        val vOverlap = minOf(anchor.bottom, candidate.bottom) - maxOf(anchor.top, candidate.top)
        val minBlockH = minOf(anchor.height(), candidate.height()).coerceAtLeast(1)
        vOverlap >= minBlockH * 0.35f || abs(anchor.top - candidate.top) <= blockRowBin
    }

    val orderedOut = ArrayList<Rect>(mergedLines.size)
    for (blk in orderedBlocks) {
        blk.lines.sortWith(compareBy({ (it.centerY() / lineBin).toInt() }, { it.left }))
        orderedOut.addAll(blk.lines)
    }
    return orderedOut
}

/**
 * Orientation-aware colinear merging and 2D reading-order sorting for [DetectedTextBox].
 *
 * - Merges adjacent segments only when their angles agree (`<= 12°`) and they share the same
 *   local baseline axis with a small longitudinal gap.
 * - On pages photographed or scanned at a uniform tilt, projects boxes into the dominant page
 *   reading frame so multi-line paragraphs and multi-column tables still sort naturally.
 * - On upright 0° pages with only axis-aligned boxes, delegates directly to [sortLineBoxesReadingOrder].
 */
internal fun sortDetectedBoxesReadingOrder(
    boxes: List<DetectedTextBox>,
    pageWidth: Int = 1920
): List<DetectedTextBox> {
    if (boxes.size <= 1) return boxes
    if (boxes.all { it.quad.isAxisAligned() && abs(it.angleDeg) < 0.5f && it.curvedRibbon == null }) {
        val fromDbAny = boxes.any { it.fromDbNet }
        return sortLineBoxesReadingOrder(boxes.map { it.aabb }, pageWidth).map {
            DetectedTextBox.fromRect(it, fromDbNet = fromDbAny)
        }
    }

    val elongated = boxes.filter { it.quad.width() / it.quad.height().coerceAtLeast(1f) >= 1.8f }
    val dominantDeg = estimateDominantClusterAngleDeg(
        anglesDeg = elongated.map { it.angleDeg },
        weights = elongated.map { it.quad.width() },
        minClusterShare = 0.60f
    )
    val pageAngleDeg = if (dominantDeg != null && abs(dominantDeg) >= 4f) dominantDeg else 0f
    val pageAngleRad = (pageAngleDeg * (PI / 180.0)).toFloat()
    val pUx = cos(pageAngleRad)
    val pUy = sin(pageAngleRad)
    val pVx = -pUy
    val pVy = pUx

    fun projectToPageFrame(q: OcrQuad): RectF {
        var minU = Float.MAX_VALUE
        var maxU = -Float.MAX_VALUE
        var minV = Float.MAX_VALUE
        var maxV = -Float.MAX_VALUE
        fun add(x: Float, y: Float) {
            val u = x * pUx + y * pUy
            val v = x * pVx + y * pVy
            if (u < minU) minU = u
            if (u > maxU) maxU = u
            if (v < minV) minV = v
            if (v > maxV) maxV = v
        }
        add(q.tlX, q.tlY)
        add(q.trX, q.trY)
        add(q.brX, q.brY)
        add(q.blX, q.blY)
        return RectF(minU, minV, maxU, maxV)
    }

    val heights = boxes.map { it.quad.height() }.sorted()
    val medianH = heights[heights.size / 2].coerceAtLeast(12f)
    val lineBin = (medianH * 0.58f).coerceAtLeast(8f)

    data class ProjectedBox(val box: DetectedTextBox, val proj: RectF)

    val sorted = boxes
        .map { ProjectedBox(it, projectToPageFrame(it.quad)) }
        .sortedWith(compareBy({ (it.proj.centerY() / lineBin).toInt() }, { it.proj.left }))

    // Colinear merge in each box's own local (u, v) frame
    val merged = ArrayList<DetectedTextBox>(sorted.size)
    val localBuf = FloatArray(4)
    for (entry in sorted) {
        val cur = entry.box
        val prev = merged.lastOrNull()
        if (prev != null &&
            prev.curvedRibbon == null &&
            cur.curvedRibbon == null &&
            angularDiffMod180Deg(prev.angleDeg, cur.angleDeg) <= 12f
        ) {
            val prevH = prev.quad.height().coerceAtLeast(1f)
            val curH = cur.quad.height().coerceAtLeast(1f)
            val minH = min(prevH, curH)
            val maxH = max(prevH, curH)
            if (minH / maxH >= 0.55f) {
                // Project all 4 vertices of cur into prev's local frame
                var curMinU = Float.MAX_VALUE
                var curMaxU = -Float.MAX_VALUE
                var curMinV = Float.MAX_VALUE
                var curMaxV = -Float.MAX_VALUE
                var prevLenU = 0f
                var prevLenV = 0f
                fun projCorner(x: Float, y: Float) {
                    prev.quad.projectPointLocal(x, y, localBuf)
                    prevLenU = localBuf[2]
                    prevLenV = localBuf[3]
                    if (localBuf[0] < curMinU) curMinU = localBuf[0]
                    if (localBuf[0] > curMaxU) curMaxU = localBuf[0]
                    if (localBuf[1] < curMinV) curMinV = localBuf[1]
                    if (localBuf[1] > curMaxV) curMaxV = localBuf[1]
                }
                projCorner(cur.quad.tlX, cur.quad.tlY)
                projCorner(cur.quad.trX, cur.quad.trY)
                projCorner(cur.quad.brX, cur.quad.brY)
                projCorner(cur.quad.blX, cur.quad.blY)

                val vOverlap = min(prevLenV, curMaxV) - max(0f, curMinV)
                val uGap = curMinU - prevLenU
                val maxMergeGap = maxH * 1.05f
                if (vOverlap >= minH * 0.52f && uGap in -10f..maxMergeGap) {
                    val combinedQuad = OcrQuad.enclosingSpan(listOf(prev.quad, cur.quad))
                    merged[merged.lastIndex] = DetectedTextBox(
                        quad = combinedQuad,
                        aabb = combinedQuad.boundingRect(),
                        angleDeg = combinedQuad.angleDeg(),
                        fromDbNet = prev.fromDbNet || cur.fromDbNet
                    )
                    continue
                }
            }
        }
        merged.add(cur)
    }

    if (merged.size <= 2) return merged

    class OrientedTextBlock(first: DetectedTextBox, firstProj: RectF) {
        val projBounds = RectF(firstProj)
        val items = ArrayList<ProjectedBox>().apply { add(ProjectedBox(first, firstProj)) }
    }

    val blocks = ArrayList<OrientedTextBlock>()
    val fullWidthThreshold = pageWidth * 0.52f

    for (line in merged) {
        val proj = projectToPageFrame(line.quad)
        val isFullWidthBanner = proj.width() >= fullWidthThreshold
        var bestBlock: OrientedTextBlock? = null
        var bestVertGap = Float.MAX_VALUE

        if (!isFullWidthBanner) {
            for (blk in blocks) {
                if (blk.projBounds.width() >= fullWidthThreshold) continue
                val vGap = proj.top - blk.projBounds.bottom
                val lastH = blk.items.last().proj.height()
                val maxAllowedVGap = (max(proj.height(), lastH) * 2.2f).coerceAtLeast(18f)
                if (vGap in -12f..maxAllowedVGap) {
                    val overlapX = min(blk.projBounds.right, proj.right) - max(blk.projBounds.left, proj.left)
                    val minW = min(blk.projBounds.width(), proj.width()).coerceAtLeast(1f)
                    val centerAligned = abs(blk.projBounds.centerX() - proj.centerX()) <=
                        max(blk.projBounds.width(), proj.width()) * 0.35f
                    val leftAligned = abs(blk.projBounds.left - proj.left) <= medianH * 2.0f
                    if ((overlapX >= minW * 0.30f || centerAligned || leftAligned) && vGap < bestVertGap) {
                        bestVertGap = vGap
                        bestBlock = blk
                    }
                }
            }
        }

        if (bestBlock != null) {
            bestBlock.items.add(ProjectedBox(line, proj))
            bestBlock.projBounds.union(proj)
        } else {
            blocks.add(OrientedTextBlock(line, proj))
        }
    }

    val blockRowBin = (medianH * 2.4f).coerceAtLeast(24f)
    val orderedBlocks = sortIntoVisualRows(blocks, {
        Rect(
            it.projBounds.left.roundToInt(),
            it.projBounds.top.roundToInt(),
            it.projBounds.right.roundToInt(),
            it.projBounds.bottom.roundToInt()
        )
    }) { anchor, candidate ->
        val vOverlap = minOf(anchor.bottom, candidate.bottom) - maxOf(anchor.top, candidate.top)
        val minBlockH = minOf(anchor.height(), candidate.height()).coerceAtLeast(1)
        vOverlap >= minBlockH * 0.35f || abs(anchor.top - candidate.top) <= blockRowBin
    }

    val orderedOut = ArrayList<DetectedTextBox>(merged.size)
    for (blk in orderedBlocks) {
        blk.items.sortWith(compareBy({ (it.proj.centerY() / lineBin).toInt() }, { it.proj.left }))
        for (item in blk.items) orderedOut.add(item.box)
    }
    return orderedOut
}

/**
 * Finds the dominant full-circle (`-180°..180°`) reading angle across recognized lines if at least
 * [minClusterShare] of weighted line length clusters within ±15°.
 */
internal fun estimateDominantFullCircleAngleDeg(
    anglesDeg: List<Float>,
    weights: List<Float>,
    minClusterShare: Float = 0.60f
): Float? {
    if (anglesDeg.isEmpty()) return null
    val totalWeight = weights.sum()
    if (totalWeight <= 1e-4f) return null

    fun diff360(a: Float, b: Float): Float {
        var d = abs((a - b) % 360f)
        if (d > 180f) d = 360f - d
        return d
    }

    var bestWeight = 0f
    var bestIdx = -1
    for (i in anglesDeg.indices) {
        val anchor = anglesDeg[i]
        var clusterW = 0f
        for (j in anglesDeg.indices) {
            if (diff360(anchor, anglesDeg[j]) <= 15f) clusterW += weights[j]
        }
        if (clusterW > bestWeight) {
            bestWeight = clusterW
            bestIdx = i
        }
    }
    if (bestIdx < 0 || bestWeight < totalWeight * minClusterShare) return null

    val anchor = anglesDeg[bestIdx]
    var sinSum = 0.0
    var cosSum = 0.0
    for (j in anglesDeg.indices) {
        if (diff360(anchor, anglesDeg[j]) <= 15f) {
            val rad = anglesDeg[j].toDouble() * (PI / 180.0)
            sinSum += sin(rad) * weights[j]
            cosSum += cos(rad) * weights[j]
        }
    }
    return (atan2(sinSum, cosSum) * (180.0 / PI)).toFloat()
}

/**
 * Re-orders recognized lines and re-indexes character `lineIndex` values once true 360° reading
 * directions are known (critical for upside-down `180°` and sideways `-90°` multi-line pages,
 * where pre-recognition `minAreaRect` only knows line orientation modulo `180°`).
 */
internal fun reorderRecognizedPayloadInTrueReadingFrame(
    lines: List<OcrRecognizedLine>,
    chars: List<OcrRecognizedChar>,
    pageWidth: Int,
    pageHeight: Int,
    startLineIndex: Int = 0
): OcrResultPayload {
    if (lines.size <= 1) return OcrResultPayload(lines, chars)

    // Remove tiny duplicate fragments (e.g. clipped neighbor-bleed glyphs) covered by a longer line
    val keptIndices = ArrayList<Int>(lines.size)
    for (i in lines.indices) {
        val li = lines[i]
        val isDuplicateFragment = li.text.trim().length <= 3 && lines.indices.any { j ->
            j != i && lines[j].text.trim().length > li.text.trim().length &&
                computeQuadCoverageRatio(li.quad, lines[j].quad) >= 0.55f
        }
        if (!isDuplicateFragment) keptIndices.add(i)
    }

    val dedupLines: List<OcrRecognizedLine>
    val dedupChars: List<OcrRecognizedChar>
    if (keptIndices.size < lines.size) {
        val charsByOld = chars.groupBy { it.lineIndex }
        val tmpLines = ArrayList<OcrRecognizedLine>(keptIndices.size)
        val tmpChars = ArrayList<OcrRecognizedChar>(chars.size)
        for ((newOffset, oldOffset) in keptIndices.withIndex()) {
            tmpLines.add(lines[oldOffset])
            val targetIdx = startLineIndex + newOffset
            for (ch in charsByOld[startLineIndex + oldOffset].orEmpty()) {
                tmpChars.add(ch.copy(lineIndex = targetIdx))
            }
        }
        dedupLines = tmpLines
        dedupChars = tmpChars
    } else {
        dedupLines = lines
        dedupChars = chars
    }
    if (dedupLines.size <= 1) return OcrResultPayload(dedupLines, dedupChars)

    val elongated = dedupLines.filter { it.quad.width() / it.quad.height().coerceAtLeast(1f) >= 1.6f }
        .ifEmpty { dedupLines }
    val truePageAngleDeg = estimateDominantFullCircleAngleDeg(
        anglesDeg = elongated.map { it.quad.angleDeg() },
        weights = elongated.map { it.quad.width() },
        minClusterShare = 0.60f
    ) ?: return OcrResultPayload(dedupLines, dedupChars)

    // Pre-recognition sorting already handles upright and moderately tilted pages (-45°..+45°)
    if (abs(truePageAngleDeg) <= 45f) {
        return OcrResultPayload(dedupLines, dedupChars)
    }

    val rad = (truePageAngleDeg * (PI / 180.0)).toFloat()
    val ux = cos(rad)
    val uy = sin(rad)
    val vx = -uy
    val vy = ux

    fun projectLine(q: OcrQuad): RectF {
        var minU = Float.MAX_VALUE
        var maxU = -Float.MAX_VALUE
        var minV = Float.MAX_VALUE
        var maxV = -Float.MAX_VALUE
        fun add(x: Float, y: Float) {
            val u = x * ux + y * uy
            val v = x * vx + y * vy
            if (u < minU) minU = u
            if (u > maxU) maxU = u
            if (v < minV) minV = v
            if (v > maxV) maxV = v
        }
        add(q.tlX, q.tlY)
        add(q.trX, q.trY)
        add(q.brX, q.brY)
        add(q.blX, q.blY)
        return RectF(minU, minV, maxU, maxV)
    }

    data class LineEntry(
        val oldLineIndex: Int,
        val line: OcrRecognizedLine,
        val proj: RectF
    )

    val heights = dedupLines.map { it.quad.height() }.sorted()
    val medianH = heights[heights.size / 2].coerceAtLeast(12f)
    val lineBin = (medianH * 0.58f).coerceAtLeast(8f)

    val entries = dedupLines.mapIndexed { idx, line ->
        LineEntry(startLineIndex + idx, line, projectLine(line.quad))
    }.sortedWith(compareBy({ (it.proj.centerY() / lineBin).toInt() }, { it.proj.left }))

    class FinalBlock(first: LineEntry) {
        val projBounds = RectF(first.proj)
        val items = ArrayList<LineEntry>().apply { add(first) }
    }

    val effectivePageSpanU = abs(pageWidth * ux) + abs(pageHeight * uy)
    val fullWidthThreshold = effectivePageSpanU * 0.52f
    val blocks = ArrayList<FinalBlock>()

    for (entry in entries) {
        val proj = entry.proj
        val isBanner = proj.width() >= fullWidthThreshold
        var bestBlock: FinalBlock? = null
        var bestVGap = Float.MAX_VALUE

        if (!isBanner) {
            for (blk in blocks) {
                if (blk.projBounds.width() >= fullWidthThreshold) continue
                val vGap = proj.top - blk.projBounds.bottom
                val lastH = blk.items.last().proj.height()
                val maxVGap = (max(proj.height(), lastH) * 2.2f).coerceAtLeast(18f)
                if (vGap in -12f..maxVGap) {
                    val overlapX = min(blk.projBounds.right, proj.right) - max(blk.projBounds.left, proj.left)
                    val minW = min(blk.projBounds.width(), proj.width()).coerceAtLeast(1f)
                    val centerAligned = abs(blk.projBounds.centerX() - proj.centerX()) <=
                        max(blk.projBounds.width(), proj.width()) * 0.35f
                    val leftAligned = abs(blk.projBounds.left - proj.left) <= medianH * 2.0f
                    if ((overlapX >= minW * 0.30f || centerAligned || leftAligned) && vGap < bestVGap) {
                        bestVGap = vGap
                        bestBlock = blk
                    }
                }
            }
        }
        if (bestBlock != null) {
            bestBlock.items.add(entry)
            bestBlock.projBounds.union(proj)
        } else {
            blocks.add(FinalBlock(entry))
        }
    }

    val blockRowBin = (medianH * 2.4f).coerceAtLeast(24f)
    val orderedBlocks = sortIntoVisualRows(blocks, {
        Rect(
            it.projBounds.left.roundToInt(),
            it.projBounds.top.roundToInt(),
            it.projBounds.right.roundToInt(),
            it.projBounds.bottom.roundToInt()
        )
    }) { anchor, candidate ->
        val vOverlap = minOf(anchor.bottom, candidate.bottom) - maxOf(anchor.top, candidate.top)
        val minBlockH = minOf(anchor.height(), candidate.height()).coerceAtLeast(1)
        vOverlap >= minBlockH * 0.35f || abs(anchor.top - candidate.top) <= blockRowBin
    }

    val charsByOldLine = dedupChars.groupBy { it.lineIndex }
    val outLines = ArrayList<OcrRecognizedLine>(dedupLines.size)
    val outChars = ArrayList<OcrRecognizedChar>(dedupChars.size)
    var nextLineIdx = startLineIndex
    for (blk in orderedBlocks) {
        blk.items.sortWith(compareBy({ (it.proj.centerY() / lineBin).toInt() }, { it.proj.left }))
        for (item in blk.items) {
            outLines.add(item.line)
            val lineChars = charsByOldLine[item.oldLineIndex].orEmpty()
            for (ch in lineChars) {
                outChars.add(ch.copy(lineIndex = nextLineIdx))
            }
            nextLineIdx++
        }
    }
    return OcrResultPayload(outLines, outChars)
}

/**
 * Aligns detected visual text line boxes with [pageTextHint] across all zoom levels (`zoom >= 0.5f`).
 * Groups horizontally adjacent boxes on the same visual line into `VisualRowGroup`s, filters out
 * tiny noise boxes, and distributes words proportionally across same-row column boxes so selection
 * zones never drift onto the wrong line or empty whitespace.
 */
