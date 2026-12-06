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

import java.io.ByteArrayOutputStream

internal object AdpcmDecoder {
    private val IMA_INDEX = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8)
    private val IMA_STEP = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
        130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060,
        1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484,
        7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    )
    private val MS_ADAPT = intArrayOf(230, 230, 230, 230, 307, 409, 512, 614, 768, 614, 512, 409, 307, 230, 230, 230)
    private val MS_COEF1 = intArrayOf(256, 512, 0, 192, 240, 460, 392)
    private val MS_COEF2 = intArrayOf(0, -256, 0, 64, 0, -208, -232)

    fun samplesPerBlock(tag: Int, blockAlign: Int, channels: Int, extra: ByteArray?): Int {
        val ch = channels.coerceIn(1, 8)
        val headerMin = if (tag == 0x11) 4 * ch else 7 * ch
        if (blockAlign < headerMin) return 0
        val physicalMax = if (tag == 0x11) {
            (blockAlign - 4 * ch) * 8 / (4 * ch) + 1
        } else {
            (blockAlign - 7 * ch) * 8 / (4 * ch) + 2
        }
        if (extra != null && extra.size >= 2) {
            val v = (extra[0].toInt() and 0xFF) or ((extra[1].toInt() and 0xFF) shl 8)
            if (v in 1..physicalMax) return v
        }
        return physicalMax.coerceAtLeast(0)
    }

    private fun s16(b: ByteArray, o: Int): Int = ((b[o].toInt() and 0xFF) or (b[o + 1].toInt() shl 8)).toShort().toInt()

    fun decode(tag: Int, data: ByteArray, off: Int, blockAlign: Int, channels: Int, extra: ByteArray?, out: ByteArrayOutputStream) {
        val ch = channels.coerceIn(1, 8)
        val minHeader = if (tag == 0x11) 4 * ch else 7 * ch
        if (blockAlign < minHeader || off < 0) return
        val spb = samplesPerBlock(tag, blockAlign, ch, extra)
        if (spb <= 0) return
        val pcm = ShortArray(spb * ch)
        var p = off
        while (p + blockAlign <= data.size) {
            val n = if (tag == 0x11) {
                imaBlock(data, p, blockAlign, ch, spb, pcm)
            } else {
                msBlock(data, p, blockAlign, ch, spb, extra, pcm)
            }
            for (i in 0 until n * ch) {
                val v = pcm[i].toInt()
                out.write(v and 0xFF)
                out.write((v shr 8) and 0xFF)
            }
            p += blockAlign
        }
    }

    private fun imaBlock(b: ByteArray, start: Int, blockAlign: Int, ch: Int, spb: Int, pcm: ShortArray): Int {
        val end = minOf(start + blockAlign, b.size)
        if (start + 4 * ch > end) return 0
        val pred = IntArray(ch)
        val idx = IntArray(ch)
        for (c in 0 until ch) {
            pred[c] = s16(b, start + c * 4)
            idx[c] = (b[start + c * 4 + 2].toInt() and 0xFF).coerceIn(0, 88)
            pcm[c] = pred[c].toShort()
        }
        var p = start + 4 * ch
        var sampleIdx = 1
        var produced = 1
        while (p < end && sampleIdx < spb) {
            var maxProducedThisRound = produced
            for (c in 0 until ch) {
                for (k in 0 until 4) {
                    if (p + k >= end) break
                    val byte = b[p + k].toInt() and 0xFF
                    for (half in 0..1) {
                        val nib = if (half == 0) byte and 0x0F else byte shr 4
                        val step = IMA_STEP[idx[c]]
                        var diff = step shr 3
                        if (nib and 4 != 0) diff += step
                        if (nib and 2 != 0) diff += step shr 1
                        if (nib and 1 != 0) diff += step shr 2
                        pred[c] = (if (nib and 8 != 0) pred[c] - diff else pred[c] + diff).coerceIn(-32768, 32767)
                        idx[c] = (idx[c] + IMA_INDEX[nib]).coerceIn(0, 88)
                        val s = sampleIdx + k * 2 + half
                        if (s < spb) {
                            pcm[s * ch + c] = pred[c].toShort()
                            if (s + 1 > maxProducedThisRound) maxProducedThisRound = s + 1
                        }
                    }
                }
                p += 4
            }
            produced = maxProducedThisRound
            sampleIdx += 8
        }
        return produced.coerceAtMost(spb)
    }

    private fun msBlock(b: ByteArray, start: Int, blockAlign: Int, ch: Int, spb: Int, extra: ByteArray?, pcm: ShortArray): Int {
        val end = minOf(start + blockAlign, b.size)
        if (start + 7 * ch > end || spb < 2) return 0
        val c1 = IntArray(ch)
        val c2 = IntArray(ch)
        val delta = IntArray(ch)
        val s1 = IntArray(ch)
        val s2 = IntArray(ch)
        var coef1 = MS_COEF1
        var coef2 = MS_COEF2
        if (extra != null && extra.size >= 4) {
            val n = (extra[2].toInt() and 0xFF) or ((extra[3].toInt() and 0xFF) shl 8)
            if (n in 1..256 && extra.size >= 4 + n * 4) {
                coef1 = IntArray(n) { s16(extra, 4 + it * 4) }
                coef2 = IntArray(n) { s16(extra, 6 + it * 4) }
            }
        }
        var p = start
        for (c in 0 until ch) {
            val pi = (b[p + c].toInt() and 0xFF).coerceIn(0, coef1.size - 1)
            c1[c] = coef1[pi]
            c2[c] = coef2[pi]
        }
        p += ch
        for (c in 0 until ch) delta[c] = s16(b, p + c * 2)
        p += 2 * ch
        for (c in 0 until ch) s1[c] = s16(b, p + c * 2)
        p += 2 * ch
        for (c in 0 until ch) s2[c] = s16(b, p + c * 2)
        p += 2 * ch
        for (c in 0 until ch) {
            pcm[c] = s2[c].toShort()
            if (spb > 1) pcm[ch + c] = s1[c].toShort()
        }
        var outIdx = 2 * ch
        var nibbleHigh = true
        var c = 0
        while (outIdx < spb * ch && p < end) {
            val byte = b[p].toInt() and 0xFF
            val nib = if (nibbleHigh) byte shr 4 else byte and 0x0F
            if (!nibbleHigh) p++
            nibbleHigh = !nibbleHigh
            val signed = if (nib >= 8) nib - 16 else nib
            var pred = (s1[c] * c1[c] + s2[c] * c2[c]) shr 8
            pred += signed * delta[c]
            pred = pred.coerceIn(-32768, 32767)
            s2[c] = s1[c]
            s1[c] = pred
            delta[c] = ((MS_ADAPT[nib] * delta[c]) shr 8).coerceAtLeast(16)
            pcm[outIdx++] = pred.toShort()
            c = (c + 1) % ch
        }
        return (outIdx / ch).coerceAtMost(spb)
    }
}
