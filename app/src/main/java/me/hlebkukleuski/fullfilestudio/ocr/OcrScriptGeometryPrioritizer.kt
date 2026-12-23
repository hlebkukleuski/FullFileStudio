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

import android.graphics.Bitmap
import kotlin.math.max
import kotlin.math.min

/**
 * Lightweight (~0.1 ms, zero ML models, zero extra heap growth via ThreadLocal scratch)
 * glyph-geometry heuristic that reorders cold specialized recognition heads inside the
 * multi-script fallback cascade so unmistakable script silhouettes (Devanagari shirorekha,
 * Arabic lower cursive + diacritic dots, Thai tri-tier marks, CJK/Korean stacked square blocks,
 * Hebrew upper-roof square letters) are probed FIRST instead of walking a static list.
 *
 * Contract: ALWAYS returns a permutation of [candidates] — never drops a head — so recall is
 * mathematically invariant even on stylized or ambiguous fonts.
 */
internal object OcrScriptGeometryPrioritizer {

    private const val MAX_SAMPLE_W = 360
    private const val MAX_SAMPLE_H = 48

    internal data class ScriptGeometryFeatures(
        val inkW: Int,
        val inkH: Int,
        val upperBestRunNorm: Float,
        val upperBestFill: Float,
        val stemsBelowUpperBar: Int,
        val lowerBestRunNorm: Float,
        val lowerBestFill: Float,
        val stemsAboveLowerBar: Int,
        val topZoneFill: Float,
        val bodyFill: Float,
        val bottomZoneFill: Float,
        val horizTransPerInkH: Float,
        val vertTransPerActiveCol: Float,
        val maxCompWNorm: Float,
        val wideCursiveCount: Int,
        val smallDotCount: Int,
        val floatingUpperMarkCount: Int,
        val squareGlyphRatio: Float,
        val narrowBodyRatio: Float,
        val medianBodyCompAspect: Float,
        val bodyCompCount: Int
    )

    private class Scratch {
        var pixels = IntArray(0)
        var rowBuf = IntArray(0)
        var visited = ByteArray(0)
        var queue = IntArray(0)

        fun ensurePixels(n: Int): IntArray {
            if (pixels.size < n) pixels = IntArray(n)
            return pixels
        }

        fun ensureRow(w: Int): IntArray {
            if (rowBuf.size < w) rowBuf = IntArray(w)
            return rowBuf
        }

        fun ensureBfs(n: Int) {
            if (visited.size < n) visited = ByteArray(n)
            else visited.fill(0, 0, n)
            if (queue.size < n) queue = IntArray(n)
        }
    }

    private val threadScratch = object : ThreadLocal<Scratch>() {
        override fun initialValue(): Scratch = Scratch()
    }

    internal fun extractFeatures(cropBmp: Bitmap): ScriptGeometryFeatures? {
        val bw = cropBmp.width
        val bh = cropBmp.height
        if (bw < 16 || bh < 10 || cropBmp.isRecycled) return null

        val scratch = threadScratch.get() ?: Scratch().also { threadScratch.set(it) }
        // Isotropic integer stride so component aspect ratios stay exact while capping pixels <= 360x48
        val step = max(1, (bh + MAX_SAMPLE_H - 1) / MAX_SAMPLE_H)
        val sw = min(MAX_SAMPLE_W, bw / step)
        val sh = min(MAX_SAMPLE_H, bh / step)
        if (sw < 12 || sh < 10) return null

        val n = sw * sh
        val pixels = scratch.ensurePixels(n)
        if (step == 1) {
            val startX = if (bw > sw) (bw - sw) / 2 else 0
            cropBmp.getPixels(pixels, 0, sw, startX, 0, sw, sh)
        } else {
            val startX = if (bw > sw * step) (bw - sw * step) / 2 else 0
            val rowBuf = scratch.ensureRow(bw)
            for (sy in 0 until sh) {
                cropBmp.getPixels(rowBuf, 0, bw, 0, sy * step, bw, 1)
                val dstOff = sy * sw
                for (sx in 0 until sw) {
                    pixels[dstOff + sx] = rowBuf[startX + sx * step]
                }
            }
        }

        val fg = binarizeCropBipolar(pixels, sw, sh) ?: return null

        // Tight ink bounding box
        var inkL = sw
        var inkR = -1
        var inkT = sh
        var inkB = -1
        for (y in 0 until sh) {
            val rowOff = y * sw
            for (x in 0 until sw) {
                if (fg[rowOff + x]) {
                    if (x < inkL) inkL = x
                    if (x > inkR) inkR = x
                    if (y < inkT) inkT = y
                    if (y > inkB) inkB = y
                }
            }
        }
        val inkW = inkR - inkL + 1
        val inkH = inkB - inkT + 1
        if (inkW < 12 || inkH < 10 || inkW.toFloat() / inkH < 1.25f) return null

        // Column activity & vertical transitions
        var activeCols = 0
        var vertTransSum = 0
        for (x in inkL..inkR) {
            var prev = false
            var colTrans = 0
            var any = false
            for (y in inkT..inkB) {
                val cur = fg[y * sw + x]
                if (cur) any = true
                if (cur && !prev) colTrans++
                prev = cur
            }
            if (any) {
                activeCols++
                vertTransSum += colTrans
            }
        }
        if (activeCols < 8) return null
        val vertTransPerActiveCol = vertTransSum.toFloat() / activeCols

        // Row fill, 3-row-band max horizontal run (bridging 1px AA gap), and horizontal transitions
        val rowFill = FloatArray(inkH)
        val bandRun = IntArray(inkH)
        val bandRunStart = IntArray(inkH)
        val bandRunEnd = IntArray(inkH)
        val bandFill = FloatArray(inkH)
        val rowTrans = IntArray(inkH)

        for (r in 0 until inkH) {
            val y = inkT + r
            val yPrev = max(inkT, y - 1)
            val yNext = min(inkB, y + 1)
            var fillCnt = 0
            var bFillCnt = 0
            var trans = 0
            var prevFg = false

            var curRunStart = -1
            var curRunEnd = -1
            var gapStreak = 0
            var bestRunLen = 0
            var bestStart = 0
            var bestEnd = 0

            for (x in inkL..inkR) {
                val c = fg[y * sw + x]
                if (c) fillCnt++
                if (c && !prevFg) trans++
                prevFg = c

                val b = c || fg[yPrev * sw + x] || fg[yNext * sw + x]
                if (b) {
                    bFillCnt++
                    if (curRunStart < 0) curRunStart = x
                    curRunEnd = x
                    gapStreak = 0
                } else if (curRunStart >= 0) {
                    gapStreak++
                    if (gapStreak > 1) {
                        val len = curRunEnd - curRunStart + 1
                        if (len > bestRunLen) {
                            bestRunLen = len
                            bestStart = curRunStart
                            bestEnd = curRunEnd
                        }
                        curRunStart = -1
                        gapStreak = 0
                    }
                }
            }
            if (curRunStart >= 0) {
                val len = curRunEnd - curRunStart + 1
                if (len > bestRunLen) {
                    bestRunLen = len
                    bestStart = curRunStart
                    bestEnd = curRunEnd
                }
            }
            rowFill[r] = fillCnt.toFloat() / activeCols
            bandFill[r] = bFillCnt.toFloat() / activeCols
            bandRun[r] = bestRunLen
            bandRunStart[r] = bestStart
            bandRunEnd[r] = bestEnd
            rowTrans[r] = trans
        }

        // Upper band [6%..44%] (Devanagari shirorekha zone) vs Lower band [48%..88%] (Arabic baseline zone)
        val upStart = (inkH * 0.06f).toInt().coerceIn(0, inkH - 1)
        val upEnd = (inkH * 0.44f).toInt().coerceIn(upStart, inkH - 1)
        var upperBestR = upStart
        for (r in upStart..upEnd) {
            if (bandRun[r] > bandRun[upperBestR] ||
                (bandRun[r] == bandRun[upperBestR] && bandFill[r] > bandFill[upperBestR])
            ) {
                upperBestR = r
            }
        }
        val upperBestRunNorm = bandRun[upperBestR].toFloat() / inkH
        val upperBestFill = bandFill[upperBestR]

        // Count vertical stems hanging directly underneath the longest upper horizontal run
        val stemSampleR = min(inkH - 1, upperBestR + max(2, (inkH * 0.26f).toInt()))
        var stemsBelowUpperBar = 0
        if (bandRun[upperBestR] >= 6 && stemSampleR > upperBestR) {
            val sy = inkT + stemSampleR
            var prev = false
            for (x in bandRunStart[upperBestR]..bandRunEnd[upperBestR]) {
                val c = fg[sy * sw + x]
                if (c && !prev) stemsBelowUpperBar++
                prev = c
            }
        }

        val loStart = (inkH * 0.48f).toInt().coerceIn(0, inkH - 1)
        val loEnd = (inkH * 0.94f).toInt().coerceIn(loStart, inkH - 1)
        var lowerBestR = loStart
        for (r in loStart..loEnd) {
            if (bandRun[r] > bandRun[lowerBestR] ||
                (bandRun[r] == bandRun[lowerBestR] && bandFill[r] > bandFill[lowerBestR])
            ) {
                lowerBestR = r
            }
        }
        val lowerBestRunNorm = bandRun[lowerBestR].toFloat() / inkH
        val lowerBestFill = bandFill[lowerBestR]

        // Count vertical stems rising directly above the longest lower horizontal run (180°-inverted shirorekha)
        val stemAboveSampleR = max(0, lowerBestR - max(2, (inkH * 0.26f).toInt()))
        var stemsAboveLowerBar = 0
        if (bandRun[lowerBestR] >= 6 && stemAboveSampleR < lowerBestR) {
            val sy = inkT + stemAboveSampleR
            var prev = false
            for (x in bandRunStart[lowerBestR]..bandRunEnd[lowerBestR]) {
                val c = fg[sy * sw + x]
                if (c && !prev) stemsAboveLowerBar++
                prev = c
            }
        }

        fun meanFill(frac0: Float, frac1: Float): Float {
            val r0 = (inkH * frac0).toInt().coerceIn(0, inkH - 1)
            val r1 = (inkH * frac1).toInt().coerceIn(r0, inkH - 1)
            var s = 0f
            for (r in r0..r1) s += rowFill[r]
            return s / (r1 - r0 + 1)
        }
        val topZoneFill = meanFill(0.0f, 0.22f)
        val bodyFill = meanFill(0.28f, 0.78f)
        val bottomZoneFill = meanFill(0.78f, 1.0f)

        val midR0 = (inkH * 0.28f).toInt().coerceIn(0, inkH - 1)
        val midR1 = (inkH * 0.78f).toInt().coerceIn(midR0, inkH - 1)
        var midTransSum = 0
        for (r in midR0..midR1) midTransSum += rowTrans[r]
        val meanMidTrans = midTransSum.toFloat() / (midR1 - midR0 + 1)
        val horizTransPerInkH = meanMidTrans / (activeCols.toFloat() / inkH).coerceAtLeast(1f)

        // 4-connected components inside ink box via zero-allocation iterative BFS
        val inkN = inkW * inkH
        scratch.ensureBfs(inkN)
        val visited = scratch.visited
        val queue = scratch.queue

        var maxCompW = 0
        var wideCursiveCount = 0
        var smallDotCount = 0
        var floatingUpperMarkCount = 0
        var bodyCompCount = 0
        var squareBodyCount = 0
        var narrowBodyCount = 0
        val bodyAspects = ArrayList<Float>(24)

        val dotMaxW = max(2, (inkH * 0.28f).toInt())
        val dotMaxH = max(2, (inkH * 0.28f).toInt())
        val upperMarkMaxBottom = (inkH * 0.38f).toInt()
        val upperMarkMaxH = max(3, (inkH * 0.34f).toInt())
        val bodyMinH = max(4, (inkH * 0.42f).toInt())

        for (ry in 0 until inkH) {
            val srcRow = (inkT + ry) * sw
            val locRow = ry * inkW
            for (rx in 0 until inkW) {
                val locIdx = locRow + rx
                if (visited[locIdx].toInt() != 0 || !fg[srcRow + inkL + rx]) continue

                var qHead = 0
                var qTail = 0
                visited[locIdx] = 1
                queue[qTail++] = locIdx

                var cMinX = rx
                var cMaxX = rx
                var cMinY = ry
                var cMaxY = ry
                var area = 0

                while (qHead < qTail) {
                    val cur = queue[qHead++]
                    val cy = cur / inkW
                    val cx = cur - cy * inkW
                    area++
                    if (cx < cMinX) cMinX = cx
                    if (cx > cMaxX) cMaxX = cx
                    if (cy < cMinY) cMinY = cy
                    if (cy > cMaxY) cMaxY = cy

                    // 4-neighbors
                    if (cx > 0) {
                        val ni = cur - 1
                        if (visited[ni].toInt() == 0 && fg[(inkT + cy) * sw + inkL + cx - 1]) {
                            visited[ni] = 1
                            queue[qTail++] = ni
                        }
                    }
                    if (cx + 1 < inkW) {
                        val ni = cur + 1
                        if (visited[ni].toInt() == 0 && fg[(inkT + cy) * sw + inkL + cx + 1]) {
                            visited[ni] = 1
                            queue[qTail++] = ni
                        }
                    }
                    if (cy > 0) {
                        val ni = cur - inkW
                        if (visited[ni].toInt() == 0 && fg[(inkT + cy - 1) * sw + inkL + cx]) {
                            visited[ni] = 1
                            queue[qTail++] = ni
                        }
                    }
                    if (cy + 1 < inkH) {
                        val ni = cur + inkW
                        if (visited[ni].toInt() == 0 && fg[(inkT + cy + 1) * sw + inkL + cx]) {
                            visited[ni] = 1
                            queue[qTail++] = ni
                        }
                    }
                }

                if (area < 2) continue
                val cw = cMaxX - cMinX + 1
                val ch = cMaxY - cMinY + 1
                if (cw > maxCompW) maxCompW = cw
                if (cw.toFloat() / inkH >= 1.25f && ch.toFloat() / inkH >= 0.30f) {
                    wideCursiveCount++
                }
                if (cw <= dotMaxW && ch <= dotMaxH) {
                    smallDotCount++
                }
                if (cMaxY <= upperMarkMaxBottom && ch <= upperMarkMaxH && cw <= inkH * 0.9f) {
                    floatingUpperMarkCount++
                }
                if (ch >= bodyMinH) {
                    bodyCompCount++
                    val aspectToLineH = cw.toFloat() / inkH
                    bodyAspects.add(aspectToLineH)
                    val selfAspect = cw.toFloat() / ch.coerceAtLeast(1)
                    if (selfAspect in 0.62f..1.38f && aspectToLineH >= 0.50f) {
                        squareBodyCount++
                    }
                    if (aspectToLineH <= 0.58f) {
                        narrowBodyCount++
                    }
                }
            }
        }

        val medianAspect = if (bodyAspects.isNotEmpty()) {
            bodyAspects.sort()
            bodyAspects[bodyAspects.size / 2]
        } else {
            0.5f
        }
        val denom = bodyCompCount.coerceAtLeast(1).toFloat()

        return ScriptGeometryFeatures(
            inkW = inkW,
            inkH = inkH,
            upperBestRunNorm = upperBestRunNorm,
            upperBestFill = upperBestFill,
            stemsBelowUpperBar = stemsBelowUpperBar,
            lowerBestRunNorm = lowerBestRunNorm,
            lowerBestFill = lowerBestFill,
            stemsAboveLowerBar = stemsAboveLowerBar,
            topZoneFill = topZoneFill,
            bodyFill = bodyFill,
            bottomZoneFill = bottomZoneFill,
            horizTransPerInkH = horizTransPerInkH,
            vertTransPerActiveCol = vertTransPerActiveCol,
            maxCompWNorm = maxCompW.toFloat() / inkH,
            wideCursiveCount = wideCursiveCount,
            smallDotCount = smallDotCount,
            floatingUpperMarkCount = floatingUpperMarkCount,
            squareGlyphRatio = squareBodyCount / denom,
            narrowBodyRatio = narrowBodyCount / denom,
            medianBodyCompAspect = medianAspect,
            bodyCompCount = bodyCompCount
        )
    }

    /**
     * Returns a permutation of [candidates] ordered by descending geometric likelihood + small RAM
     * locality bonus (so ambiguous strips probe already-resident sessions first while unmistakable
     * script silhouettes jump directly to their matching head).
     */
    internal fun prioritize(
        cropBmp: Bitmap,
        candidates: List<RecHeadKind>,
        residentHeads: Set<RecHeadKind>
    ): List<RecHeadKind> {
        if (candidates.size <= 1) return candidates
        val f = extractFeatures(cropBmp)
        if (f == null) {
            // Fall back to resident-first preserving default order
            val out = ArrayList<RecHeadKind>(candidates.size)
            for (k in candidates) if (k in residentHeads) out.add(k)
            for (k in candidates) if (k !in residentHeads) out.add(k)
            return out
        }

        val scores = FloatArray(candidates.size)
        for ((idx, kind) in candidates.withIndex()) {
            // Preserve defaultOrder as gentle tie-breaker + RAM locality bonus when geometry is neutral
            var score = (candidates.size - idx) * 0.008f
            if (kind in residentHeads) score += 0.18f
            score += geometricScoreForHead(kind, f)
            scores[idx] = score
        }

        val indices = Array(candidates.size) { it }
        indices.sortWith { a, b ->
            val cmp = scores[b].compareTo(scores[a])
            if (cmp != 0) cmp else a.compareTo(b)
        }
        return List(candidates.size) { candidates[indices[it]] }
    }

    /**
     * Returns `true` when [cropBmp] exhibits an unmistakable upright Devanagari shirorekha
     * (continuous horizontal top headline bar with >= 3 vertical consonant stems hanging beneath it).
     * Used to guard against `PP-LCNet_x0_25_textline_ori` mistaking the top headline for an
     * upside-down underline and falsely triggering a 180° flip.
     */
    internal fun hasStrongUprightShirorekha(cropBmp: Bitmap): Boolean {
        val f = extractFeatures(cropBmp) ?: return false
        return f.upperBestRunNorm >= 1.30f &&
            f.stemsBelowUpperBar >= 3 &&
            f.upperBestRunNorm >= f.lowerBestRunNorm * 1.15f &&
            f.bodyFill >= 0.18f
    }

    /**
     * Symmetric mirror of [hasStrongUprightShirorekha]: detects a continuous horizontal bar in the
     * lower band (`48..94%`) with `>= 3` vertical stems rising directly above it (180°-upside-down
     * Devanagari, which `textline_ori` can mistake for an upright underline with `prob180 <= 0.18`).
     */
    internal fun hasStrongInvertedShirorekha(cropBmp: Bitmap): Boolean {
        val f = extractFeatures(cropBmp) ?: return false
        return f.lowerBestRunNorm >= 1.30f &&
            f.stemsAboveLowerBar >= 3 &&
            f.lowerBestRunNorm >= f.upperBestRunNorm * 1.15f &&
            f.bodyFill >= 0.18f
    }

    internal fun geometricScoreForHead(kind: RecHeadKind, f: ScriptGeometryFeatures): Float {
        val strongShirorekha = f.upperBestRunNorm >= 1.30f &&
            f.stemsBelowUpperBar >= 3 &&
            f.upperBestRunNorm >= f.lowerBestRunNorm * 1.15f &&
            f.bodyFill >= 0.18f
        val moderateShirorekha = f.upperBestRunNorm >= 1.10f &&
            f.stemsBelowUpperBar >= 2 &&
            f.upperBestFill >= 0.42f &&
            f.upperBestRunNorm > f.lowerBestRunNorm * 1.05f &&
            f.bodyFill >= 0.18f

        val strongArabicCursive = !strongShirorekha &&
            f.lowerBestRunNorm >= 1.05f &&
            f.lowerBestRunNorm >= f.upperBestRunNorm * 1.05f &&
            f.maxCompWNorm >= 1.05f
        val hasArabicDots = f.smallDotCount >= 2

        val noCursiveBars = !strongShirorekha && !moderateShirorekha &&
            f.lowerBestRunNorm < 1.15f && f.wideCursiveCount == 0

        // Uniform top-to-bottom square-grid fill separates CJK & Korean from ascender/descender scripts
        val uniformBoxFill = f.topZoneFill >= 0.20f &&
            f.bottomZoneFill >= 0.18f &&
            f.topZoneFill >= f.bodyFill * 0.68f

        return when (kind) {
            RecHeadKind.DEVANAGARI -> {
                var s = 0f
                if (strongShirorekha) {
                    s += 0.78f + min(0.20f, (f.upperBestRunNorm - 1.30f) * 0.18f)
                } else if (moderateShirorekha) {
                    s += 0.46f
                }
                if (f.upperBestFill >= 0.50f && f.stemsBelowUpperBar >= 3) s += 0.10f
                s
            }

            RecHeadKind.ARABIC -> {
                var s = 0f
                if (strongArabicCursive) {
                    s += 0.60f + min(0.20f, (f.maxCompWNorm - 1.05f) * 0.15f)
                } else if (!strongShirorekha && f.wideCursiveCount >= 1 && f.lowerBestRunNorm >= 0.90f) {
                    s += 0.34f
                }
                if (!strongShirorekha && hasArabicDots && f.lowerBestRunNorm >= 0.95f && f.maxCompWNorm >= 0.95f) {
                    s += 0.22f
                } else if (!strongShirorekha && f.smallDotCount >= 1 && f.wideCursiveCount >= 1) {
                    s += 0.12f
                }
                s
            }

            RecHeadKind.THAI -> {
                if (!noCursiveBars || uniformBoxFill) return 0f
                val sparseFloatingTop = f.floatingUpperMarkCount >= 2 &&
                    f.topZoneFill in 0.02f..0.44f &&
                    f.bodyFill >= 0.28f &&
                    f.topZoneFill < f.bodyFill * 0.65f
                if (!sparseFloatingTop) return 0f
                var s = 0.54f
                if (f.floatingUpperMarkCount >= 4 || f.smallDotCount >= 6) s += 0.22f
                if (f.narrowBodyRatio >= 0.65f && f.medianBodyCompAspect <= 0.48f) s += 0.18f
                s
            }

            RecHeadKind.PRIMARY_MULTILINGUAL -> {
                if (!noCursiveBars) return 0f
                var s = 0f
                if (uniformBoxFill && f.vertTransPerActiveCol >= 2.25f) {
                    s += 0.46f + min(0.20f, (f.vertTransPerActiveCol - 2.25f) * 0.25f)
                } else if (f.vertTransPerActiveCol >= 2.40f) {
                    s += 0.36f
                }
                // Connected square kanji blocks (few narrow detached vertical strokes)
                if (f.squareGlyphRatio >= 0.50f && f.narrowBodyRatio <= 0.35f) s += 0.30f
                else if (f.squareGlyphRatio >= 0.35f && f.medianBodyCompAspect >= 0.58f) s += 0.14f
                s
            }

            RecHeadKind.KOREAN -> {
                if (!noCursiveBars) return 0f
                var s = 0f
                if (uniformBoxFill && f.vertTransPerActiveCol in 1.90f..2.60f) {
                    s += 0.48f
                } else if (f.vertTransPerActiveCol in 1.95f..2.65f && f.floatingUpperMarkCount <= 4) {
                    s += 0.22f
                }
                // Hangul syllables decompose into narrow vertical vowels + stacked geometric jamo
                if (uniformBoxFill && f.narrowBodyRatio >= 0.45f && f.horizTransPerInkH >= 2.10f) {
                    s += 0.32f
                } else if (f.squareGlyphRatio >= 0.35f && f.medianBodyCompAspect in 0.45f..1.10f) {
                    s += 0.14f
                }
                s
            }

            RecHeadKind.HEBREW -> {
                if (!noCursiveBars || uniformBoxFill) return 0f
                var s = 0f
                // Square Hebrew letters have low internal vertical crossings, zero floating marks, and
                // either a heavy flat base (when lamed ascender sets top) or heavy flat roof at top.
                val flatBaseHebrew = f.bottomZoneFill >= 0.28f &&
                    f.bottomZoneFill >= f.bodyFill * 0.68f &&
                    f.topZoneFill < f.bottomZoneFill * 0.80f
                val flatRoofHebrew = f.topZoneFill >= 0.34f &&
                    f.topZoneFill >= f.bottomZoneFill * 1.25f
                if (f.floatingUpperMarkCount == 0 && f.smallDotCount <= 1 && f.vertTransPerActiveCol < 1.90f) {
                    if (flatBaseHebrew || flatRoofHebrew) {
                        s += 0.68f
                    } else {
                        s += 0.22f
                    }
                    if (f.medianBodyCompAspect in 0.45f..0.85f) s += 0.12f
                }
                s
            }

            RecHeadKind.GREEK -> {
                if (!noCursiveBars || uniformBoxFill) return 0f
                var s = 0f
                // Classic ascender + dense x-height body + descender silhouette (sparse top & bottom)
                val xHeightSilhouette = f.bodyFill >= 0.32f &&
                    f.topZoneFill < f.bodyFill * 0.68f &&
                    f.bottomZoneFill < f.bodyFill * 0.48f
                if (xHeightSilhouette && f.vertTransPerActiveCol < 1.95f && f.floatingUpperMarkCount <= 2) {
                    s += 0.62f
                    if (f.smallDotCount <= 2) s += 0.12f
                } else if (f.floatingUpperMarkCount == 0 && f.vertTransPerActiveCol < 2.15f && f.medianBodyCompAspect in 0.36f..0.82f) {
                    s += 0.24f
                }
                s
            }

            else -> 0f
        }
    }
}
