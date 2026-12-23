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

package me.hlebkukleuski.fullfilestudio.core.media

import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Decodes bitmap-based graphical subtitle tracks:
 * - Blu-ray PGS (`S_HDMV/PGS` / `application/pgs`)
 * - DVD VobSub (`S_VOBSUB` / `application/vobsub`)
 * - Broadcast DVB (`S_DVBSUB` / `application/dvbsubs`)
 *
 * Outputs compact PNG-encoded [SubtitleCue] payloads with normalized canvas coordinates
 * suitable for zero-leak transfer over sealed `SharedMemory` from `:render` to `:app`.
 */
object GraphicalSubtitleDecoder {
    private const val MAX_GRAPHICAL_CUES = 8_000
    private const val MAX_BITMAP_DIM = 4096
    private const val MAX_BITMAP_PIXELS = 4096 * 2160
    private const val MAX_TOTAL_PNG_BYTES = 32 * 1024 * 1024
    private const val MAX_PGS_OBJECTS = 64
    private const val MAX_PGS_OBJECT_BYTES = 2 * 1024 * 1024
    private const val MAX_PGS_TOTAL_OBJECT_BYTES = 16 * 1024 * 1024
    private const val MAX_DVB_REGIONS = 32
    private const val MAX_DVB_TOTAL_REGION_BYTES = 16 * 1024 * 1024

    fun decodeTrack(
        codecOrMime: String,
        samples: List<Triple<Long, Long, ByteArray>>,
        codecPrivate: ByteArray? = null
    ): SubtitleTrack? {
        val id = codecOrMime.uppercase(Locale.ROOT)
        return when {
            id.contains("PGS") -> decodePgs(samples)
            id.contains("VOBSUB") -> decodeVobSub(samples, codecPrivate)
            id.contains("DVBSUB") -> decodeDvbSub(samples)
            else -> null
        }
    }

    private fun encodeArgbToPng(pixels: IntArray, width: Int, height: Int): ByteArray? {
        if (width <= 0 || height <= 0 || width > MAX_BITMAP_DIM || height > MAX_BITMAP_DIM) return null
        if (pixels.size < width * height) return null
        var hasVisiblePixel = false
        for (i in 0 until width * height) {
            if ((pixels[i] ushr 24) > 0) {
                hasVisiblePixel = true
                break
            }
        }
        if (!hasVisiblePixel) return null
        return try {
            val bmp = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
            try {
                val bos = ByteArrayOutputStream(4096)
                if (bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)) bos.toByteArray() else null
            } finally {
                bmp.recycle()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun ycbcrToArgb(y: Int, cr: Int, cb: Int, a: Int): Int {
        val yf = y - 16
        val crf = cr - 128
        val cbf = cb - 128
        val r = ((298 * yf + 409 * crf + 128) shr 8).coerceIn(0, 255)
        val g = ((298 * yf - 100 * cbf - 208 * crf + 128) shr 8).coerceIn(0, 255)
        val b = ((298 * yf + 516 * cbf + 128) shr 8).coerceIn(0, 255)
        return Color.argb(a.coerceIn(0, 255), r, g, b)
    }

    private fun u16(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

    // =========================================================================
    // 1. Blu-ray PGS (Presentation Graphic Stream)
    // =========================================================================
    private data class PgsCompObj(val objectId: Int, val x: Int, val y: Int)
    private data class PgsObjBuffer(var width: Int, var height: Int, val data: ByteArrayOutputStream)

    private fun decodePgs(samples: List<Triple<Long, Long, ByteArray>>): SubtitleTrack? {
        val sorted = samples.sortedBy { it.first }
        val palettes = HashMap<Int, IntArray>()
        val objects = HashMap<Int, PgsObjBuffer>()
        var canvasW = 1920
        var canvasH = 1080
        var activePaletteId = 0
        val pendingCompObjs = ArrayList<PgsCompObj>()
        val rawCues = ArrayList<SubtitleCue>()
        var totalPngBytes = 0
        var totalPgsObjBytes = 0

        fun flushOpenCueEnd(endMs: Long) {
            if (rawCues.isNotEmpty()) {
                val last = rawCues.last()
                if (last.endMs == Long.MAX_VALUE) {
                    val safeEnd = if (endMs > last.startMs) endMs else (last.startMs + 4_000L)
                    rawCues[rawCues.lastIndex] = SubtitleCue(
                        startMs = last.startMs,
                        endMs = safeEnd,
                        text = last.text,
                        bitmapPng = last.bitmapPng,
                        canvasWidth = last.canvasWidth,
                        canvasHeight = last.canvasHeight,
                        rectX = last.rectX,
                        rectY = last.rectY,
                        rectW = last.rectW,
                        rectH = last.rectH
                    )
                }
            }
        }

        fun commitDisplaySet(ptsMs: Long, knownDurUs: Long) {
            if (pendingCompObjs.isEmpty()) {
                flushOpenCueEnd(ptsMs)
                return
            }
            val pal = palettes[activePaletteId] ?: IntArray(256)
            var minX = Int.MAX_VALUE
            var minY = Int.MAX_VALUE
            var maxX = Int.MIN_VALUE
            var maxY = Int.MIN_VALUE
            val decodedParts = ArrayList<Triple<PgsCompObj, Int, Pair<Int, IntArray>>>()

            for (co in pendingCompObjs) {
                val obj = objects[co.objectId] ?: continue
                if (obj.width <= 0 || obj.height <= 0 || obj.width.toLong() * obj.height.toLong() > MAX_BITMAP_PIXELS.toLong()) continue
                val pix = decodePgsRle(obj.data.toByteArray(), obj.width, obj.height, pal) ?: continue
                decodedParts.add(Triple(co, obj.width, obj.height to pix))
                minX = minOf(minX, co.x)
                minY = minOf(minY, co.y)
                maxX = maxOf(maxX, co.x + obj.width)
                maxY = maxOf(maxY, co.y + obj.height)
            }
            if (decodedParts.isEmpty() || maxX <= minX || maxY <= minY) {
                flushOpenCueEnd(ptsMs)
                return
            }
            val outW = (maxX - minX).coerceAtMost(MAX_BITMAP_DIM)
            val outH = (maxY - minY).coerceAtMost(MAX_BITMAP_DIM)
            flushOpenCueEnd(ptsMs)
            if (outW.toLong() * outH.toLong() > MAX_BITMAP_PIXELS.toLong()) return
            val merged = IntArray(outW * outH)
            for ((co, ow, hAndPix) in decodedParts) {
                val oh = hAndPix.first
                val pix = hAndPix.second
                val offX = co.x - minX
                val offY = co.y - minY
                for (yy in 0 until oh) {
                    val dy = offY + yy
                    if (dy !in 0 until outH) continue
                    val dstRow = dy * outW
                    val srcRow = yy * ow
                    for (xx in 0 until ow) {
                        val dx = offX + xx
                        if (dx !in 0 until outW) continue
                        val c = pix[srcRow + xx]
                        if ((c ushr 24) > 0) merged[dstRow + dx] = c
                    }
                }
            }
            val png = encodeArgbToPng(merged, outW, outH) ?: return
            if (totalPngBytes + png.size > MAX_TOTAL_PNG_BYTES || rawCues.size >= MAX_GRAPHICAL_CUES) return
            totalPngBytes += png.size
            val endMs = if (knownDurUs > 0L) ptsMs + knownDurUs / 1000L else Long.MAX_VALUE
            rawCues.add(
                SubtitleCue(
                    startMs = ptsMs,
                    endMs = endMs,
                    text = "",
                    bitmapPng = png,
                    canvasWidth = canvasW,
                    canvasHeight = canvasH,
                    rectX = minX.coerceAtLeast(0),
                    rectY = minY.coerceAtLeast(0),
                    rectW = outW,
                    rectH = outH
                )
            )
        }

        for ((ptsUs, durUs, block) in sorted) {
            val ptsMs = (ptsUs / 1000L).coerceAtLeast(0L)
            var p = 0
            while (p + 3 <= block.size) {
                val segType = block[p].toInt() and 0xFF
                val segLen = u16(block, p + 1)
                val dataStart = p + 3
                val dataEnd = dataStart + segLen
                if (dataEnd > block.size) break
                when (segType) {
                    0x14 -> { // PDS (Palette Definition Segment)
                        if (segLen >= 2) {
                            val palId = block[dataStart].toInt() and 0xFF
                            val pal = palettes.getOrPut(palId) { IntArray(256) }
                            var q = dataStart + 2
                            while (q + 5 <= dataEnd) {
                                val idx = block[q].toInt() and 0xFF
                                val y = block[q + 1].toInt() and 0xFF
                                val cr = block[q + 2].toInt() and 0xFF
                                val cb = block[q + 3].toInt() and 0xFF
                                val a = block[q + 4].toInt() and 0xFF
                                pal[idx] = ycbcrToArgb(y, cr, cb, a)
                                q += 5
                            }
                        }
                    }
                    0x15 -> { // ODS (Object Definition Segment)
                        if (segLen >= 4) {
                            val objId = u16(block, dataStart)
                            val seqFlag = block[dataStart + 3].toInt() and 0xFF
                            val isFirst = (seqFlag and 0x80) != 0
                            if (isFirst && segLen >= 11) {
                                val ow = u16(block, dataStart + 7)
                                val oh = u16(block, dataStart + 9)
                                val chunkLen = dataEnd - (dataStart + 11)
                                val prevBytes = objects[objId]?.data?.size() ?: 0
                                if ((objects.containsKey(objId) || objects.size < MAX_PGS_OBJECTS) &&
                                    chunkLen in 0..MAX_PGS_OBJECT_BYTES &&
                                    totalPgsObjBytes - prevBytes + chunkLen <= MAX_PGS_TOTAL_OBJECT_BYTES
                                ) {
                                    totalPgsObjBytes = (totalPgsObjBytes - prevBytes).coerceAtLeast(0) + chunkLen
                                    val bos = ByteArrayOutputStream(chunkLen.coerceAtLeast(64))
                                    bos.write(block, dataStart + 11, chunkLen)
                                    objects[objId] = PgsObjBuffer(ow, oh, bos)
                                }
                            } else if (!isFirst) {
                                val existingObj = objects[objId]
                                val chunkLen = dataEnd - (dataStart + 4)
                                if (existingObj != null &&
                                    chunkLen > 0 &&
                                    existingObj.data.size() + chunkLen <= MAX_PGS_OBJECT_BYTES &&
                                    totalPgsObjBytes + chunkLen <= MAX_PGS_TOTAL_OBJECT_BYTES
                                ) {
                                    existingObj.data.write(block, dataStart + 4, chunkLen)
                                    totalPgsObjBytes += chunkLen
                                }
                            }
                        }
                    }
                    0x16 -> { // PCS (Presentation Composition Segment)
                        if (segLen >= 11) {
                            canvasW = u16(block, dataStart).coerceIn(320, MAX_BITMAP_DIM)
                            canvasH = u16(block, dataStart + 2).coerceIn(200, MAX_BITMAP_DIM)
                            val compState = block[dataStart + 7].toInt() and 0xFF
                            if (compState == 0x80) {
                                objects.clear()
                                palettes.clear()
                                totalPgsObjBytes = 0
                            } else if (compState == 0x40) {
                                objects.clear()
                                totalPgsObjBytes = 0
                            }
                            activePaletteId = block[dataStart + 9].toInt() and 0xFF
                            val numCompObjs = block[dataStart + 10].toInt() and 0xFF
                            pendingCompObjs.clear()
                            var q = dataStart + 11
                            repeat(numCompObjs) {
                                if (q + 8 <= dataEnd) {
                                    val objId = u16(block, q)
                                    val croppedFlag = block[q + 3].toInt() and 0xFF
                                    val ox = u16(block, q + 4)
                                    val oy = u16(block, q + 6)
                                    pendingCompObjs.add(PgsCompObj(objId, ox, oy))
                                    q += if ((croppedFlag and 0x80) != 0) 16 else 8
                                }
                            }
                        }
                    }
                    0x80 -> { // END of Display Set
                        commitDisplaySet(ptsMs, durUs)
                    }
                }
                p = dataEnd
            }
        }
        if (rawCues.isNotEmpty() && rawCues.last().endMs == Long.MAX_VALUE) {
            val last = rawCues.last()
            rawCues[rawCues.lastIndex] = SubtitleCue(
                last.startMs, last.startMs + 4_000L, last.text, last.bitmapPng,
                last.canvasWidth, last.canvasHeight, last.rectX, last.rectY, last.rectW, last.rectH
            )
        }
        return if (rawCues.isEmpty()) null else SubtitleTrack(rawCues)
    }

    private fun decodePgsRle(rle: ByteArray, w: Int, h: Int, palette: IntArray): IntArray? {
        if (w <= 0 || h <= 0 || w.toLong() * h.toLong() > MAX_BITMAP_PIXELS.toLong()) return null
        val pixels = IntArray(w * h)
        var p = 0
        var x = 0
        var y = 0
        while (p < rle.size && y < h) {
            val b = rle[p++].toInt() and 0xFF
            if (b != 0) {
                if (x < w) pixels[y * w + x] = palette[b]
                x++
            } else {
                if (p >= rle.size) break
                val flag = rle[p++].toInt() and 0xFF
                if (flag == 0) {
                    x = 0
                    y++
                } else {
                    val isLong = (flag and 0x40) != 0
                    val hasColor = (flag and 0x80) != 0
                    val runLen = if (isLong) {
                        if (p >= rle.size) break
                        ((flag and 0x3F) shl 8) or (rle[p++].toInt() and 0xFF)
                    } else {
                        flag and 0x3F
                    }
                    val colorIdx = if (hasColor) {
                        if (p >= rle.size) break
                        rle[p++].toInt() and 0xFF
                    } else 0
                    val argb = palette[colorIdx]
                    val limit = minOf(w, x + runLen)
                    val row = y * w
                    for (xx in x until limit) pixels[row + xx] = argb
                    x += runLen
                }
            }
        }
        return pixels
    }

    // =========================================================================
    // 2. DVD VobSub (S_VOBSUB)
    // =========================================================================
    private fun decodeVobSub(
        samples: List<Triple<Long, Long, ByteArray>>,
        codecPrivate: ByteArray?
    ): SubtitleTrack? {
        val palette = IntArray(16) { idx ->
            val v = (idx * 17).coerceIn(0, 255)
            Color.rgb(v, v, v)
        }
        var canvasW = 720
        var canvasH = 480

        if (codecPrivate != null && codecPrivate.isNotEmpty()) {
            val text = String(codecPrivate, Charsets.UTF_8)
            for (line in text.lines()) {
                val trimmed = line.trim()
                if (trimmed.startsWith("size:", ignoreCase = true)) {
                    val parts = trimmed.substringAfter(':').trim().split('x', 'X')
                    if (parts.size == 2) {
                        canvasW = parts[0].trim().toIntOrNull()?.coerceIn(320, MAX_BITMAP_DIM) ?: canvasW
                        canvasH = parts[1].trim().toIntOrNull()?.coerceIn(200, MAX_BITMAP_DIM) ?: canvasH
                    }
                } else if (trimmed.startsWith("palette:", ignoreCase = true)) {
                    val hexes = trimmed.substringAfter(':').split(',')
                    for (i in 0 until minOf(16, hexes.size)) {
                        val rgb = hexes[i].trim().toIntOrNull(16) ?: continue
                        palette[i] = (0xFF shl 24) or (rgb and 0xFFFFFF)
                    }
                }
            }
        }

        val sorted = samples.sortedBy { it.first }
        val cues = ArrayList<SubtitleCue>()
        var totalPngBytes = 0

        for ((idx, triple) in sorted.withIndex()) {
            if (cues.size >= MAX_GRAPHICAL_CUES) break
            val (ptsUs, durUs, pkt) = triple
            if (pkt.size < 6) continue
            val spuSize = u16(pkt, 0).coerceAtMost(pkt.size)
            val ctrlOff = u16(pkt, 2)
            if (ctrlOff < 4 || ctrlOff + 4 > spuSize) continue

            val colorMap = intArrayOf(0, 1, 2, 3)
            val alphaMap = intArrayOf(0, 15, 15, 15)
            var x1 = 0
            var x2 = 0
            var y1 = 0
            var y2 = 0
            var field0Off = -1
            var field1Off = -1
            var startDelayMs = 0L
            var stopDelayMs = -1L

            var seqPos = ctrlOff
            var guard = 0
            while (seqPos + 4 <= spuSize && guard < 32) {
                guard++
                val dateTicks = u16(pkt, seqPos)
                val nextSeq = u16(pkt, seqPos + 2)
                val delayMs = dateTicks.toLong() * 1024L / 90L
                var p = seqPos + 4
                while (p < spuSize) {
                    val cmd = pkt[p++].toInt() and 0xFF
                    when (cmd) {
                        0x00, 0x01 -> startDelayMs = delayMs
                        0x02 -> stopDelayMs = delayMs
                        0x03 -> {
                            if (p + 2 > spuSize) break
                            colorMap[3] = (pkt[p].toInt() ushr 4) and 0x0F
                            colorMap[2] = pkt[p].toInt() and 0x0F
                            colorMap[1] = (pkt[p + 1].toInt() ushr 4) and 0x0F
                            colorMap[0] = pkt[p + 1].toInt() and 0x0F
                            p += 2
                        }
                        0x04 -> {
                            if (p + 2 > spuSize) break
                            alphaMap[3] = (pkt[p].toInt() ushr 4) and 0x0F
                            alphaMap[2] = pkt[p].toInt() and 0x0F
                            alphaMap[1] = (pkt[p + 1].toInt() ushr 4) and 0x0F
                            alphaMap[0] = pkt[p + 1].toInt() and 0x0F
                            p += 2
                        }
                        0x05 -> {
                            if (p + 6 > spuSize) break
                            x1 = ((pkt[p].toInt() and 0xFF) shl 4) or ((pkt[p + 1].toInt() ushr 4) and 0x0F)
                            x2 = ((pkt[p + 1].toInt() and 0x0F) shl 8) or (pkt[p + 2].toInt() and 0xFF)
                            y1 = ((pkt[p + 3].toInt() and 0xFF) shl 4) or ((pkt[p + 4].toInt() ushr 4) and 0x0F)
                            y2 = ((pkt[p + 4].toInt() and 0x0F) shl 8) or (pkt[p + 5].toInt() and 0xFF)
                            p += 6
                        }
                        0x06 -> {
                            if (p + 4 > spuSize) break
                            field0Off = u16(pkt, p)
                            field1Off = u16(pkt, p + 2)
                            p += 4
                        }
                        0xFF -> break
                        else -> break
                    }
                }
                if (nextSeq == seqPos || nextSeq < seqPos || nextSeq >= spuSize) break
                seqPos = nextSeq
            }

            val rw = x2 - x1 + 1
            val rh = y2 - y1 + 1
            if (rw !in 1..MAX_BITMAP_DIM || rh !in 1..MAX_BITMAP_DIM || rw * rh > MAX_BITMAP_PIXELS) continue
            if (field0Off < 4 || field0Off >= spuSize || field1Off < 4 || field1Off >= spuSize) continue

            val rgba4 = IntArray(4) { i ->
                val baseRgb = palette[colorMap[i].coerceIn(0, 15)] and 0xFFFFFF
                val a = (alphaMap[i].coerceIn(0, 15) * 17)
                (a shl 24) or baseRgb
            }
            val pixels = IntArray(rw * rh)
            decodeVobSubField(pkt, field0Off, spuSize, pixels, rw, rh, 0, rgba4)
            decodeVobSubField(pkt, field1Off, spuSize, pixels, rw, rh, 1, rgba4)

            val png = encodeArgbToPng(pixels, rw, rh) ?: continue
            if (totalPngBytes + png.size > MAX_TOTAL_PNG_BYTES) break
            totalPngBytes += png.size

            val startMs = (ptsUs / 1000L).coerceAtLeast(0L) + startDelayMs
            val nextStartMs = sorted.getOrNull(idx + 1)?.first?.div(1000L)
            val endMs = when {
                stopDelayMs > startDelayMs -> (ptsUs / 1000L).coerceAtLeast(0L) + stopDelayMs
                durUs > 0L -> startMs + durUs / 1000L
                nextStartMs != null && nextStartMs > startMs -> minOf(nextStartMs, startMs + 6_000L)
                else -> startMs + 4_000L
            }
            if (endMs > startMs) {
                cues.add(SubtitleCue(startMs, endMs, "", png, canvasW, canvasH, x1, y1, rw, rh))
            }
        }
        return if (cues.isEmpty()) null else SubtitleTrack(cues)
    }

    private fun decodeVobSubField(
        pkt: ByteArray,
        startOffset: Int,
        limit: Int,
        pixels: IntArray,
        w: Int,
        h: Int,
        startRow: Int,
        rgba4: IntArray
    ) {
        var nibblePos = startOffset * 2
        val maxNibbles = limit * 2
        fun nextNibble(): Int {
            if (nibblePos >= maxNibbles) return -1
            val b = pkt[nibblePos ushr 1].toInt() and 0xFF
            val v = if ((nibblePos and 1) == 0) (b ushr 4) else (b and 0x0F)
            nibblePos++
            return v
        }
        var y = startRow
        var x = 0
        while (y < h && nibblePos < maxNibbles) {
            val n0 = nextNibble()
            if (n0 < 0) break
            val code: Int
            if (n0 >= 4) {
                code = n0
            } else {
                val n1 = nextNibble()
                if (n1 < 0) break
                val v2 = (n0 shl 4) or n1
                if (v2 >= 16) {
                    code = v2
                } else {
                    val n2 = nextNibble()
                    if (n2 < 0) break
                    val v3 = (v2 shl 4) or n2
                    if (v3 >= 64) {
                        code = v3
                    } else {
                        val n3 = nextNibble()
                        if (n3 < 0) break
                        code = (v3 shl 4) or n3
                    }
                }
            }
            val color = code and 0x03
            var runLen = code ushr 2
            if (runLen == 0) runLen = w - x
            val argb = rgba4[color]
            val rowOff = y * w
            val endX = minOf(w, x + runLen)
            for (xx in x until endX) pixels[rowOff + xx] = argb
            x += runLen
            if (x >= w) {
                if ((nibblePos and 1) != 0) nibblePos++
                x = 0
                y += 2
            }
        }
    }

    // =========================================================================
    // 3. Broadcast DVB (S_DVBSUB)
    // =========================================================================
    private data class DvbRegion(
        val id: Int,
        val width: Int,
        val height: Int,
        val depthBits: Int,
        val clutId: Int,
        val pixels: ByteArray,
        val objectPositions: MutableMap<Int, MutableList<Pair<Int, Int>>> = HashMap()
    )

    private fun decodeDvbSub(samples: List<Triple<Long, Long, ByteArray>>): SubtitleTrack? {
        val sorted = samples.sortedBy { it.first }
        val cluts = HashMap<Int, IntArray>()
        val regions = HashMap<Int, DvbRegion>()
        val pageRegions = ArrayList<Triple<Int, Int, Int>>()
        var canvasW = 720
        var canvasH = 576
        val cues = ArrayList<SubtitleCue>()
        var totalPngBytes = 0
        var totalDvbRegionBytes = 0

        for ((idx, triple) in sorted.withIndex()) {
            if (cues.size >= MAX_GRAPHICAL_CUES) break
            val (ptsUs, durUs, pkt) = triple
            var p = 0
            if (pkt.size >= 2 && (pkt[0].toInt() and 0xFF) == 0x20 && (pkt[1].toInt() and 0xFF) == 0x00) {
                p = 2
            }
            var hadPageUpdate = false
            while (p + 6 <= pkt.size) {
                if ((pkt[p].toInt() and 0xFF) != 0x0F) break
                val segType = pkt[p + 1].toInt() and 0xFF
                val segLen = u16(pkt, p + 4)
                val d = p + 6
                val dEnd = d + segLen
                if (dEnd > pkt.size) break
                when (segType) {
                    0x14 -> {
                        if (segLen >= 5) {
                            canvasW = (u16(pkt, d + 1) + 1).coerceIn(320, MAX_BITMAP_DIM)
                            canvasH = (u16(pkt, d + 3) + 1).coerceIn(200, MAX_BITMAP_DIM)
                        }
                    }
                    0x10 -> {
                        if (segLen >= 2) {
                            pageRegions.clear()
                            var q = d + 2
                            while (q + 6 <= dEnd) {
                                val rId = pkt[q].toInt() and 0xFF
                                val rx = u16(pkt, q + 2)
                                val ry = u16(pkt, q + 4)
                                pageRegions.add(Triple(rId, rx, ry))
                                q += 6
                            }
                            hadPageUpdate = true
                        }
                    }
                    0x11 -> {
                        if (segLen >= 10) {
                            val rId = pkt[d].toInt() and 0xFF
                            val rw = u16(pkt, d + 2).coerceIn(1, MAX_BITMAP_DIM)
                            val rh = u16(pkt, d + 4).coerceIn(1, MAX_BITMAP_DIM)
                            val depthCode = (pkt[d + 6].toInt() ushr 2) and 0x07
                            val depthBits = when (depthCode) { 1 -> 2; 2 -> 4; else -> 8 }
                            val clutId = pkt[d + 7].toInt() and 0xFF
                            val fillIdx = when (depthBits) {
                                8 -> pkt[d + 8]
                                4 -> ((pkt[d + 9].toInt() ushr 4) and 0x0F).toByte()
                                else -> ((pkt[d + 9].toInt() ushr 2) and 0x03).toByte()
                            }
                            val existing = regions[rId]
                            val neededBytes = rw.toLong() * rh.toLong()
                            val prevBytes = existing?.pixels?.size ?: 0
                            val regionFillFlag = (pkt[d + 1].toInt() and 0x08) != 0
                            val buf = if (existing != null && existing.width == rw && existing.height == rh) {
                                if (regionFillFlag) existing.pixels.fill(fillIdx)
                                existing.pixels
                            } else if ((existing != null || regions.size < MAX_DVB_REGIONS) &&
                                neededBytes in 1L..MAX_BITMAP_PIXELS.toLong() &&
                                totalDvbRegionBytes.toLong() - prevBytes + neededBytes <= MAX_DVB_TOTAL_REGION_BYTES.toLong()
                            ) {
                                totalDvbRegionBytes = (totalDvbRegionBytes - prevBytes).coerceAtLeast(0) + neededBytes.toInt()
                                ByteArray(neededBytes.toInt()) { fillIdx }
                            } else {
                                ByteArray(0)
                            }
                            if (buf.isNotEmpty()) {
                                val objPosMap = HashMap<Int, MutableList<Pair<Int, Int>>>()
                                var q = d + 10
                                while (q + 6 <= dEnd) {
                                    val objId = u16(pkt, q)
                                    val objType = (pkt[q + 2].toInt() ushr 6) and 0x03
                                    val objX = u16(pkt, q + 2) and 0x0FFF
                                    val objY = u16(pkt, q + 4) and 0x0FFF
                                    objPosMap.getOrPut(objId) { ArrayList(1) }.add(objX to objY)
                                    q += if (objType == 1 || objType == 2) 8 else 6
                                }
                                regions[rId] = DvbRegion(rId, rw, rh, depthBits, clutId, buf, objPosMap)
                            }
                        }
                    }
                    0x12 -> {
                        if (segLen >= 2) {
                            val clutId = pkt[d].toInt() and 0xFF
                            val pal = cluts.getOrPut(clutId) { IntArray(256) }
                            var q = d + 2
                            while (q + 2 <= dEnd) {
                                val entryId = pkt[q].toInt() and 0xFF
                                val flags = pkt[q + 1].toInt() and 0xFF
                                q += 2
                                val fullRange = (flags and 0x01) != 0
                                if (fullRange && q + 4 <= dEnd) {
                                    val y = pkt[q].toInt() and 0xFF
                                    val cr = pkt[q + 1].toInt() and 0xFF
                                    val cb = pkt[q + 2].toInt() and 0xFF
                                    val t = pkt[q + 3].toInt() and 0xFF
                                    pal[entryId] = ycbcrToArgb(y, cr, cb, 255 - t)
                                    q += 4
                                } else if (!fullRange && q + 2 <= dEnd) {
                                    val v = u16(pkt, q)
                                    val y = ((v ushr 10) and 0x3F) shl 2
                                    val cr = ((v ushr 6) and 0x0F) shl 4
                                    val cb = ((v ushr 2) and 0x0F) shl 4
                                    val t = (v and 0x03) * 85
                                    pal[entryId] = ycbcrToArgb(y, cr, cb, 255 - t)
                                    q += 2
                                } else {
                                    break
                                }
                            }
                        }
                    }
                    0x13 -> {
                        if (segLen >= 7) {
                            val objId = u16(pkt, d)
                            val codingMethod = (pkt[d + 2].toInt() ushr 2) and 0x03
                            if (codingMethod == 0) {
                                val topLen = u16(pkt, d + 3)
                                val botLen = u16(pkt, d + 5)
                                val topStart = d + 7
                                val botStart = topStart + topLen
                                if (botStart + botLen <= dEnd) {
                                    var matchedAny = false
                                    for (reg in regions.values) {
                                        val coords = reg.objectPositions[objId] ?: continue
                                        matchedAny = true
                                        for ((ox, oy) in coords) {
                                            decodeDvbField(pkt, topStart, topStart + topLen, reg, 0, ox, oy)
                                            decodeDvbField(pkt, botStart, botStart + botLen, reg, 1, ox, oy)
                                        }
                                    }
                                    if (!matchedAny) {
                                        regions.values.lastOrNull()?.let { fallbackRegion ->
                                            decodeDvbField(pkt, topStart, topStart + topLen, fallbackRegion, 0, 0, 0)
                                            decodeDvbField(pkt, botStart, botStart + botLen, fallbackRegion, 1, 0, 0)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                p = dEnd
            }

            if (hadPageUpdate && pageRegions.isNotEmpty()) {
                var minX = Int.MAX_VALUE
                var minY = Int.MAX_VALUE
                var maxX = Int.MIN_VALUE
                var maxY = Int.MIN_VALUE
                for ((rId, rx, ry) in pageRegions) {
                    val reg = regions[rId] ?: continue
                    minX = minOf(minX, rx)
                    minY = minOf(minY, ry)
                    maxX = maxOf(maxX, rx + reg.width)
                    maxY = maxOf(maxY, ry + reg.height)
                }
                if (maxX > minX && maxY > minY) {
                    val ow = (maxX - minX).coerceAtMost(MAX_BITMAP_DIM)
                    val oh = (maxY - minY).coerceAtMost(MAX_BITMAP_DIM)
                    if (ow * oh <= MAX_BITMAP_PIXELS) {
                        val merged = IntArray(ow * oh)
                        for ((rId, rx, ry) in pageRegions) {
                            val reg = regions[rId] ?: continue
                            val pal = cluts[reg.clutId] ?: continue
                            for (yy in 0 until reg.height) {
                                val dy = ry - minY + yy
                                if (dy !in 0 until oh) continue
                                for (xx in 0 until reg.width) {
                                    val dx = rx - minX + xx
                                    if (dx !in 0 until ow) continue
                                    val c = pal[reg.pixels[yy * reg.width + xx].toInt() and 0xFF]
                                    if ((c ushr 24) > 0) merged[dy * ow + dx] = c
                                }
                            }
                        }
                        val png = encodeArgbToPng(merged, ow, oh)
                        if (png != null && totalPngBytes + png.size <= MAX_TOTAL_PNG_BYTES) {
                            totalPngBytes += png.size
                            val startMs = (ptsUs / 1000L).coerceAtLeast(0L)
                            val nextMs = sorted.getOrNull(idx + 1)?.first?.div(1000L)
                            val endMs = when {
                                durUs > 0L -> startMs + durUs / 1000L
                                nextMs != null && nextMs > startMs -> minOf(nextMs, startMs + 6_000L)
                                else -> startMs + 4_000L
                            }
                            if (endMs > startMs) {
                                cues.add(SubtitleCue(startMs, endMs, "", png, canvasW, canvasH, minX, minY, ow, oh))
                            }
                        }
                    }
                }
            }
        }
        return if (cues.isEmpty()) null else SubtitleTrack(cues)
    }

    private fun decodeDvbField(
        pkt: ByteArray,
        start: Int,
        end: Int,
        region: DvbRegion,
        startRow: Int,
        baseX: Int = 0,
        baseY: Int = 0
    ) {
        var p = start
        var x = baseX
        var y = baseY + startRow
        while (p < end && y < region.height) {
            val dataType = pkt[p++].toInt() and 0xFF
            when (dataType) {
                0x10 -> {
                    var bitPos = 0
                    val startByte = p
                    fun readBits(n: Int): Int {
                        var v = 0
                        repeat(n) {
                            val bp = startByte + (bitPos ushr 3)
                            if (bp >= end) return -1
                            val bit = (pkt[bp].toInt() ushr (7 - (bitPos and 7))) and 1
                            v = (v shl 1) or bit
                            bitPos++
                        }
                        return v
                    }
                    while (y < region.height) {
                        val b2 = readBits(2)
                        if (b2 < 0) break
                        if (b2 != 0) {
                            if (x < region.width) region.pixels[y * region.width + x] = b2.toByte()
                            x++
                        } else {
                            val sw = readBits(1)
                            if (sw < 0) break
                            if (sw == 1) {
                                val run = readBits(3) + 3
                                val col = readBits(2)
                                if (col < 0) break
                                repeat(run) {
                                    if (x < region.width) region.pixels[y * region.width + x] = col.toByte()
                                    x++
                                }
                            } else {
                                val s2 = readBits(1)
                                if (s2 == 1) {
                                    if (x < region.width) region.pixels[y * region.width + x] = 0
                                    x++
                                } else {
                                    when (readBits(2)) {
                                        0 -> break
                                        1 -> { repeat(2) { if (x < region.width) region.pixels[y * region.width + x] = 0; x++ } }
                                        2 -> {
                                            val run = readBits(4) + 12
                                            val col = readBits(2)
                                            if (col < 0) break
                                            repeat(run) { if (x < region.width) region.pixels[y * region.width + x] = col.toByte(); x++ }
                                        }
                                        3 -> {
                                            val run = readBits(8) + 29
                                            val col = readBits(2)
                                            if (col < 0) break
                                            repeat(run) { if (x < region.width) region.pixels[y * region.width + x] = col.toByte(); x++ }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    p = startByte + ((bitPos + 7) ushr 3)
                }
                0x11 -> {
                    var nibPos = p * 2
                    val maxNib = end * 2
                    fun nextNib(): Int {
                        if (nibPos >= maxNib) return -1
                        val b = pkt[nibPos ushr 1].toInt() and 0xFF
                        val v = if ((nibPos and 1) == 0) (b ushr 4) else (b and 0x0F)
                        nibPos++
                        return v
                    }
                    while (nibPos < maxNib && y < region.height) {
                        val n = nextNib()
                        if (n < 0) break
                        if (n != 0) {
                            if (x < region.width) region.pixels[y * region.width + x] = n.toByte()
                            x++
                        } else {
                            val f = nextNib()
                            if (f <= 0) break
                            if ((f and 0x08) == 0) {
                                repeat(f + 2) { if (x < region.width) region.pixels[y * region.width + x] = 0; x++ }
                            } else {
                                when (f and 0x0C) {
                                    0x08 -> {
                                        val col = nextNib()
                                        if (col < 0) break
                                        repeat((f and 0x03) + 4) { if (x < region.width) region.pixels[y * region.width + x] = col.toByte(); x++ }
                                    }
                                    0x0C -> when (f and 0x03) {
                                        0 -> { if (x < region.width) region.pixels[y * region.width + x] = 0; x++ }
                                        1 -> { repeat(2) { if (x < region.width) region.pixels[y * region.width + x] = 0; x++ } }
                                        2 -> {
                                            val run = nextNib() + 9
                                            val col = nextNib()
                                            if (col < 0) break
                                            repeat(run) { if (x < region.width) region.pixels[y * region.width + x] = col.toByte(); x++ }
                                        }
                                        3 -> {
                                            val hi = nextNib(); val lo = nextNib(); val col = nextNib()
                                            if (col < 0) break
                                            repeat(((hi shl 4) or lo) + 25) { if (x < region.width) region.pixels[y * region.width + x] = col.toByte(); x++ }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    p = (nibPos + 1) ushr 1
                }
                0x12 -> {
                    while (p < end && y < region.height) {
                        val b = pkt[p++].toInt() and 0xFF
                        if (b != 0) {
                            if (x < region.width) region.pixels[y * region.width + x] = b.toByte()
                            x++
                        } else {
                            if (p >= end) break
                            val f = pkt[p++].toInt() and 0xFF
                            if (f == 0) break
                            if ((f and 0x80) == 0) {
                                repeat(f) { if (x < region.width) region.pixels[y * region.width + x] = 0; x++ }
                            } else {
                                if (p >= end) break
                                val col = pkt[p++]
                                repeat(f and 0x7F) { if (x < region.width) region.pixels[y * region.width + x] = col; x++ }
                            }
                        }
                    }
                }
                0xF0 -> {
                    x = baseX
                    y += 2
                }
                else -> break
            }
        }
    }
}
